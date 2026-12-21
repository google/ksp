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

package com.google.devtools.ksp.impl

import com.google.devtools.ksp.common.LookupSymbolWrapper
import com.google.devtools.ksp.common.normalizeLookupScope
import org.jetbrains.kotlin.metadata.jvm.deserialization.JvmProtoBufUtil
import org.jetbrains.org.objectweb.asm.AnnotationVisitor
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.ClassVisitor
import org.jetbrains.org.objectweb.asm.Opcodes
import java.io.File
import java.util.zip.ZipFile

private const val METADATA_DESC = "Lkotlin/Metadata;"
private const val KIND_FILE_FACADE = 2
private const val KIND_MULTIFILE_CLASS = 4
private const val KIND_MULTIFILE_CLASS_PART = 5

private data class KotlinMetadataHeader(
    val kind: Int,
    val data1: Array<String>?,
    val data2: Array<String>?,
    val packageName: String?,
)

/**
 * Reads `@kotlin.Metadata` for any Kotlin file-facade or multifile-class entries in [changedClasses]
 * found in [libraries], returning their top-level Kotlin declaration lookup keys.
 *
 * This complements write-side facade mapping ([IncrementalContextAA.recordLibraryTopLevelLookups])
 * by detecting newly added top-level declarations (e.g., shadowing a star import) whose facade class
 * did not exist during the previous build.
 */
internal fun readChangedFacadeSymbols(
    changedClasses: Collection<String>,
    libraries: Collection<File>,
): Set<LookupSymbolWrapper> {
    if (changedClasses.isEmpty() || libraries.isEmpty()) return emptySet()

    val remaining = changedClasses.associateByTo(LinkedHashMap()) { fqn ->
        fqn.replace('.', '/') + ".class"
    }
    val result = mutableSetOf<LookupSymbolWrapper>()

    val existingRoots = libraries.map { it.absoluteFile }.distinct().filter { it.exists() }
    val (dirs, files) = existingRoots.partition { it.isDirectory }

    for (dir in dirs) {
        if (remaining.isEmpty()) break
        val readEntry: (String) -> ByteArray? = { path ->
            File(dir, path).takeIf { it.isFile }?.let { runCatching { it.readBytes() }.getOrNull() }
        }
        collectFromRoot(remaining, readEntry, result)
    }

    for (file in files) {
        if (remaining.isEmpty()) break
        runCatching {
            ZipFile(file).use { zip ->
                val readEntry: (String) -> ByteArray? = { path ->
                    zip.getEntry(path)?.let { entry -> zip.getInputStream(entry).use { it.readBytes() } }
                }
                collectFromRoot(remaining, readEntry, result)
            }
        }
    }

    return result
}

private fun collectFromRoot(
    remaining: MutableMap<String, String>,
    readEntry: (String) -> ByteArray?,
    out: MutableSet<LookupSymbolWrapper>,
) {
    val foundPaths = mutableListOf<String>()
    for (entryPath in remaining.keys) {
        val bytes = readEntry(entryPath) ?: continue
        foundPaths.add(entryPath)
        val internalName = entryPath.removeSuffix(".class")
        collectFacadeSymbols(internalName, bytes, readEntry, mutableSetOf(), out)
    }
    foundPaths.forEach { remaining.remove(it) }
}

private fun collectFacadeSymbols(
    internalName: String,
    bytes: ByteArray,
    readEntry: (String) -> ByteArray?,
    visited: MutableSet<String>,
    out: MutableSet<LookupSymbolWrapper>,
) {
    if (!visited.add(internalName)) return
    val header = readMetadataHeader(bytes) ?: return
    when (header.kind) {
        KIND_FILE_FACADE, KIND_MULTIFILE_CLASS_PART -> {
            val d1 = header.data1
            val d2 = header.data2
            if (d1.isNullOrEmpty() || d2 == null) return
            val (nameResolver, pkg) = runCatching {
                JvmProtoBufUtil.readPackageDataFrom(d1, d2)
            }.getOrNull() ?: return
            val pkgName = header.packageName?.takeIf { it.isNotEmpty() }
                ?: internalName.substringBeforeLast('/', "").replace('/', '.')
            val scope = pkgName.normalizeLookupScope()
            pkg.functionList.forEach { out.add(LookupSymbolWrapper(nameResolver.getString(it.name), scope)) }
            pkg.propertyList.forEach { out.add(LookupSymbolWrapper(nameResolver.getString(it.name), scope)) }
            pkg.typeAliasList.forEach { out.add(LookupSymbolWrapper(nameResolver.getString(it.name), scope)) }
        }

        KIND_MULTIFILE_CLASS -> {
            header.data1?.forEach { partInternalName ->
                val partBytes = readEntry("$partInternalName.class") ?: return@forEach
                collectFacadeSymbols(partInternalName, partBytes, readEntry, visited, out)
            }
        }
    }
}

private fun readMetadataHeader(bytes: ByteArray): KotlinMetadataHeader? {
    var kind: Int? = null
    var data1: Array<String>? = null
    var data2: Array<String>? = null
    var packageName: String? = null
    val parsed = runCatching {
        ClassReader(bytes).accept(
            object : ClassVisitor(Opcodes.API_VERSION) {
                override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor? {
                    if (descriptor != METADATA_DESC) return null
                    return object : AnnotationVisitor(Opcodes.API_VERSION) {
                        override fun visit(name: String?, value: Any?) {
                            when (name) {
                                "k" -> kind = value as? Int
                                "pn" -> packageName = value as? String
                            }
                        }

                        override fun visitArray(name: String?): AnnotationVisitor? {
                            if (name != "d1" && name != "d2") return null
                            val items = mutableListOf<String>()
                            return object : AnnotationVisitor(Opcodes.API_VERSION) {
                                override fun visit(name: String?, value: Any?) {
                                    if (value is String) items.add(value)
                                }

                                override fun visitEnd() {
                                    when (name) {
                                        "d1" -> data1 = items.toTypedArray()
                                        "d2" -> data2 = items.toTypedArray()
                                    }
                                }
                            }
                        }
                    }
                }
            },
            ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
        )
    }.isSuccess
    val k = kind
    return if (parsed && k != null) KotlinMetadataHeader(k, data1, data2, packageName) else null
}
