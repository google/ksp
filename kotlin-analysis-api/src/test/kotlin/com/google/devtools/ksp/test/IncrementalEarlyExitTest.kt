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
import com.google.devtools.ksp.KspExperimental
import com.google.devtools.ksp.common.ClasspathReads
import com.google.devtools.ksp.common.FileToFilesMap
import com.google.devtools.ksp.common.FileToSymbolsMap
import com.google.devtools.ksp.common.LookupSymbolWrapper
import com.google.devtools.ksp.common.NoSourceFile
import com.google.devtools.ksp.common.ReadTrackingJvmDependenciesIndex
import com.google.devtools.ksp.common.impl.KSNameImpl
import com.google.devtools.ksp.getDeclaredProperties
import com.google.devtools.ksp.impl.CommandLineKSPLogger
import com.google.devtools.ksp.impl.DualLookupTracker
import com.google.devtools.ksp.impl.IncrementalContextAA
import com.google.devtools.ksp.impl.KSPLoader
import com.google.devtools.ksp.impl.KotlinSymbolProcessing
import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPJvmConfig
import com.google.devtools.ksp.processing.KspGradleLogger.Companion.LOGGING_LEVEL_WARN
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.FileLocation
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFile
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSVisitor
import com.google.devtools.ksp.symbol.Origin
import com.intellij.testFramework.LightVirtualFile
import org.jetbrains.kotlin.cli.jvm.index.JavaFileExtension
import org.jetbrains.kotlin.cli.jvm.index.JavaFileExtensions
import org.jetbrains.kotlin.cli.jvm.index.JvmDependenciesDynamicCompoundIndex
import org.jetbrains.kotlin.cli.jvm.index.JvmDependenciesIndex
import org.jetbrains.kotlin.incremental.components.Position
import org.jetbrains.kotlin.incremental.components.ScopeKind
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.ObjectOutputStream
import java.nio.file.FileSystemException
import java.util.function.Supplier

/**
 * Tests for [IncrementalContextAA.tryEarlyExitIfClean]: KSP skips the session and the processors when an incremental
 * run has nothing dirty.
 *
 * Most tests run one full incremental build with [build], then ask [canExitEarly] whether the next run may be skipped.
 */
class IncrementalEarlyExitTest {
    @TempDir
    lateinit var tmp: File

    private val base by lazy { File(tmp, "project") }
    private val caches by lazy { File(tmp, "caches") }
    private val out by lazy { File(tmp, "out") }
    private val upToDate by lazy { File(caches, "caches.uptodate") }

    private val a by lazy { src("p1/A.kt") }
    private val aGen by lazy { gen("p1/AGen.kt") }
    private val aGenBackup by lazy { File(caches, "backups/kotlin/p1/AGen.kt") }

    @Test
    fun `exits early and restores all outputs when the classpath change is unrelated`() {
        val aGen2 = gen("p1/AGen2.kt") // Generated in round 2, from AGen.kt.
        build(mapOf(a to setOf(aGen), aGen to setOf(aGen2)))
        out.deleteRecursively() // As callers that clean the outputs before each run do.
        val cacheFiles = listOf("symbols", "sealed", "sourceToOutputs").map { File(caches, it) }
        cacheFiles.forEach { it.setLastModified(10_000) }

        assertTrue(canExitEarly(changed = listOf("p1.Unrelated")))

        assertEquals("gen p1/AGen.kt", aGen.readText())
        assertEquals("gen p1/AGen2.kt", aGen2.readText())
        cacheFiles.forEach { assertEquals(10_000, it.lastModified(), "$it must not be rewritten") }
    }

    @Test
    fun `restores outputs that were edited since the last run, like the full path`() {
        build(mapOf(a to setOf(aGen)))
        aGen.writeText("edited")

        assertTrue(canExitEarly())
        assertEquals("gen p1/AGen.kt", aGen.readText())
    }

    @Test
    fun `does not copy outputs that still match their backups`() {
        build(mapOf(a to setOf(aGen)))
        // Same size and timestamp as the backup, so the early exit takes it to be unchanged.
        aGen.writeText("GEN p1/AGen.kt")
        aGen.setLastModified(aGenBackup.lastModified())

        assertTrue(canExitEarly())
        assertEquals("GEN p1/AGen.kt", aGen.readText())
    }

    @Test
    fun `restores outputs with the same size as their backups but a different timestamp`() {
        build(mapOf(a to setOf(aGen)))
        aGen.writeText("GEN p1/AGen.kt")
        aGen.setLastModified(aGenBackup.lastModified() + 2_000)

        assertTrue(canExitEarly())
        assertEquals("gen p1/AGen.kt", aGen.readText())
    }

    @Test
    fun `no early exit when not incremental, on the first build, or when sources changed`() {
        assertFalse(canExitEarly(), "first build: there are no caches yet")
        build(mapOf(a to setOf(aGen)))

        assertFalse(canExitEarly(incremental = false))
        assertFalse(canExitEarly(modified = listOf(a)))
        assertFalse(canExitEarly(removed = listOf(a)))
    }

    @Test
    fun `no early exit when a changed class was looked up by a source`() {
        val j = src("p1/J.java")
        build(mapOf(a to setOf(aGen)), sources = listOf(a, j), recordLookups = { tracker ->
            tracker.classTracker.record(a.path, Position.NO_POSITION, "p1", ScopeKind.PACKAGE, "UsedClass")
            tracker.symbolTracker.record(j.path, Position.NO_POSITION, "p1", ScopeKind.PACKAGE, "UsedSymbol")
        })

        assertFalse(canExitEarly(changed = listOf("p1.UsedClass")), "class lookup from a Kotlin file")
        assertFalse(canExitEarly(changed = listOf("p1.UsedSymbol")), "symbol lookup, as recorded for Java files")
        assertTrue(canExitEarly(changed = listOf("p1.Unrelated")))
    }

    @Test
    fun `exits early after a modified or removed source stops referencing a classpath symbol`() {
        val j = src("p1/J.java")
        val kept = src("p1/Kept.kt")
        val removed = src("p1/Removed.kt")
        build(mapOf(a to setOf(aGen)), sources = listOf(a, j, kept, removed), recordLookups = { tracker ->
            tracker.classTracker.record(a.path, Position.NO_POSITION, "p1", ScopeKind.PACKAGE, "OldClass")
            tracker.symbolTracker.record(j.path, Position.NO_POSITION, "p1", ScopeKind.PACKAGE, "OldSymbol")
            tracker.classTracker.record(kept.path, Position.NO_POSITION, "p1", ScopeKind.PACKAGE, "StillUsed")
            tracker.classTracker.record(removed.path, Position.NO_POSITION, "p1", ScopeKind.PACKAGE, "RemovedClass")
        })
        assertFalse(canExitEarly(changed = listOf("p1.OldClass")))
        assertFalse(canExitEarly(changed = listOf("p1.OldSymbol")))
        assertFalse(canExitEarly(changed = listOf("p1.RemovedClass")))

        val unnormalizedRemoved = File(removed.parentFile, "..${File.separator}p1${File.separator}${removed.name}")
        build(
            mapOf(a to setOf(aGen)),
            modified = listOf(a, j),
            removed = listOf(unnormalizedRemoved),
            sources = listOf(a, j, kept),
            recordLookups = { tracker ->
                tracker.classTracker.record(a.path, Position.NO_POSITION, "p1", ScopeKind.PACKAGE, "NewClass")
            },
        )

        assertTrue(canExitEarly(changed = listOf("p1.OldClass")), "stale class lookup on modified Kotlin file")
        assertTrue(canExitEarly(changed = listOf("p1.OldSymbol")), "stale symbol lookup on modified Java file")
        assertTrue(canExitEarly(changed = listOf("p1.RemovedClass")), "stale class lookup on removed source")
        assertFalse(canExitEarly(changed = listOf("p1.NewClass")), "new lookup on modified file must stay")
        assertFalse(canExitEarly(changed = listOf("p1.StillUsed")), "lookup on untouched file must stay")
    }

    @Test
    fun `exits early after a removed output stops referencing a classpath symbol`() {
        // `out` is a sibling of `base`, so `aGen` is stored under a `..` relative path and requires normalization.
        build(mapOf(a to setOf(aGen)), sources = listOf(a, aGen), recordLookups = { tracker ->
            tracker.classTracker.record(a.path, Position.NO_POSITION, "p1", ScopeKind.PACKAGE, "SourceDep")
            tracker.classTracker.record(aGen.path, Position.NO_POSITION, "p1", ScopeKind.PACKAGE, "GenClass")
            tracker.symbolTracker.record(aGen.path, Position.NO_POSITION, "p1", ScopeKind.PACKAGE, "GenSymbol")
        })
        assertFalse(canExitEarly(changed = listOf("p1.GenClass")))
        assertFalse(canExitEarly(changed = listOf("p1.GenSymbol")))

        // Drop `aGen`; it is recorded under removedOutputsKey and purged on the next calcDirtyFiles run.
        build(sourceToOutputs = emptyMap(), modified = listOf(a), sources = listOf(a), recordLookups = { tracker ->
            tracker.classTracker.record(a.path, Position.NO_POSITION, "p1", ScopeKind.PACKAGE, "SourceDep")
        })
        build(sourceToOutputs = emptyMap(), sources = listOf(a))

        assertTrue(canExitEarly(changed = listOf("p1.GenClass")), "stale class lookup on removed sibling output")
        assertTrue(canExitEarly(changed = listOf("p1.GenSymbol")), "stale symbol lookup on removed sibling output")
        assertFalse(canExitEarly(changed = listOf("p1.SourceDep")), "lookup on kept source must stay")
    }

    @Test
    fun `no early exit when a changed class has a NoSourceFile output`() {
        build(mapOf(File(NoSourceFile(base, "p1.L4").filePath) to setOf(aGen)))

        assertFalse(canExitEarly(changed = listOf("p1.L4")))
        assertTrue(canExitEarly(changed = listOf("p1.Unrelated")))
    }

    @Test
    fun `an aggregating output only prevents the early exit if something read from the classpath changed`() {
        build(mapOf(File(base, ANY_CHANGES) to setOf(aGen))) { it.recordReads() }
        assertReadsPreventEarlyExit()
    }

    @Test
    fun `an output without sources only prevents the early exit if something read from the classpath changed`() {
        build(sourceToOutputs = emptyMap(), outputs = setOf(aGen)) { it.recordReads() } // Dependencies(false)
        assertReadsPreventEarlyExit()
    }

    private fun ClasspathReads.recordReads() {
        recordClass("p2.Read")
        recordClass("p2.Outer\$Inner")
        recordMissingClass("p2.missing")
        recordPackage("p3")
    }

    private fun assertReadsPreventEarlyExit() {
        listOf(
            "p2.Read", "p2.Read.Nested", "p2.Read\$Nested", "p2.Outer", "p2.Outer.Inner", "p2.Outer\$Inner",
            "p2.missing", "p3.New", "p3.New.Nested",
        ).forEach {
            assertFalse(canExitEarly(changed = listOf("p1.Unrelated", it)), it)
        }
        listOf("p2.Unrelated", "p2.Reader", "p2.missing.Unrelated", "p2", "p31.New").forEach {
            assertTrue(canExitEarly(changed = listOf(it)), it)
        }
        assertTrue(canExitEarly())
        File(caches, "classpathReads").delete()
        assertFalse(canExitEarly(), "written by an older KSP that didn't record reads")
    }

    @Test
    fun `reads of a run without aggregating outputs replace older ones`() {
        build(mapOf(File(base, ANY_CHANGES) to setOf(aGen))) { it.recordReads() }
        build(mapOf(a to setOf(aGen)), modified = listOf(a))
        assertFalse(File(caches, "classpathReads").exists())
    }

    @Test
    fun `classpathReads creates parent dirs, handles root package, and fails closed on corrupt files`() {
        val nested = File(tmp, "nested${File.separator}dir${File.separator}classpathReads")
        ClasspathReads(nested).apply {
            recordClass("p2.Outer\$Inner")
            store()
        }
        assertTrue(nested.isFile)
        assertTrue(ClasspathReads(nested).areStoredReadsAffectedBy(listOf("p2.Outer.Inner")))
        assertTrue(ClasspathReads(nested).areStoredReadsAffectedBy(listOf("p2.Outer\$Inner")))
        assertTrue(ClasspathReads(nested).areStoredReadsAffectedBy(listOf("p2.Outer")), "outer class changed")
        assertFalse(
            ClasspathReads(nested).areStoredReadsAffectedBy(listOf("p2")),
            "p2 is the package, not an outer class",
        )
        assertFalse(ClasspathReads(nested).areStoredReadsAffectedBy(listOf("p2.Other")))

        val root = File(tmp, "rootReads")
        ClasspathReads(root).apply {
            recordPackage("")
            store()
        }
        assertFalse(ClasspathReads(root).areStoredReadsAffectedBy(emptyList()))
        assertTrue(ClasspathReads(root).areStoredReadsAffectedBy(listOf("Root")))
        assertTrue(ClasspathReads(root).areStoredReadsAffectedBy(listOf("Root\$Inner")))
        assertTrue(ClasspathReads(root).areStoredReadsAffectedBy(listOf("p1.Other")))

        build(mapOf(File(base, ANY_CHANGES) to setOf(aGen))) { it.recordReads() }
        val file = File(caches, "classpathReads")
        val validBytes = file.readBytes()
        val validText = validBytes.decodeToString()
        val readIdx = validText.indexOf("+p2.Read") + "+p2.Rea".length
        assertEquals('d', validText[readIdx])
        val flippedAscii = validBytes.copyOf().apply { this[readIdx] = 'e'.code.toByte() }
        val flippedUtf8 = validBytes.copyOf().apply { this[readIdx] = 0xFF.toByte() }
        val lastHexIdx = validText.trimEnd().lastIndex
        val flippedCrc = validText.toCharArray().apply { this[lastHexIdx] = if (this[lastHexIdx] == '0') '1' else '0' }
            .concatToString().toByteArray()
        val invalidContents = mapOf(
            "empty" to byteArrayOf(),
            "legacy unversioned" to "+p2.Read\n".toByteArray(),
            "wrong version" to "#ksp-classpath-reads-v0\n+p2.Read\n#end 0\n".toByteArray(),
            "truncated without end sentinel" to validText.substringBeforeLast("#end ").toByteArray(),
            "footer without checksum" to "${validText.substringBeforeLast("#end ")}#end\n".toByteArray(),
            "flipped body byte" to flippedAscii,
            "invalid utf-8 in body" to flippedUtf8,
            "wrong checksum" to flippedCrc,
            "trailing data after end sentinel" to "$validText+p2.Extra\n".toByteArray(),
            "malformed entry" to "#ksp-classpath-reads-v2\nbad\n#end 0\n".toByteArray(),
            "invalid header utf-8" to byteArrayOf(0x23, 0xFF.toByte(), 0xFE.toByte()),
        )
        invalidContents.forEach { (label, bytes) ->
            file.writeBytes(bytes)
            assertFalse(canExitEarly(), "$label with no changed classes must fail closed")
            assertFalse(canExitEarly(changed = listOf("p2.Read")), "$label with changed read class must fail closed")
            assertFalse(canExitEarly(changed = listOf("p1.Unrelated")), "$label with unrelated change must fail closed")
        }
        file.delete()
        file.mkdir()
        assertFalse(canExitEarly(), "directory instead of file must fail closed")
    }

    @Test
    fun `classpath read tracking is skipped and fails closed when disabled`() {
        context(incremental = false, trackClasspathReads = true).run {
            assertNull(classpathReads)
            closeFiles()
        }
        context(incremental = true, trackClasspathReads = false).run {
            assertNull(classpathReads)
            closeFiles()
        }

        build(mapOf(File(base, ANY_CHANGES) to setOf(aGen))) { it.recordReads() }
        val file = File(caches, "classpathReads")
        assertTrue(file.isFile)
        assertTrue(canExitEarly(trackClasspathReads = true))
        assertFalse(canExitEarly(trackClasspathReads = false), "stale file must not enable early exit when tracking is off")
        assertFalse(canExitEarly(changed = listOf("p1.Unrelated"), trackClasspathReads = false))

        build(mapOf(File(base, ANY_CHANGES) to setOf(aGen)), modified = listOf(a), trackClasspathReads = false)
        assertFalse(file.exists(), "stale classpathReads must be removed when tracking is off")

        build(mapOf(a to setOf(aGen)), modified = listOf(a), trackClasspathReads = false)
        assertTrue(canExitEarly(trackClasspathReads = false), "isolating outputs still exit early when tracking is off")

        caches.deleteRecursively()
        val agg = processor { _, cg -> cg.createNewFile(Dependencies(true), "p1", "Agg").close() }
        assertEquals(
            KotlinSymbolProcessing.ExitCode.OK,
            KotlinSymbolProcessing(config(incremental = false), listOf(agg), CommandLineKSPLogger()).execute(),
        )
        assertFalse(file.exists(), "non-incremental runs must not write classpathReads")
    }

    @Test
    fun `no early exit when the caches predate tracking of outputs without sources`() {
        build(mapOf(a to setOf(aGen)))
        FileToFilesMap(File(caches, "sourceToOutputs")).apply {
            val key = keys.single { it.path.startsWith("<This is a virtual key for unassociated outputs") }
            assertEquals(emptyList<File>(), remove(key), "the key is written even when there are no such outputs")
            flush()
        }

        assertFalse(canExitEarly())
    }

    @Test
    fun `sealed subclasses only prevent the early exit if sources changed`() {
        build(mapOf(a to setOf(aGen)))
        FileToSymbolsMap(File(caches, "sealed")).apply {
            put(a.relativeTo(base), listOf(LookupSymbolWrapper("A", "p1")))
            flush()
        }

        val other = src("p1/NewSubclass.kt")
        assertTrue(canExitEarly())
        assertTrue(canExitEarly(changed = listOf("p1.Unrelated")))
        assertFalse(canExitEarly(modified = listOf(other)))
        assertFalse(canExitEarly(removed = listOf(other)))
        // Once KSP runs, files in sealedMap remain in the dirty set.
        context(modified = listOf(other)).run {
            val dirty = calcDirtyFiles(listOf(FakeKSFile(a), FakeKSFile(other))).map { it.filePath }.toSet()
            closeFiles()
            assertEquals(setOf(a.path, other.path), dirty)
        }
    }

    @Test
    fun `no early exit when an output disappeared in the last run`() {
        build(mapOf(a to setOf(aGen)))
        build(sourceToOutputs = emptyMap(), modified = listOf(a)) // A.kt no longer generates AGen.kt.

        assertFalse(canExitEarly())
    }

    @Test
    fun `dropped aggregating output and its round-2 child are pruned and not restored`() {
        val aGen2 = gen("p1/AGen2.kt")
        val aGen2Backup = File(caches, "backups/kotlin/p1/AGen2.kt")
        // Build 1: aggregating AGen.kt generates AGen2.kt in round 2; both are backed up.
        build(mapOf(File(base, ANY_CHANGES) to setOf(aGen), aGen to setOf(aGen2)))

        // Build 2: A.kt changes and nothing is generated, so both outputs are dropped and their backups deleted.
        build(sourceToOutputs = emptyMap(), modified = listOf(a))
        assertFalse(aGenBackup.exists())
        assertFalse(aGen2Backup.exists())
        assertFalse(canExitEarly(), "next run must process once to purge removedOutputsKey")

        // Build 3: the next run processes once to purge the removed outputs; after that, an unrelated change exits
        // early without restoring them.
        build(sourceToOutputs = emptyMap())
        out.deleteRecursively()
        assertTrue(canExitEarly(changed = listOf("p1.Unrelated")))
        assertFalse(aGen.exists())
        assertFalse(aGen2.exists())
    }

    @Test
    fun `dropping an output also associated with a clean NoSourceFile prunes it cleanly`() {
        val noSource = File(NoSourceFile(base, "p1.L4").filePath)
        // Build 1: AGen.kt is generated from A.kt and from the library class p1.L4.
        build(mapOf(a to setOf(aGen), noSource to setOf(aGen)))

        // Build 2: A.kt changes and AGen.kt isn't generated, so it's dropped, also from the clean p1.L4, and its
        // backup deleted.
        build(sourceToOutputs = emptyMap(), modified = listOf(a))
        assertFalse(aGenBackup.exists())

        // Build 3: processes once to purge the removed output; after that, an unrelated change exits early without
        // restoring it.
        build(sourceToOutputs = emptyMap())
        out.deleteRecursively()
        assertTrue(canExitEarly(changed = listOf("p1.Unrelated")))
        assertFalse(aGen.exists())
    }

    @Test
    fun `dropping an output associated with a changed NoSourceFile does not restore it`() {
        val noSource = File(NoSourceFile(base, "p1.L4").filePath)
        // Build 1: AGen.kt is generated only from the library class p1.L4.
        build(mapOf(noSource to setOf(aGen)))

        // Build 2: the outputs are cleaned, as the Gradle plugin does before processing. p1.L4 changes and AGen.kt
        // isn't generated, so it's dropped instead of restored, and its backup deleted.
        out.deleteRecursively()
        build(sourceToOutputs = emptyMap(), changed = listOf("p1.L4"))
        assertFalse(aGen.exists())
        assertFalse(aGenBackup.exists())
        assertFalse(canExitEarly(), "next run must process once to purge removedOutputsKey")

        // Build 3: processes once to purge the removed output; after that, an unrelated change exits early without
        // restoring it.
        build(sourceToOutputs = emptyMap())
        out.deleteRecursively()
        assertTrue(canExitEarly(changed = listOf("p1.Unrelated")))
        assertFalse(aGen.exists())
    }

    @Test
    fun `an output that cannot be restored leads to a full rebuild, not the same failure every run`() {
        build(mapOf(a to setOf(aGen)))
        File(caches, "backups").deleteRecursively()
        out.deleteRecursively()

        assertFalse(canExitEarly())
        assertTrue(upToDate.exists(), "declining the early exit must not touch the caches")
        // The full path then fails as without the early exit, but only after invalidating the caches.
        context().run {
            val dirty = calcDirtyFiles(listOf(FakeKSFile(a)))
            assertThrows(FileSystemException::class.java) { updateCachesAndOutputs(dirty, emptySet(), emptyMap()) }
        }
        assertFalse(upToDate.exists())
    }

    @Test
    fun `early exit and closeFiles skip uninitialized lazy caches and logsDir when logging is off`() {
        assertFalse(caches.exists())
        build(mapOf(a to setOf(aGen)))
        assertFalse(File(caches, "logs").exists(), "logsDir must not be created when incremental logging is off")

        // Corrupt symbols JSON: early exit must neither read nor overwrite it.
        val symbols = File(caches, "symbols")
        symbols.writeText("{not valid json")
        assertTrue(canExitEarly(changed = listOf("p1.Unrelated")))
        assertEquals("{not valid json", symbols.readText())
        assertFalse(File(caches, "logs").exists())

        // closeFilesOnException must not initialize or flush any lazy map.
        val sealed = File(caches, "sealed").apply { writeText("{not valid json") }
        val sourceToOutputs = File(caches, "sourceToOutputs").apply { writeText("{not valid json") }
        val boom = IllegalStateException("boom")
        assertSame(boom, assertThrows(IllegalStateException::class.java) { context().closeFilesOnException { throw boom } })
        assertEquals("{not valid json", sealed.readText())
        assertEquals("{not valid json", sourceToOutputs.readText())

        // Non-incremental or rebuild runs must also skip sourceToOutputs and sealed.
        assertFalse(canExitEarly(incremental = false))
        upToDate.delete()
        assertFalse(canExitEarly())
    }

    @Test
    fun `PersistentMap flush creates missing parent directories and persists entries`() {
        val nested = File(tmp, "missing${File.separator}sub${File.separator}sourceToOutputs")
        FileToFilesMap(nested).apply {
            put(a.relativeTo(base), listOf(aGen.relativeTo(base)))
            flush()
        }
        assertEquals(listOf(aGen.relativeTo(base)), FileToFilesMap(nested)[a.relativeTo(base)])
    }

    @Test
    fun `a failure while restoring outputs invalidates the caches`() {
        build(mapOf(a to setOf(aGen)))
        out.deleteRecursively()
        File(out, "kotlin/p1").apply { parentFile.mkdirs() }.writeText("a file where a directory should be")

        assertThrows(FileSystemException::class.java) { canExitEarly() }
        assertFalse(upToDate.exists())
    }

    @Test
    fun `KSP skips the processors on a clean run`() {
        runKsp(generatesAGen)
        val generated = File(out, "kotlin/p1/AGen.kt")
        out.deleteRecursively()

        val failing = SymbolProcessorProvider { error("processors must not be created on a clean run") }
        runKsp(failing, changed = listOf("other.Unrelated"), log = true)

        assertEquals("gen", generated.readText())
        val log = File(caches, "logs/kspDirtySet.log").readText()
        val aPath = a.relativeTo(base).path // Uses the platform's separator, like the log.
        assertEquals(1, log.lines().count { it.trim() == aPath }, "A.kt is listed once, though source roots overlap")
        assertTrue("Dirty / All: 0.00%" in log)
    }

    @Test
    fun `KSP runs the processors again when there are outputs without sources and reads are unknown`() {
        var created = 0
        val processor = processor { _, codeGenerator ->
            codeGenerator.createNewFile(Dependencies(false), "p1", "Gen").use { it.write("gen".toByteArray()) }
        }
        val counting = SymbolProcessorProvider { created++; processor.create(it) }
        runKsp(counting)
        out.deleteRecursively()
        File(caches, "classpathReads").delete()

        runKsp(counting, changed = listOf("other.Unrelated"))

        assertEquals(2, created)
        assertEquals("gen", File(out, "kotlin/p1/Gen.kt").readText())
    }

    @Test
    fun `KSP loads the processors only when it processes`() {
        var loads = 0
        val loading = Supplier { loads++; listOf(generatesAGen) }

        runKsp(loading)
        runKsp(loading, changed = listOf("other.Unrelated"))

        assertEquals(1, loads, "the clean second run must not load the processors")
    }

    @Test
    fun `an exception from loading the processors propagates and closes the caches`() {
        val failure = IllegalStateException("cannot load processors")

        // With the incremental log, the caches directory holds open log files until the incremental context is closed.
        val thrown = assertThrows(IllegalStateException::class.java) { runKsp(Supplier { throw failure }, log = true) }

        assertSame(failure, thrown)
        assertEquals(emptyList<String>(), openFilesIn(caches))
    }

    @Test
    fun `KSPLoader loads the processors only when KSP processes`() {
        var loads = 0
        val loading = Supplier { loads++; listOf(generatesAGen) }

        assertEquals(0, KSPLoader.loadAndRunKSP(serialized(config()), loading, LOGGING_LEVEL_WARN))
        val unrelatedChange = serialized(config(changed = listOf("other.Unrelated")))
        assertEquals(0, KSPLoader.loadAndRunKSP(unrelatedChange, loading, LOGGING_LEVEL_WARN))

        assertEquals(1, loads, "the clean second run must not load the processors")
    }

    @Test
    fun `KSPLoader runs a list of processors`() {
        assertEquals(0, KSPLoader.loadAndRunKSP(serialized(config()), listOf(generatesAGen), LOGGING_LEVEL_WARN))
        assertEquals("gen", File(out, "kotlin/p1/AGen.kt").readText())
    }

    @Test
    fun `isolating outputs are invalidated when a Kotlin library top-level function changes`() {
        a.writeText("package p1\nval v = listOf(1)\n")
        val resolves = processor { resolver, codeGenerator ->
            val file = resolver.getAllFiles().single()
            file.declarations.filterIsInstance<KSPropertyDeclaration>().single().type.resolve()
            codeGenerator.createNewFile(Dependencies(false, file), "p1", "Gen").use { it.write("gen".toByteArray()) }
        }
        val libs = listOf(STDLIB_JAR)
        runKsp(resolves, libraries = libs)

        assertTrue(processes(resolves, changed = listOf("kotlin.collections.CollectionsKt"), libraries = libs))
        assertFalse(processes(resolves, changed = listOf("java.util.concurrent.Executors"), libraries = libs))
    }

    @Test
    fun `isolating outputs are invalidated when a Kotlin library top-level const in an annotation changes`() {
        a.writeText("package p1\nannotation class Anno(val n: Int)\n@Anno(kotlin.io.DEFAULT_BUFFER_SIZE)\nclass A\n")
        val resolves = processor { resolver, codeGenerator ->
            val cls = resolver.getSymbolsWithAnnotation("p1.Anno").filterIsInstance<KSClassDeclaration>().single()
            cls.annotations.single().arguments.single().value
            codeGenerator.createNewFile(Dependencies(false, cls.containingFile!!), "p1", "Gen")
                .use { it.write("gen".toByteArray()) }
        }
        val libs = listOf(STDLIB_JAR)
        runKsp(resolves, libraries = libs)

        assertTrue(processes(resolves, changed = listOf("kotlin.io.ConstantsKt"), libraries = libs))
        assertFalse(processes(resolves, changed = listOf("java.util.concurrent.Executors"), libraries = libs))
    }

    /** Runs [read] in a processor with an aggregating output, and checks which changes make KSP process again. */
    private fun assertAggregatingReads(
        affecting: List<String>,
        unrelated: List<String>,
        log: Boolean = false,
        read: (Resolver) -> Unit,
    ) {
        val aggregating = processor { resolver, codeGenerator ->
            read(resolver)
            // Associates A.kt, so that it is reprocessed whenever KSP processes.
            val files = resolver.getAllFiles().toList().toTypedArray()
            codeGenerator.createNewFile(Dependencies(true, *files), "p1", "Agg").use { it.write("gen".toByteArray()) }
        }
        val libs = listOf(STDLIB_JAR)
        runKsp(aggregating, libraries = libs, log = log)
        unrelated.forEach { assertFalse(processes(aggregating, listOf(it), libs), "$it is unrelated") }
        affecting.forEach { assertTrue(processes(aggregating, listOf(it), libs), "$it was read") }
    }

    @Test
    fun `aggregating outputs depend on library classes reached from sources`() {
        a.writeText("package p1\nclass A : kotlin.collections.AbstractMutableList<Int>()\n")
        assertAggregatingReads(
            log = true,
            affecting = listOf(
                "kotlin.collections.AbstractMutableList", // Named in the source.
                "java.util.AbstractList", // Its supertype, a Java class that no source mentions.
                "java.util.AbstractList.Itr", // Nested in a class that was read.
            ),
            // The facades are in packages with classes that were read, but no top-level callable is used.
            unrelated = listOf(
                "kotlin.text.Regex",
                "kotlin.collections.ArrayDeque",
                "kotlin.collections.TypeAliasesKt",
                "kotlin.TypeAliasesKt",
                "p1.Unrelated"
            ),
        ) { resolver ->
            val a = resolver.getAllFiles().single { it.fileName == "A.kt" }.declarations.filterIsInstance<KSClassDeclaration>().single()
            assertTrue(a.getAllFunctions().any { it.simpleName.asString() == "add" })
        }
        val lookupGraph = File(File(caches, "logs"), "kspLookupGraph.log")
        assertTrue(lookupGraph.isFile, "expected $lookupGraph to be written")
        val lines = lookupGraph.readLines()
        assertTrue(lines.isNotEmpty(), "expected lookup graph entries in $lookupGraph")
        assertTrue(
            lines.none { it.substringBefore(" -> ").endsWith(".class") },
            "compiled library files must not be recorded: $lines",
        )
    }

    @Test
    fun `a class is read even if its name looks like the facade of a package part`() {
        val index = object : JvmDependenciesIndex by JvmDependenciesDynamicCompoundIndex(true) {
            override fun findClassVirtualFiles(classId: ClassId, acceptedExtensions: JavaFileExtensions) =
                listOf(LightVirtualFile("Foo.class"))
        }
        val reads = ClasspathReads(File(tmp, "reads"))
        reads.recordPackageParts(listOf("p2/Foo__BarKt")) // From Foo__Bar.kt, not a part of a multifile facade.
        ReadTrackingJvmDependenciesIndex(index, reads, ignorePackageParts = true).run {
            listOf("Foo", "Foo__BarKt").forEach {
                findClassVirtualFiles(ClassId.topLevel(FqName("p2.$it")), JavaFileExtensions(JavaFileExtension.CLASS))
            }
        }
        reads.store()
        assertTrue(reads.areStoredReadsAffectedBy(listOf("p2.Foo")))
        assertFalse(reads.areStoredReadsAffectedBy(listOf("p2.Foo__BarKt")))
    }

    @Test
    fun `aggregating outputs depend on library classes used by Java sources`() {
        src("p1/J.java").writeText(
            "package p1; import kotlin.text.*; import java.util.*;" +
                " class J { Regex star; kotlin.ranges.IntRange qualified; NewClass missing; Map.Entry<J, J> nested; }"
        )
        assertAggregatingReads(
            affecting = listOf(
                "kotlin.text.Regex", "kotlin.ranges.IntRange", "java.util.Map.Entry",
                "kotlin.text.package-info", "java.util.package-info",
                "p1.NewClass", "kotlin.text.NewClass", "java.util.NewClass",
            ),
            unrelated = listOf("kotlin.time.Duration", "kotlin.time.package-info", "kotlin.text.OtherNewClass"),
        ) { resolver ->
            val j = resolver.getAllFiles().single { it.fileName == "J.java" }
            val types = j.declarations.filterIsInstance<KSClassDeclaration>().single().getDeclaredProperties()
                .associate { it.simpleName.asString() to it.type.resolve().isError }
            assertEquals(mapOf("star" to false, "qualified" to false, "missing" to true, "nested" to false), types)
        }
    }

    @Test
    fun `aggregating outputs depend on library type aliases and top-level functions used by sources`() {
        a.writeText("package p1\nval x: kotlin.text.Appendable? = null\nval y = lazy { 1 }\n")
        assertAggregatingReads(
            affecting = listOf("kotlin.text.StringsKt", "java.lang.Appendable", "kotlin.LazyKt"),
            unrelated = listOf("kotlin.collections.TypeAliasesKt", "kotlin.io.ConstantsKt"),
        ) { resolver ->
            val types = resolver.getAllFiles().single().declarations.filterIsInstance<KSPropertyDeclaration>()
                .map { it.type.resolve().declaration.qualifiedName!!.asString() }
            assertEquals(listOf("kotlin.text.Appendable", "kotlin.Lazy"), types.toList())
        }
    }

    @Test
    fun `aggregating outputs depend on missing fully-qualified library classes in Kotlin sources`() {
        a.writeText(
            "package p1\nclass Fq { val x: kotlin.text.NewClass? = null; val y: List<kotlin.text.NewArg>? = null }\n"
        )
        assertAggregatingReads(
            affecting = listOf("kotlin.text.NewClass", "kotlin.text.NewArg"),
            unrelated = listOf("kotlin.text.OtherNewClass"),
        ) { resolver ->
            val props = resolver.getAllFiles().single().declarations.filterIsInstance<KSClassDeclaration>().single()
                .getDeclaredProperties().associateBy { it.simpleName.asString() }
            assertTrue(props.getValue("x").type.resolve().isError)
            assertFalse(props.getValue("y").type.resolve().isError)
        }
    }

    @Test
    fun `aggregating outputs depend on library type aliases without touching declaration and on alias annotations`() {
        a.writeText("package p1\nval x: List<kotlin.text.Appendable>? = null\n")
        assertAggregatingReads(
            affecting = listOf("kotlin.text.StringsKt"),
            unrelated = listOf("kotlin.collections.TypeAliasesKt", "kotlin.io.ConstantsKt"),
        ) { resolver ->
            val prop = resolver.getAllFiles().single().declarations.filterIsInstance<KSPropertyDeclaration>().single()
            assertFalse(prop.type.resolve().isError)
        }

        caches.deleteRecursively()
        out.deleteRecursively()
        a.writeText("package p1\n@kotlin.Throws(Exception::class)\nfun f() {}\n")
        assertAggregatingReads(
            affecting = listOf("kotlin.TypeAliasesKt"),
            unrelated = listOf("java.util.concurrent.Executors", "p2.Unrelated"),
        ) { resolver ->
            assertTrue(resolver.getSymbolsWithAnnotation("kotlin.jvm.Throws").any())
        }
    }

    @Test
    fun `classpathReads omits entries subsumed by stored classes or packages`() {
        val file = File(tmp, "subsumedReads")
        ClasspathReads(file).apply {
            recordPackage("p")
            recordClass("p.Foo")
            recordClass("p.Foo.Bar")
            recordClass("p2.Used")
            recordMissingClass("p")
            recordMissingClass("p.Foo")
            recordMissingClass("p.Baz")
            recordMissingClass("p2.Used")
            recordMissingClass("p2.Missing")
            recordMissingClass("p2")
            store()
        }
        val body = file.readLines().filterNot { it.startsWith("#") }.toSet()
        assertEquals(setOf("+p", "+p2.Used", "-p2.Missing", "-p2"), body)
        val loaded = ClasspathReads(file)
        assertTrue(loaded.areStoredReadsAffectedBy(listOf("p.Foo")))
        assertTrue(loaded.areStoredReadsAffectedBy(listOf("p.Baz")))
        assertTrue(loaded.areStoredReadsAffectedBy(listOf("p2.Used")))
        assertTrue(loaded.areStoredReadsAffectedBy(listOf("p2.Missing")))
        assertTrue(loaded.areStoredReadsAffectedBy(listOf("p2")))
        assertFalse(loaded.areStoredReadsAffectedBy(listOf("p2.Other")))
        assertFalse(loaded.areStoredReadsAffectedBy(listOf("p3.Foo")))

        val rootFile = File(tmp, "subsumedRootReads")
        ClasspathReads(rootFile).apply {
            recordPackage("")
            recordClass("p.Foo")
            recordMissingClass("p.Missing")
            store()
        }
        assertEquals(setOf("+"), rootFile.readLines().filterNot { it.startsWith("#") }.toSet())
    }

    @Test
    fun `aggregating outputs depend on classes asked for by name, even if they are missing`() =
        assertAggregatingReads(
            affecting = listOf("kotlin.text.Regex", "kotlin.text.NewClass", "lib.Outer", "lib.Outer.Missing"),
            unrelated = listOf("kotlin.text.StringBuilder", "lib.Other"),
        ) { resolver ->
            fun find(name: String) = resolver.getClassDeclarationByName(KSNameImpl.getCached(name))
            assertNotNull(find("kotlin.text.Regex"))
            assertNull(find("kotlin.text.NewClass"))
            assertNull(find("lib.Outer.Missing"))
        }

    @OptIn(KspExperimental::class)
    @Test
    fun `aggregating outputs depend on packages listed by processors, even if they are empty`() =
        assertAggregatingReads(
            affecting = listOf("kotlin.time.NewClass", "hint.NewKt"),
            unrelated = listOf("kotlin.text.NewClass", "hint2.NewKt"),
        ) { resolver ->
            assertTrue(resolver.getDeclarationsFromPackage("kotlin.time").iterator().hasNext())
            assertFalse(resolver.getDeclarationsFromPackage("hint").iterator().hasNext())
        }

    @Test
    fun `aggregating outputs depend on top-level library callables asked for by name`() =
        assertAggregatingReads(
            affecting = listOf("kotlin.io.ConstantsKt", "kotlin.collections.CollectionsKt", "hint.NewKt"),
            unrelated = listOf("kotlin.text.Regex"),
        ) { resolver ->
            fun name(name: String) = KSNameImpl.getCached(name)
            assertNotNull(resolver.getPropertyDeclarationByName(name("kotlin.io.DEFAULT_BUFFER_SIZE"), true))
            assertTrue(resolver.getFunctionDeclarationsByName(name("kotlin.collections.listOf"), true).any())
            assertFalse(resolver.getFunctionDeclarationsByName(name("hint.missing"), true).any())
        }

    @Test
    fun `aggregating outputs record only the resolved alias package in getSymbolsWithAnnotation`() {
        assertAggregatingReads(
            affecting = listOf("kotlin.text.TypeAliasesKt", "kotlin.text.NewKt"),
            unrelated = listOf("kotlin.time.NewKt"),
        ) { resolver ->
            assertFalse(resolver.getSymbolsWithAnnotation("kotlin/text/Appendable").any())
        }
        // Dotted names are not resolved as packaged ClassIds by ClassId.fromString (pre-existing);
        // verify they do not spuriously record the root package.
        caches.deleteRecursively()
        out.deleteRecursively()
        assertAggregatingReads(
            affecting = emptyList(),
            unrelated = listOf("kotlin.time.NewKt"),
        ) { resolver ->
            assertFalse(resolver.getSymbolsWithAnnotation("kotlin.text.Appendable").any())
        }
    }

    private fun src(path: String) = File(base, "src/main/kotlin/$path").apply {
        parentFile.mkdirs()
        writeText(if (extension == "java") "package p1; class $nameWithoutExtension {}" else "package p1")
    }

    private fun gen(path: String) = File(out, "kotlin/$path").apply {
        parentFile.mkdirs()
        writeText("gen $path")
    }

    private fun context(
        modified: List<File> = emptyList(),
        removed: List<File> = emptyList(),
        changed: List<String> = emptyList(),
        incremental: Boolean = true,
        trackClasspathReads: Boolean = incremental,
        tracker: DualLookupTracker = DualLookupTracker(),
    ) = IncrementalContextAA(
        isIncremental = incremental,
        lookupTracker = tracker,
        anyChangesWildcard = File(ANY_CHANGES),
        loggingOptions = IncrementalContextLoggingOptions(false, null),
        baseDir = base,
        cachesDir = caches,
        kspOutputDir = out,
        knownModified = modified,
        knownRemoved = removed,
        changedClasses = changed,
        trackClasspathReads = trackClasspathReads,
    )

    /** Runs a full incremental build in which [outputs] were generated from the sources in [sourceToOutputs]. */
    private fun build(
        sourceToOutputs: Map<File, Set<File>>,
        outputs: Set<File> = sourceToOutputs.values.flatten().toSet(),
        modified: List<File> = emptyList(),
        removed: List<File> = emptyList(),
        changed: List<String> = emptyList(),
        sources: List<File> = listOf(a),
        trackClasspathReads: Boolean = true,
        recordLookups: (DualLookupTracker) -> Unit = {},
        recordReads: (ClasspathReads) -> Unit = {},
    ) {
        val tracker = DualLookupTracker()
        context(
            modified = modified,
            removed = removed,
            changed = changed,
            trackClasspathReads = trackClasspathReads,
            tracker = tracker,
        ).run {
            val dirty = calcDirtyFiles(sources.map(::FakeKSFile))
            recordLookups(tracker)
            classpathReads?.let(recordReads)
            val relative = sourceToOutputs.entries.associate { (src, outs) ->
                src.relativeTo(base) to outs.map { it.relativeTo(base) }.toSet()
            }
            updateCachesAndOutputs(dirty, outputs, relative)
            closeFiles()
        }
    }

    private fun canExitEarly(
        modified: List<File> = emptyList(),
        removed: List<File> = emptyList(),
        changed: List<String> = emptyList(),
        incremental: Boolean = true,
        trackClasspathReads: Boolean = incremental,
    ): Boolean {
        val context = context(modified, removed, changed, incremental, trackClasspathReads)
        return context.tryEarlyExitIfClean { emptyList() }.also { exited ->
            if (!exited) context.closeFiles()
        }
    }

    private fun processor(generate: (Resolver, CodeGenerator) -> Unit) =
        SymbolProcessorProvider { env ->
            object : SymbolProcessor {
                var done = false
                override fun process(resolver: Resolver): List<KSAnnotated> {
                    if (!done) generate(resolver, env.codeGenerator)
                    done = true
                    return emptyList()
                }
            }
        }

    /** Generates AGen.kt from all files. */
    private val generatesAGen = processor { resolver, codeGenerator ->
        val files = resolver.getAllFiles().toList().toTypedArray()
        codeGenerator.createNewFile(Dependencies(false, *files), "p1", "AGen").use { it.write("gen".toByteArray()) }
    }

    /** Runs KSP with [provider] and returns whether it processed, i.e. created the processors. */
    private fun processes(
        provider: SymbolProcessorProvider,
        changed: List<String>,
        libraries: List<File> = emptyList(),
    ): Boolean {
        var created = false
        runKsp(SymbolProcessorProvider { created = true; provider.create(it) }, changed, libraries = libraries)
        return created
    }

    private fun runKsp(
        provider: SymbolProcessorProvider,
        changed: List<String> = emptyList(),
        log: Boolean = false,
        libraries: List<File> = emptyList(),
    ) = runKsp(Supplier { listOf(provider) }, changed, log, libraries)

    private fun runKsp(
        providers: Supplier<List<SymbolProcessorProvider>>,
        changed: List<String> = emptyList(),
        log: Boolean = false,
        libraries: List<File> = emptyList(),
    ) {
        val exitCode = KotlinSymbolProcessing(config(changed, log, libraries), providers, CommandLineKSPLogger()).execute()
        assertEquals(KotlinSymbolProcessing.ExitCode.OK, exitCode)
    }

    private fun config(
        changed: List<String> = emptyList(),
        log: Boolean = false,
        libraries: List<File> = emptyList(),
        incremental: Boolean = true,
    ): KSPJvmConfig {
        val srcRoot = a.parentFile.parentFile
        return KSPJvmConfig.Builder().apply {
            moduleName = "test"
            sourceRoots = listOf(srcRoot)
            javaSourceRoots = listOf(srcRoot) // Overlaps with sourceRoots, as in a typical Gradle setup.
            commonSourceRoots = emptyList()
            this.libraries = libraries
            friends = emptyList()
            jdkHome = JDK_HOME
            jvmTarget = "17"
            languageVersion = "2.0"
            apiVersion = "2.0"
            projectBaseDir = base
            outputBaseDir = out
            classOutputDir = File(out, "classes")
            javaOutputDir = File(out, "java")
            kotlinOutputDir = File(out, "kotlin")
            resourceOutputDir = File(out, "resources")
            cachesDir = caches
            this.incremental = incremental
            incrementalLog = log
            modifiedSources = emptyList()
            removedSources = emptyList()
            changedClasses = changed
        }.build()
    }

    /** Serializes [config] like the Gradle plugin does for [KSPLoader]. */
    private fun serialized(config: KSPJvmConfig): ByteArray =
        ByteArrayOutputStream().also { bytes -> ObjectOutputStream(bytes).use { it.writeObject(config) } }.toByteArray()

    /** Files in [dir] that this process has open. Skips the test where the OS doesn't tell (it needs /proc). */
    private fun openFilesIn(dir: File): List<String> {
        val fileDescriptors = File("/proc/self/fd")
        assumeTrue(fileDescriptors.isDirectory, "needs /proc/self/fd to list open files")
        val dirPath = dir.canonicalPath + File.separator
        return fileDescriptors.listFiles().orEmpty()
            .mapNotNull { runCatching { it.canonicalPath }.getOrNull() }
            .filter { it.startsWith(dirPath) }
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
        @JvmStatic
        val JDK_HOME = File(System.getProperty("java.home"))
        @JvmStatic
        val STDLIB_JAR = File(Unit::class.java.protectionDomain.codeSource.location.toURI())
    }
}
