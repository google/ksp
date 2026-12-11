/*
 * Copyright 2026 Google LLC
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.devtools.ksp.common

import org.jetbrains.kotlin.load.java.JvmAnnotationNames
import org.jetbrains.kotlin.load.kotlin.header.KotlinClassHeader
import org.jetbrains.kotlin.metadata.deserialization.MetadataVersion
import org.jetbrains.kotlin.metadata.jvm.deserialization.JvmProtoBufUtil
import org.jetbrains.org.objectweb.asm.AnnotationVisitor
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.ClassVisitor
import org.jetbrains.org.objectweb.asm.Opcodes
import java.io.Closeable
import java.io.File
import java.util.zip.ZipFile

internal sealed interface FacadeLookupResult {
    /** Class was not found on the classpath (e.g. a nested class using `$` in its file name, or a deleted class). */
    data object NotFound : FacadeLookupResult

    /** Class was found and is definitely not a Kotlin file facade or multifile class (e.g. Java class or Kotlin class). */
    data object NotFacade : FacadeLookupResult

    /** Class is a Kotlin file facade or multifile class declaring [members] as `(name, package)` lookup symbols. */
    data class Members(val members: Set<LookupSymbolWrapper>) : FacadeLookupResult

    /** Reading or decoding the class or its `@kotlin.Metadata` failed; callers must treat this conservatively as a hit. */
    data object Unreadable : FacadeLookupResult
}

/**
 * Reads `@kotlin.Metadata` from `.class` files on [classpathRoots] (in classpath order) to extract the top-level
 * member names of Kotlin file facades (`k = 2`), multifile classes (`k = 4`), and multifile class parts (`k = 5`).
 *
 * Opens each JAR at most once and closes all open JARs in [close].
 */
internal class ClasspathFacadeReader(
    private val classpathRoots: List<File>,
) : Closeable {
    private val openZips = HashMap<File, ZipFile>()
    private val unreadableRoots = HashSet<File>()
    private val resultCache = HashMap<String, FacadeLookupResult>()

    fun readFacadeMembers(fqn: String): FacadeLookupResult =
        readInternal(fqn.replace('.', '/'), mutableSetOf())

    private fun readInternal(internalName: String, visited: MutableSet<String>): FacadeLookupResult {
        resultCache[internalName]?.let { return it }
        if (!visited.add(internalName)) return FacadeLookupResult.Members(emptySet())
        val result = when (val read = readClassBytes(internalName)) {
            ClassBytes.NotFound -> FacadeLookupResult.NotFound
            ClassBytes.Unreadable -> FacadeLookupResult.Unreadable
            is ClassBytes.Found -> parseFacadeMembers(internalName, read.bytes, visited)
        }
        resultCache[internalName] = result
        return result
    }

    private sealed interface ClassBytes {
        data object NotFound : ClassBytes
        data object Unreadable : ClassBytes
        class Found(val bytes: ByteArray) : ClassBytes
    }

    private fun readClassBytes(internalName: String): ClassBytes {
        val entryPath = "$internalName.class"
        for (root in classpathRoots) {
            if (!root.exists()) continue
            if (root.isDirectory) {
                val classFile = File(root, entryPath)
                if (classFile.isFile) {
                    return try {
                        ClassBytes.Found(classFile.readBytes())
                    } catch (_: Exception) {
                        ClassBytes.Unreadable
                    }
                }
            } else {
                // Earlier roots shadow later roots; if an earlier archive cannot be opened, we cannot trust later ones.
                if (root in unreadableRoots) return ClassBytes.Unreadable
                val zip = openZips[root] ?: try {
                    ZipFile(root).also { openZips[root] = it }
                } catch (_: Exception) {
                    unreadableRoots.add(root)
                    return ClassBytes.Unreadable
                }
                val entry = try {
                    zip.getEntry(entryPath)
                } catch (_: Exception) {
                    unreadableRoots.add(root)
                    return ClassBytes.Unreadable
                }
                if (entry != null) {
                    return try {
                        zip.getInputStream(entry).use { ClassBytes.Found(it.readBytes()) }
                    } catch (_: Exception) {
                        ClassBytes.Unreadable
                    }
                }
            }
        }
        return ClassBytes.NotFound
    }

    private fun parseFacadeMembers(
        internalName: String,
        bytes: ByteArray,
        visited: MutableSet<String>,
    ): FacadeLookupResult {
        var hasMetadata = false
        // In kotlin.Metadata, k defaults to 1 (CLASS).
        var rawKind = KotlinClassHeader.Kind.CLASS.id
        var metadataVersionArray: IntArray? = null
        var data1: List<String>? = null
        var data2: List<String>? = null
        var packageName: String? = null
        var extraInt = 0

        try {
            ClassReader(bytes).accept(
                object : ClassVisitor(Opcodes.API_VERSION) {
                    override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor? {
                        if (descriptor != JvmAnnotationNames.METADATA_DESC) return null
                        hasMetadata = true
                        return object : AnnotationVisitor(Opcodes.API_VERSION) {
                            override fun visit(name: String?, value: Any?) {
                                when (name) {
                                    JvmAnnotationNames.KIND_FIELD_NAME -> (value as? Int)?.let { rawKind = it }
                                    JvmAnnotationNames.METADATA_VERSION_FIELD_NAME ->
                                        (value as? IntArray)?.let { metadataVersionArray = it }
                                    JvmAnnotationNames.METADATA_PACKAGE_NAME_FIELD_NAME ->
                                        (value as? String)?.let { packageName = it }
                                    JvmAnnotationNames.METADATA_EXTRA_INT_FIELD_NAME ->
                                        (value as? Int)?.let { extraInt = it }
                                }
                            }

                            override fun visitArray(name: String?): AnnotationVisitor? = when (name) {
                                JvmAnnotationNames.METADATA_DATA_FIELD_NAME -> {
                                    val list = mutableListOf<String>()
                                    data1 = list
                                    stringArrayVisitor(list)
                                }
                                JvmAnnotationNames.METADATA_STRINGS_FIELD_NAME -> {
                                    val list = mutableListOf<String>()
                                    data2 = list
                                    stringArrayVisitor(list)
                                }
                                JvmAnnotationNames.METADATA_VERSION_FIELD_NAME -> {
                                    val list = mutableListOf<Int>()
                                    object : AnnotationVisitor(Opcodes.API_VERSION) {
                                        override fun visit(name: String?, value: Any?) {
                                            (value as? Int)?.let { list.add(it) }
                                        }

                                        override fun visitEnd() {
                                            metadataVersionArray = list.toIntArray()
                                        }
                                    }
                                }
                                else -> null
                            }
                        }
                    }
                },
                ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
            )
        } catch (_: Exception) {
            return FacadeLookupResult.Unreadable
        }

        if (!hasMetadata) return FacadeLookupResult.NotFacade

        return when (KotlinClassHeader.Kind.getById(rawKind)) {
            KotlinClassHeader.Kind.CLASS,
            KotlinClassHeader.Kind.SYNTHETIC_CLASS -> FacadeLookupResult.NotFacade

            KotlinClassHeader.Kind.FILE_FACADE,
            KotlinClassHeader.Kind.MULTIFILE_CLASS_PART -> {
                if (!isCompatibleMetadataVersion(metadataVersionArray, extraInt)) {
                    return FacadeLookupResult.Unreadable
                }
                val d1 = data1
                if (d1.isNullOrEmpty()) return FacadeLookupResult.Unreadable
                try {
                    val (nameResolver, pkgProto) = JvmProtoBufUtil.readPackageDataFrom(
                        d1.toTypedArray(),
                        data2.orEmpty().toTypedArray(),
                    )
                    val kotlinPackage = packageName?.takeIf { it.isNotEmpty() }
                        ?: internalName.substringBeforeLast('/', "").replace('/', '.')
                    val members = buildSet {
                        for (fn in pkgProto.functionList) {
                            add(LookupSymbolWrapper(nameResolver.getString(fn.name), kotlinPackage))
                        }
                        for (prop in pkgProto.propertyList) {
                            add(LookupSymbolWrapper(nameResolver.getString(prop.name), kotlinPackage))
                        }
                        for (alias in pkgProto.typeAliasList) {
                            add(LookupSymbolWrapper(nameResolver.getString(alias.name), kotlinPackage))
                        }
                    }
                    FacadeLookupResult.Members(members)
                } catch (_: Exception) {
                    FacadeLookupResult.Unreadable
                }
            }

            KotlinClassHeader.Kind.MULTIFILE_CLASS -> {
                if (!isCompatibleMetadataVersion(metadataVersionArray, extraInt)) {
                    return FacadeLookupResult.Unreadable
                }
                val parts = data1
                if (parts.isNullOrEmpty()) return FacadeLookupResult.Unreadable
                val members = mutableSetOf<LookupSymbolWrapper>()
                for (partInternalName in parts) {
                    when (val partResult = readInternal(partInternalName, visited)) {
                        is FacadeLookupResult.Members -> members.addAll(partResult.members)
                        FacadeLookupResult.NotFound,
                        FacadeLookupResult.NotFacade,
                        FacadeLookupResult.Unreadable -> return FacadeLookupResult.Unreadable
                    }
                }
                FacadeLookupResult.Members(members)
            }

            KotlinClassHeader.Kind.UNKNOWN -> FacadeLookupResult.Unreadable
        }
    }

    private fun isCompatibleMetadataVersion(versionArray: IntArray?, extraInt: Int): Boolean {
        if (versionArray == null) return false
        val isStrict = (extraInt and JvmAnnotationNames.METADATA_STRICT_VERSION_SEMANTICS_FLAG) != 0
        return MetadataVersion(versionArray, isStrict).isCompatibleWithCurrentCompilerVersion()
    }

    private fun stringArrayVisitor(target: MutableList<String>) = object : AnnotationVisitor(Opcodes.API_VERSION) {
        override fun visit(name: String?, value: Any?) {
            (value as? String)?.let { target.add(it) }
        }
    }

    override fun close() {
        var firstException: Throwable? = null
        for (zip in openZips.values) {
            try {
                zip.close()
            } catch (e: Throwable) {
                if (firstException == null) firstException = e else firstException.addSuppressed(e)
            }
        }
        openZips.clear()
        if (firstException != null) throw firstException
    }
}
