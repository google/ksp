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

package com.google.devtools.ksp.test

import com.google.devtools.ksp.IncrementalContextLoggingOptions
import com.google.devtools.ksp.InternalKSPException
import com.google.devtools.ksp.common.FileToFilesMap
import com.google.devtools.ksp.common.impl.KSNameImpl
import com.google.devtools.ksp.impl.DualLookupTracker
import com.google.devtools.ksp.impl.IncrementalContextAA
import com.google.devtools.ksp.symbol.FileLocation
import com.google.devtools.ksp.symbol.KSFile
import com.google.devtools.ksp.symbol.KSVisitor
import com.google.devtools.ksp.symbol.Origin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Tests that [IncrementalContextAA] rejects out-of-bounds paths and symlink escapes when backing up
 * or restoring outputs via `sourceToOutputs`.
 */
class IncrementalOutputPathValidationTest {
    @TempDir
    lateinit var tmp: File

    private val base by lazy { File(tmp, "project") }
    private val caches by lazy { File(base, "build/kspCaches/android/debug") }
    private val out by lazy { File(base, "build/generated/ksp/android/debug") }
    private val upToDate by lazy { File(caches, "caches.uptodate") }
    private val a by lazy { src("p1/A.kt") }
    private val aGen by lazy { gen("kotlin/p1/AGen.kt") }

    @Test
    fun `updateCachesAndOutputs rejects parent traversal path in sourceToOutputs`() {
        build(mapOf(a to setOf(aGen)))
        // Place file at cachesDir/release/kotlin/com/app/Changed.kt (which bak() resolves to for ../release/...)
        val stagedFile = File(caches, "release/kotlin/com/app/Changed.kt").apply {
            parentFile.mkdirs()
            writeText("changed")
        }
        assertTrue(stagedFile.exists())
        val target = File(base, "build/generated/ksp/android/release/kotlin/com/app/Changed.kt")
        addSourceToOutputsEntry("build/generated/ksp/android/debug/../release/kotlin/com/app/Changed.kt")

        context().run {
            val dirty = calcDirtyFiles(listOf(FakeKSFile(a)))
            assertThrows(InternalKSPException::class.java) {
                updateCachesAndOutputs(dirty, emptySet(), emptyMap())
            }
        }

        assertFalse(target.exists(), "traversal target must not be written")
        assertFalse(upToDate.exists(), "caches.uptodate must be invalidated")
    }

    @Test
    fun `tryEarlyExitIfClean rejects parent traversal path in sourceToOutputs`() {
        build(mapOf(a to setOf(aGen)))
        File(caches, "release/kotlin/com/app/Changed.kt").apply {
            parentFile.mkdirs()
            writeText("changed")
        }
        val target = File(base, "build/generated/ksp/android/release/kotlin/com/app/Changed.kt")
        addSourceToOutputsEntry("build/generated/ksp/android/debug/../release/kotlin/com/app/Changed.kt")

        assertThrows(InternalKSPException::class.java) {
            canExitEarly()
        }

        assertFalse(target.exists(), "traversal target must not be written")
        assertFalse(upToDate.exists(), "caches.uptodate must be invalidated")
    }

    @Test
    fun `rejects direct sibling output path even when outputBaseDir was deleted and no outputs were generated`() {
        build(mapOf(a to setOf(aGen)))
        File(caches, "release/kotlin/com/app/Changed.kt").apply {
            parentFile.mkdirs()
            writeText("changed")
        }
        val target = File(base, "build/generated/ksp/android/release/kotlin/com/app/Changed.kt")
        addSourceToOutputsEntry("build/generated/ksp/android/release/kotlin/com/app/Changed.kt")
        out.deleteRecursively()

        assertThrows(InternalKSPException::class.java) {
            canExitEarly()
        }
        assertFalse(aGen.exists(), "valid clean outputs must not be restored when validation fails")
        assertFalse(target.exists())
        assertFalse(upToDate.exists())

        // Recreate caches.uptodate to also test the full incremental restore path with 0 generated outputs.
        upToDate.createNewFile()
        context().run {
            val dirty = calcDirtyFiles(listOf(FakeKSFile(a)))
            assertThrows(InternalKSPException::class.java) {
                updateCachesAndOutputs(dirty, emptySet(), emptyMap())
            }
        }
        assertFalse(aGen.exists(), "valid clean outputs must not be restored on partial failure")
        assertFalse(target.exists())
        assertFalse(upToDate.exists())
    }

    @Test
    fun `rejects prefix collision, output root itself, absolute path, and NUL-byte path`() {
        val prefixCollisionTarget = File(base, "build/generated/ksp/android/debug2/kotlin/Changed.kt")
        val absOutsideTarget = File(tmp, "outside_changed.kt")
        val invalidPaths = listOf(
            "build/generated/ksp/android/debug2/kotlin/Changed.kt",
            "build/generated/ksp/android/debug",
            "../../../../outside_changed.kt",
            absOutsideTarget.absolutePath,
            "build/generated/ksp/android/debug/kotlin/\u0000Changed.kt",
        )

        for (badPath in invalidPaths) {
            caches.deleteRecursively()
            out.deleteRecursively()
            val generated = gen("kotlin/p1/AGen.kt")
            build(mapOf(a to setOf(generated)))
            addSourceToOutputsEntry(badPath)

            assertThrows(InternalKSPException::class.java, {
                canExitEarly()
            }, "tryEarlyExitIfClean should reject '$badPath'")
            assertFalse(upToDate.exists(), "caches.uptodate must be deleted for '$badPath'")

            upToDate.createNewFile()
            context().run {
                val dirty = calcDirtyFiles(listOf(FakeKSFile(a)))
                assertThrows(InternalKSPException::class.java, {
                    updateCachesAndOutputs(dirty, emptySet(), emptyMap())
                }, "updateCachesAndOutputs should reject '$badPath'")
            }
            assertFalse(upToDate.exists())
        }

        assertFalse(prefixCollisionTarget.exists())
        assertFalse(absOutsideTarget.exists())
    }

    @Test
    fun `allows legitimate output directory outside projectBaseDir`() {
        val siblingOut = File(tmp, "out")
        val siblingGen = File(siblingOut, "kotlin/p1/AGen.kt").apply {
            parentFile.mkdirs()
            writeText("gen p1/AGen.kt")
        }
        build(mapOf(a to setOf(siblingGen)), customOut = siblingOut)
        siblingOut.deleteRecursively()

        assertTrue(canExitEarly(customOut = siblingOut))
        assertEquals("gen p1/AGen.kt", siblingGen.readText())

        siblingOut.deleteRecursively()
        context(customOut = siblingOut).run {
            val dirty = calcDirtyFiles(listOf(FakeKSFile(a)))
            updateCachesAndOutputs(dirty, emptySet(), emptyMap())
            closeFiles()
        }
        assertEquals("gen p1/AGen.kt", siblingGen.readText())
    }

    @Test
    fun `rejects symlinked backups root pointing to deep subdir on restore and update`() {
        build(mapOf(a to setOf(aGen)))
        val buildGradle = File(base, "build.gradle.kts").apply { writeText("original build script") }
        val outsideProject = File(tmp, "outside_file.txt").apply { writeText("original outside") }

        val deepDir = File(caches, "d1/d2/d3/d4/d5/d6/d7/d8").apply { mkdirs() }
        File(caches, "d1/d2/d3/build.gradle.kts").writeText("CHANGED_GRADLE")
        File(caches, "d1/d2/outside_file.txt").writeText("CHANGED_OUTSIDE")

        val backupsDir = File(caches, "backups").apply { deleteRecursively() }
        createSymlink(backupsDir.toPath(), deepDir.toPath())

        // Case 1: target build.gradle.kts inside projectBaseDir
        addSourceToOutputsEntry("build.gradle.kts")
        assertThrows(InternalKSPException::class.java) {
            canExitEarly()
        }
        assertEquals("original build script", buildGradle.readText())
        assertFalse(upToDate.exists())

        upToDate.createNewFile()
        context().run {
            val dirty = calcDirtyFiles(listOf(FakeKSFile(a)))
            assertThrows(InternalKSPException::class.java) {
                updateCachesAndOutputs(dirty, emptySet(), emptyMap())
            }
        }
        assertEquals("original build script", buildGradle.readText())
        assertFalse(upToDate.exists())

        // Case 2: target file outside projectBaseDir
        caches.deleteRecursively()
        out.deleteRecursively()
        val gen2 = gen("kotlin/p1/AGen.kt")
        build(mapOf(a to setOf(gen2)))
        File(caches, "d1/d2/d3/d4/d5/d6/d7/d8").mkdirs()
        File(caches, "d1/d2/outside_file.txt").writeText("CHANGED_OUTSIDE")
        File(caches, "backups").deleteRecursively()
        createSymlink(File(caches, "backups").toPath(), File(caches, "d1/d2/d3/d4/d5/d6/d7/d8").toPath())
        addSourceToOutputsEntry("../outside_file.txt")

        assertThrows(InternalKSPException::class.java) {
            canExitEarly()
        }
        assertEquals("original outside", outsideProject.readText())
        assertFalse(upToDate.exists())
    }

    @Test
    fun `rejects symlinked backups root pointing to external directory on restore and backup`() {
        build(mapOf(a to setOf(aGen)))
        val externalBackups = File(tmp, "external_backups").apply { mkdirs() }
        File(externalBackups, "kotlin/p1/AGen.kt").apply {
            parentFile.mkdirs()
            writeText("external content")
        }
        File(caches, "backups").deleteRecursively()
        createSymlink(File(caches, "backups").toPath(), externalBackups.toPath())

        // Restore (early exit) must reject symlinked backups root
        out.deleteRecursively()
        assertThrows(InternalKSPException::class.java) {
            canExitEarly()
        }
        assertFalse(aGen.exists(), "must not restore from symlinked backups dir")
        assertFalse(upToDate.exists())

        // Backup write (updateCachesAndOutputs) must also reject symlinked backups root
        upToDate.createNewFile()
        val newGen = gen("kotlin/p1/NewGen.kt")
        val externalNewBackup = File(externalBackups, "kotlin/p1/NewGen.kt")
        context().run {
            val dirty = calcDirtyFiles(listOf(FakeKSFile(a)))
            assertThrows(InternalKSPException::class.java) {
                updateCachesAndOutputs(
                    dirty,
                    setOf(newGen),
                    mapOf(a.relativeTo(base) to setOf(newGen.relativeTo(base)))
                )
            }
        }
        assertFalse(externalNewBackup.exists(), "must not back up into symlinked backups dir")
        assertFalse(upToDate.exists())
    }

    @Test
    fun `rejects symlinked leaf and intermediate directories inside backups and outputDir`() {
        val externalFile = File(tmp, "external.txt").apply { writeText("EXTERNAL_CONTENT") }
        val externalDir = File(tmp, "external_dir").apply { mkdirs() }
        File(externalDir, "Other.kt").writeText("EXTERNAL_CONTENT")

        // Case 1: Symlinked leaf file inside backups/
        build(mapOf(a to setOf(aGen)))
        val backupFile = File(caches, "backups/kotlin/p1/AGen.kt").apply { delete() }
        createSymlink(backupFile.toPath(), externalFile.toPath())
        out.deleteRecursively()

        assertThrows(InternalKSPException::class.java) { canExitEarly() }
        assertFalse(aGen.exists())
        assertFalse(upToDate.exists())

        // Case 2: Symlinked intermediate directory inside backups/
        caches.deleteRecursively()
        out.deleteRecursively()
        val gen2 = gen("kotlin/p1/AGen.kt")
        build(mapOf(a to setOf(gen2)))
        File(caches, "backups/kotlin/p1").deleteRecursively()
        createSymlink(File(caches, "backups/kotlin/p1").toPath(), externalDir.toPath())
        out.deleteRecursively()

        context().run {
            val dirty = calcDirtyFiles(listOf(FakeKSFile(a)))
            assertThrows(InternalKSPException::class.java) {
                updateCachesAndOutputs(dirty, emptySet(), emptyMap())
            }
        }
        assertFalse(gen2.exists())
        assertFalse(upToDate.exists())

        // Case 3: Dangling symlink inside kspOutputDir
        caches.deleteRecursively()
        out.deleteRecursively()
        val gen3 = gen("kotlin/p1/AGen.kt")
        build(mapOf(a to setOf(gen3)))
        gen3.delete()
        val danglingTarget = File(tmp, "nonexistent_target.kt")
        createSymlink(gen3.toPath(), danglingTarget.toPath())

        assertThrows(InternalKSPException::class.java) { canExitEarly() }
        assertFalse(danglingTarget.exists())
        assertFalse(upToDate.exists())

        // Case 4: Symlinked intermediate directory inside kspOutputDir on updateOutputs
        caches.deleteRecursively()
        out.deleteRecursively()
        val gen4 = gen("kotlin/p1/AGen.kt")
        build(mapOf(a to setOf(gen4)))
        File(out, "kotlin/p1").deleteRecursively()
        createSymlink(File(out, "kotlin/p1").toPath(), externalDir.toPath())

        context().run {
            val dirty = calcDirtyFiles(listOf(FakeKSFile(a)))
            assertThrows(InternalKSPException::class.java) {
                updateCachesAndOutputs(dirty, emptySet(), emptyMap())
            }
        }
        assertFalse(File(externalDir, "AGen.kt").exists())
        assertFalse(upToDate.exists())
    }

    @Test
    fun `allows symlinked ancestor directory above projectBaseDir, cachesDir, and kspOutputDir`() {
        val realRoot = File(tmp, "real_root").apply { mkdirs() }
        val symlinkRoot = File(tmp, "sym_root")
        createSymlink(symlinkRoot.toPath(), realRoot.toPath())

        val symBase = File(symlinkRoot, "project")
        val symCaches = File(symBase, "build/kspCaches/android/debug")
        val symOut = File(symBase, "build/generated/ksp/android/debug")
        val symSrc = File(symBase, "src/main/kotlin/p1/A.kt").apply {
            parentFile.mkdirs()
            writeText("package p1")
        }
        val symGen = File(symOut, "kotlin/p1/AGen.kt").apply {
            parentFile.mkdirs()
            writeText("gen symlink ancestor")
        }

        build(
            sourceToOutputs = mapOf(symSrc to setOf(symGen)),
            sources = listOf(symSrc),
            customBase = symBase,
            customCaches = symCaches,
            customOut = symOut,
        )

        symOut.deleteRecursively()
        assertTrue(canExitEarly(customBase = symBase, customCaches = symCaches, customOut = symOut))
        assertEquals("gen symlink ancestor", symGen.readText())

        symOut.deleteRecursively()
        context(customBase = symBase, customCaches = symCaches, customOut = symOut).run {
            val dirty = calcDirtyFiles(listOf(FakeKSFile(symSrc)))
            updateCachesAndOutputs(dirty, emptySet(), emptyMap())
            closeFiles()
        }
        assertEquals("gen symlink ancestor", symGen.readText())
    }

    @Test
    fun `full rebuild clears stale or changed sourceToOutputs entries`() {
        build(mapOf(a to setOf(aGen)))
        val target = File(base, "build/generated/ksp/android/release/kotlin/com/app/Changed.kt")
        addSourceToOutputsEntry("build/generated/ksp/android/release/kotlin/com/app/Changed.kt")
        upToDate.delete() // Force rebuild == true
        assertFalse(canExitEarly(), "rebuild == true must return false rather than throwing on changed clean outputs")

        val freshGen = gen("kotlin/p1/AGen.kt")
        build(mapOf(a to setOf(freshGen)))

        assertFalse(target.exists(), "rebuild must not restore changed entry")
        assertTrue(upToDate.exists(), "rebuild must succeed and mark caches up-to-date")
        val persistedMap = FileToFilesMap(File(caches, "sourceToOutputs"))
        assertFalse(File("changed") in persistedMap, "changed key must be purged on rebuild")
    }

    @Test
    fun `recovers cleanly on subsequent rebuild after rejecting changed sourceToOutputs`() {
        build(mapOf(a to setOf(aGen)))
        val target = File(base, "build/generated/ksp/android/release/kotlin/com/app/Changed.kt")
        addSourceToOutputsEntry("build/generated/ksp/android/release/kotlin/com/app/Changed.kt")

        // Incremental run rejects changed path and invalidates caches.uptodate.
        assertThrows(InternalKSPException::class.java) {
            canExitEarly()
        }
        assertFalse(upToDate.exists())
        assertFalse(target.exists())

        // Subsequent run sees rebuild == true and recovers cleanly without manual cache deletion.
        val freshGen = gen("kotlin/p1/AGen.kt")
        build(mapOf(a to setOf(freshGen)))

        assertTrue(upToDate.exists())
        assertFalse(target.exists())
        assertTrue(canExitEarly())
        assertEquals("gen kotlin/p1/AGen.kt", freshGen.readText())
    }

    @Test
    fun `updateCachesAndOutputs performs no partial backups when a clean output fails validation`() {
        build(mapOf(a to setOf(aGen)))
        val dirtySource = src("p1/B.kt")
        val newGen = gen("kotlin/p1/BGen.kt")
        val newGenBackup = File(caches, "backups/kotlin/p1/BGen.kt")
        addSourceToOutputsEntry("build/generated/ksp/android/release/kotlin/com/app/Changed.kt")

        context(modified = listOf(dirtySource)).run {
            val dirty = calcDirtyFiles(listOf(FakeKSFile(a), FakeKSFile(dirtySource)))
            assertThrows(InternalKSPException::class.java) {
                updateCachesAndOutputs(
                    dirty,
                    setOf(newGen),
                    mapOf(dirtySource.relativeTo(base) to setOf(newGen.relativeTo(base)))
                )
            }
        }

        assertFalse(newGenBackup.exists(), "valid dirty outputs must not be backed up if any path fails validation")
        assertFalse(upToDate.exists())
    }

    @Test
    fun `rejects symlinked kspOutputDir root`() {
        build(mapOf(a to setOf(aGen)))
        val externalOut = File(tmp, "external_out").apply { mkdirs() }
        out.deleteRecursively()
        createSymlink(out.toPath(), externalOut.toPath())

        assertThrows(InternalKSPException::class.java) {
            canExitEarly()
        }
        assertFalse(File(externalOut, "kotlin/p1/AGen.kt").exists())
        assertFalse(upToDate.exists())

        upToDate.createNewFile()
        context().run {
            val dirty = calcDirtyFiles(listOf(FakeKSFile(a)))
            assertThrows(InternalKSPException::class.java) {
                updateCachesAndOutputs(dirty, emptySet(), emptyMap())
            }
        }
        assertFalse(File(externalOut, "kotlin/p1/AGen.kt").exists())
        assertFalse(upToDate.exists())
    }

    @Test
    fun `rejects output path inside nested cachesDir when cachesDir resides inside outputBaseDir`() {
        val nestedCaches = File(out, "kspCaches")
        val nestedUpToDate = File(nestedCaches, "caches.uptodate")
        val validGen = gen("kotlin/p1/AGen.kt")
        build(mapOf(a to setOf(validGen)), customCaches = nestedCaches)

        val cacheTarget = File(nestedCaches, "backups/kotlin/p1/AGen.kt")
        val beforeContent = cacheTarget.readText()
        File(nestedCaches, "backups/kspCaches/backups/kotlin/p1").mkdirs()
        File(nestedCaches, "backups/kspCaches/backups/kotlin/p1/AGen.kt").writeText("changed")
        addSourceToOutputsEntry("build/generated/ksp/android/debug/kspCaches/backups/kotlin/p1/AGen.kt", nestedCaches)

        assertThrows(InternalKSPException::class.java) {
            canExitEarly(customCaches = nestedCaches)
        }
        assertEquals(beforeContent, cacheTarget.readText())
        assertFalse(nestedUpToDate.exists())

        nestedUpToDate.createNewFile()
        context(customCaches = nestedCaches).run {
            val dirty = calcDirtyFiles(listOf(FakeKSFile(a)))
            assertThrows(InternalKSPException::class.java) {
                updateCachesAndOutputs(dirty, emptySet(), emptyMap())
            }
        }
        assertEquals(beforeContent, cacheTarget.readText())
        assertFalse(nestedUpToDate.exists())
    }

    @Test
    fun `rejects existing leaf symlink inside kspOutputDir during updateCachesAndOutputs`() {
        val externalTarget = File(tmp, "external_leaf.txt").apply { writeText("EXTERNAL_ORIGINAL") }

        // Case 1: Clean output to be restored is an existing leaf symlink in kspOutputDir
        build(mapOf(a to setOf(aGen)))
        aGen.delete()
        createSymlink(aGen.toPath(), externalTarget.toPath())

        context().run {
            val dirty = calcDirtyFiles(listOf(FakeKSFile(a)))
            assertThrows(InternalKSPException::class.java) {
                updateCachesAndOutputs(dirty, emptySet(), emptyMap())
            }
        }
        assertEquals("EXTERNAL_ORIGINAL", externalTarget.readText())
        assertFalse(upToDate.exists())

        // Case 2: Dirty output to be backed up is an existing leaf symlink in kspOutputDir
        caches.deleteRecursively()
        out.deleteRecursively()
        val gen2 = gen("kotlin/p1/AGen.kt")
        build(mapOf(a to setOf(gen2)))
        val dirtyLeaf = File(out, "kotlin/p1/DirtyLeaf.kt").apply { parentFile.mkdirs() }
        createSymlink(dirtyLeaf.toPath(), externalTarget.toPath())

        context(modified = listOf(a)).run {
            val dirty = calcDirtyFiles(listOf(FakeKSFile(a)))
            assertThrows(InternalKSPException::class.java) {
                updateCachesAndOutputs(
                    dirty,
                    setOf(dirtyLeaf),
                    mapOf(a.relativeTo(base) to setOf(dirtyLeaf.relativeTo(base)))
                )
            }
        }
        assertFalse(File(caches, "backups/kotlin/p1/DirtyLeaf.kt").exists())
        assertFalse(upToDate.exists())
    }

    @Test
    fun `rejects out-of-bounds, traversal, and nested-cachesDir paths in dirty outputs`() {
        out.mkdirs()
        val outsideGen = File(base, "build/generated/ksp/android/release/kotlin/Changed.kt").apply {
            parentFile.mkdirs()
            writeText("outside")
        }
        val traversalGen = File(out, "../release/kotlin/ChangedTraversal.kt").apply {
            parentFile.mkdirs()
            writeText("traversal")
        }
        for (badDirty in listOf(outsideGen, traversalGen)) {
            caches.deleteRecursively()
            context().run {
                val dirty = calcDirtyFiles(listOf(FakeKSFile(a)))
                assertThrows(InternalKSPException::class.java) {
                    updateCachesAndOutputs(
                        dirty,
                        setOf(badDirty),
                        mapOf(a.relativeTo(base) to setOf(badDirty.relativeTo(base)))
                    )
                }
            }
            assertFalse(File(caches, "backups/release/kotlin/${badDirty.name}").exists())
            assertFalse(upToDate.exists())
        }

        val nestedCaches = File(out, "kspCaches")
        val nestedTarget = File(nestedCaches, "nested.txt").apply {
            parentFile.mkdirs()
            writeText("nested")
        }
        context(customCaches = nestedCaches).run {
            val dirty = calcDirtyFiles(listOf(FakeKSFile(a)))
            assertThrows(InternalKSPException::class.java) {
                updateCachesAndOutputs(
                    dirty,
                    setOf(nestedTarget),
                    mapOf(a.relativeTo(base) to setOf(nestedTarget.relativeTo(base)))
                )
            }
        }
        assertFalse(File(nestedCaches, "caches.uptodate").exists())
    }

    @Test
    fun `rejects output path when cachesDir equals kspOutputDir or matches case-insensitively`() {
        // Case 1: cachesDir == kspOutputDir
        val target = gen("kotlin/p1/AGen.kt")
        context(customCaches = out, customOut = out).run {
            val dirty = calcDirtyFiles(listOf(FakeKSFile(a)))
            assertThrows(InternalKSPException::class.java) {
                updateCachesAndOutputs(
                    dirty,
                    setOf(target),
                    mapOf(a.relativeTo(base) to setOf(target.relativeTo(base)))
                )
            }
        }

        // Case 2: nested cachesDir targeted via different case on case-insensitive filesystems (macOS/Windows)
        val nestedCaches = File(out, "kspCaches")
        val validGen = gen("kotlin/p1/Valid.kt")
        build(mapOf(a to setOf(validGen)), customCaches = nestedCaches)
        if (File(out, "KspCaches").exists()) {
            val cacheFile = File(nestedCaches, "backups/kotlin/p1/Valid.kt")
            val before = cacheFile.readText()
            addSourceToOutputsEntry("build/generated/ksp/android/debug/KspCaches/backups/kotlin/p1/Valid.kt", nestedCaches)
            assertThrows(InternalKSPException::class.java) {
                canExitEarly(customCaches = nestedCaches)
            }
            assertEquals(before, cacheFile.readText())
            assertFalse(File(nestedCaches, "caches.uptodate").exists())
        }
    }

    @Test
    fun `deduplicates non-canonical paths between dirty outputs and clean sourceToOutputs entries`() {
        build(mapOf(a to setOf(aGen)))
        // Modify aGen to represent a freshly regenerated dirty output and add non-canonical clean duplicates.
        aGen.writeText("fresh dirty content")
        addSourceToOutputsEntry("build/generated/ksp/android/debug/kotlin/p1/./AGen.kt")
        FileToFilesMap(File(caches, "sourceToOutputs")).apply {
            put(File("changed2"), listOf(File("build/generated/ksp/android/debug/kotlin/p1/sub/../AGen.kt")))
            flush()
        }

        val otherDirty = src("p1/Other.kt")
        val otherGen = gen("kotlin/p1/OtherGen.kt")
        context(modified = listOf(a, otherDirty)).run {
            val dirty = calcDirtyFiles(listOf(FakeKSFile(a), FakeKSFile(otherDirty)))
            updateCachesAndOutputs(
                dirty,
                setOf(aGen, otherGen),
                mapOf(
                    a.relativeTo(base) to setOf(aGen.relativeTo(base)),
                    otherDirty.relativeTo(base) to setOf(otherGen.relativeTo(base)),
                )
            )
            closeFiles()
        }

        assertEquals("fresh dirty content", aGen.readText(), "non-canonical clean duplicate must not overwrite dirty output")
        assertEquals("fresh dirty content", File(caches, "backups/kotlin/p1/AGen.kt").readText())
    }

    private fun createSymlink(link: Path, target: Path) {
        link.parent?.toFile()?.mkdirs()
        try {
            Files.createSymbolicLink(link, target)
        } catch (e: UnsupportedOperationException) {
            assumeTrue(false, "Symbolic links unsupported: ${e.message}")
        } catch (e: FileSystemException) {
            assumeTrue(false, "Symbolic link creation unavailable: ${e.message}")
        }
    }

    private fun src(path: String) = File(base, "src/main/kotlin/$path").apply {
        parentFile.mkdirs()
        writeText("package p1")
    }

    private fun gen(path: String, root: File = out) = File(root, path).apply {
        parentFile.mkdirs()
        writeText("gen $path")
    }

    private fun context(
        modified: List<File> = emptyList(),
        removed: List<File> = emptyList(),
        changed: List<String> = emptyList(),
        customBase: File = base,
        customCaches: File = caches,
        customOut: File = out,
    ) = IncrementalContextAA(
        isIncremental = true,
        lookupTracker = DualLookupTracker(),
        anyChangesWildcard = File(ANY_CHANGES),
        loggingOptions = IncrementalContextLoggingOptions(false, null),
        baseDir = customBase,
        cachesDir = customCaches,
        kspOutputDir = customOut,
        knownModified = modified,
        knownRemoved = removed,
        changedClasses = changed,
    )

    private fun build(
        sourceToOutputs: Map<File, Set<File>>,
        outputs: Set<File> = sourceToOutputs.values.flatten().toSet(),
        sources: List<File> = listOf(a),
        customBase: File = base,
        customCaches: File = caches,
        customOut: File = out,
    ) {
        context(customBase = customBase, customCaches = customCaches, customOut = customOut).run {
            val dirty = calcDirtyFiles(sources.map(::FakeKSFile))
            val relative = sourceToOutputs.entries.associate { (src, outs) ->
                src.relativeTo(customBase) to outs.map { it.relativeTo(customBase) }.toSet()
            }
            updateCachesAndOutputs(dirty, outputs, relative)
            closeFiles()
        }
    }

    private fun addSourceToOutputsEntry(path: String, customCaches: File = caches) {
        FileToFilesMap(File(customCaches, "sourceToOutputs")).apply {
            put(File("changed"), listOf(File(path)))
            flush()
        }
    }

    private fun canExitEarly(
        customBase: File = base,
        customCaches: File = caches,
        customOut: File = out,
    ): Boolean {
        val ctx = context(customBase = customBase, customCaches = customCaches, customOut = customOut)
        return ctx.tryEarlyExitIfClean { emptyList() }.also { exited ->
            if (!exited) ctx.closeFiles()
        }
    }

    private class FakeKSFile(file: File) : KSFile {
        override val filePath = file.path
        override val fileName = file.name
        override val packageName = KSNameImpl.getCached("p1")
        override val declarations = emptySequence<Nothing>()
        override val annotations = emptySequence<Nothing>()
        override val origin = Origin.KOTLIN
        override val location = FileLocation(filePath, 1)
        override val parent = null
        override fun <D, R> accept(visitor: KSVisitor<D, R>, data: D): R = visitor.visitFile(this, data)
    }

    private companion object {
        const val ANY_CHANGES = "<any>"
    }
}
