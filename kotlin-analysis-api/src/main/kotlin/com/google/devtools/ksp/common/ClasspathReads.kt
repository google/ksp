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

import com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.kotlin.cli.jvm.index.JavaFileExtensions
import org.jetbrains.kotlin.cli.jvm.index.JvmDependenciesIndex
import org.jetbrains.kotlin.load.kotlin.PackagePartProvider
import org.jetbrains.kotlin.name.ClassId
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32

/**
 * Everything a run read from the classpath: the classes that were loaded, by processors or while resolving on their
 * behalf, the classes that were asked for but don't exist, and the packages whose declarations were listed.
 *
 * If no source changed and none of these did, processors would see exactly what they saw in that run.
 *
 * Names are spelled like `changedClasses`, i.e. nested classes are separated by dots.
 */
class ClasspathReads(private val storage: File) {
    // Affected by changes of the same name, or of anything nested in it.
    private val classesAndPackages: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // Affected by changes of the same name only. These names may also be packages, e.g. when resolving `a.b.C`.
    private val missingClasses: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // File facades and multifile parts. To check whether a package has a type alias of some name, the compiler loads all
    // of them as soon as any class in the package is looked up. That doesn't mean that their contents are used:
    // - callables looked up by sources are recorded for those sources, see recordLibraryTopLevelLookups,
    // - otherwise, processors only reach them by listing the package, by name, or through a type that is abbreviated by
    //   a type alias, which is recorded with recordPackage.
    private val packageParts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Records the names of package parts, as JVM internal names. Loading them as a Kotlin class is not a read. */
    fun recordPackageParts(internalNames: Collection<String>) {
        // Multifile facades aren't included, so they count as reads. Their names could be derived from `a.FooKt__BarKt`,
        // but that is also the facade of a file `FooKt__Bar.kt`, next to which there can be a class `a.FooKt`.
        internalNames.mapTo(packageParts) { it.replace('/', '.') }
    }

    fun isPackagePart(fqn: String): Boolean = fqn in packageParts

    fun recordClass(fqn: String) {
        classesAndPackages.add(fqn.replace('$', '.'))
    }

    fun recordMissingClass(fqn: String) {
        missingClasses.add(fqn.replace('$', '.'))
    }

    fun recordPackage(fqn: String) {
        classesAndPackages.add(fqn.replace('$', '.'))
    }

    /** Replaces what was stored by an earlier run with what was recorded since this object was created. */
    fun store() {
        storage.parentFile?.mkdirs()
        val crc = CRC32()
        storage.outputStream().buffered().use { out ->
            fun writeLine(line: String) {
                val bytes = line.toByteArray(Charsets.UTF_8)
                crc.update(bytes)
                crc.update('\n'.code)
                out.write(bytes)
                out.write('\n'.code)
            }
            fun hasPositiveAncestor(name: String, includeSelf: Boolean): Boolean {
                if (includeSelf && name in classesAndPackages) return true
                var dot = name.lastIndexOf('.')
                while (dot >= 0) {
                    if (name.substring(0, dot) in classesAndPackages) return true
                    dot = name.lastIndexOf('.', dot - 1)
                }
                return false
            }
            writeLine(HEADER)
            if ("" in classesAndPackages) {
                // Root-package "+" already matches every non-empty changed class.
                writeLine("+")
            } else {
                classesAndPackages.forEach { if (!hasPositiveAncestor(it, includeSelf = false)) writeLine("+$it") }
                missingClasses.forEach { if (!hasPositiveAncestor(it, includeSelf = true)) writeLine("-$it") }
            }
            out.write("$FOOTER_PREFIX${crc.value.toString(16)}\n".toByteArray(Charsets.UTF_8))
        }
    }

    /**
     * Whether the stored reads may be affected by [changedClasses]. Fails closed (returns `true`) if the file is
     * missing, has an unexpected version, format, or checksum, is truncated or has trailing data, or cannot be read.
     */
    fun areStoredReadsAffectedBy(changedClasses: Collection<String>): Boolean {
        if (!storage.isFile) return true
        val normalizedChanged = buildSet {
            changedClasses.forEach { raw ->
                val normalized = raw.replace('$', '.')
                if (normalized.isNotEmpty()) add(normalized)
            }
        }
        val exactAndPrefixes = buildSet {
            normalizedChanged.forEach { normalized ->
                add("-$normalized")
                generateSequence(normalized) { it.substringBeforeLast('.', "").ifEmpty { null } }
                    .forEach { add("+$it") }
            }
        }
        return try {
            // Files.newBufferedReader reports malformed UTF-8 (via IOException) instead of silently replacing bytes.
            Files.newBufferedReader(storage.toPath(), Charsets.UTF_8).use { reader ->
                val crc = CRC32()
                fun feed(line: String) {
                    crc.update(line.toByteArray(Charsets.UTF_8))
                    crc.update('\n'.code)
                }
                val header = reader.readLine() ?: return@use true
                if (header != HEADER) return@use true
                feed(header)
                var line = reader.readLine()
                while (line != null) {
                    if (line.startsWith(FOOTER_PREFIX)) {
                        val expectedCrc = line.substring(FOOTER_PREFIX.length)
                        return@use reader.readLine() != null || expectedCrc != crc.value.toString(16)
                    }
                    if (line.isEmpty() || (line[0] != '+' && line[0] != '-')) {
                        return@use true
                    }
                    feed(line)
                    // Keep root-package "+" matching every changed class (including names containing '.', because
                    // '$' is flattened to '.' and a nested root-package class like Root$Inner becomes Root.Inner).
                    if (exactAndPrefixes.isNotEmpty() && (line == "+" || line in exactAndPrefixes)) {
                        return@use true
                    }
                    // A stored nested read (e.g. +a.B.Inner) is also affected when only its
                    // outer class changed (a.B): the outer may not have been recorded
                    // separately, and its supertypes/annotations/members feed resolution
                    // of the nested class.
                    if (normalizedChanged.isNotEmpty()) {
                        val storedName = line.substring(1)
                        var dot = storedName.lastIndexOf('.')
                        while (dot >= 0) {
                            if (storedName.substring(0, dot) in normalizedChanged) {
                                return@use true
                            }
                            dot = storedName.lastIndexOf('.', dot - 1)
                        }
                    }
                    line = reader.readLine()
                }
                true
            }
        } catch (_: IOException) {
            true
        }
    }

    private companion object {
        const val HEADER = "#ksp-classpath-reads-v1"
        const val FOOTER_PREFIX = "#end "
    }
}

/** Records the package parts found by [provider] in [reads]. */
internal class ReadTrackingPackagePartProvider(
    private val provider: PackagePartProvider,
    private val reads: ClasspathReads,
) : PackagePartProvider by provider {
    override fun findPackageParts(packageFqName: String): List<String> =
        provider.findPackageParts(packageFqName).also(reads::recordPackageParts)
}

/**
 * Records the classes that are looked up in [index] in [reads].
 *
 * All classes from the classpath, both Kotlin and Java, are found through the index, whether a processor asked for
 * them or the compiler needed them, e.g. as a supertype.
 *
 * @param ignorePackageParts whether finding a file facade is not a read. Set for lookups of Kotlin classes.
 */
internal class ReadTrackingJvmDependenciesIndex(
    private val index: JvmDependenciesIndex,
    private val reads: ClasspathReads,
    private val ignorePackageParts: Boolean,
) : JvmDependenciesIndex by index {
    override fun findClassVirtualFiles(
        classId: ClassId,
        acceptedExtensions: JavaFileExtensions,
    ): Collection<VirtualFile> = index.findClassVirtualFiles(classId, acceptedExtensions).also { files ->
        val fqn = classId.asFqNameString()
        when {
            files.isEmpty() -> reads.recordMissingClass(fqn)
            ignorePackageParts && reads.isPackagePart(fqn) -> {}
            else -> {
                reads.recordClass(fqn)
                if (!ignorePackageParts) {
                    // Adding a package-info.class (e.g. @NullMarked) can change nullability for Java classes in this
                    // package. When none exists, the compiler short-circuits via knownClassNamesInPackage and never
                    // calls findClassVirtualFiles for package-info.
                    val pkg = classId.packageFqName.asString()
                    reads.recordClass(if (pkg.isEmpty()) "package-info" else "$pkg.package-info")
                }
            }
        }
    }
}
