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
import com.google.devtools.ksp.common.FileToFilesMap
import com.google.devtools.ksp.common.FileToSymbolsMap
import com.google.devtools.ksp.common.LookupSymbolWrapper
import com.google.devtools.ksp.common.NoSourceFile
import com.google.devtools.ksp.common.impl.KSNameImpl
import com.google.devtools.ksp.getClassDeclarationByName
import com.google.devtools.ksp.getDeclaredFunctions
import com.google.devtools.ksp.getDeclaredProperties
import com.google.devtools.ksp.getFunctionDeclarationsByName
import com.google.devtools.ksp.getPropertyDeclarationByName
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
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.incremental.components.Position
import org.jetbrains.kotlin.incremental.components.ScopeKind
import org.jetbrains.org.objectweb.asm.ClassWriter
import org.jetbrains.org.objectweb.asm.Opcodes
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.ObjectOutputStream
import java.io.PrintStream
import java.nio.file.FileSystemException
import java.util.function.Supplier
import javax.tools.ToolProvider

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
        build(mapOf(a to setOf(aGen)), sources = listOf(a, j)) { tracker ->
            tracker.classTracker.record(a.path, Position.NO_POSITION, "p1", ScopeKind.PACKAGE, "UsedClass")
            tracker.symbolTracker.record(j.path, Position.NO_POSITION, "p1", ScopeKind.PACKAGE, "UsedSymbol")
        }

        assertFalse(canExitEarly(changed = listOf("p1.UsedClass")), "class lookup from a Kotlin file")
        assertFalse(canExitEarly(changed = listOf("p1.UsedSymbol")), "symbol lookup, as recorded for Java files")
        assertTrue(canExitEarly(changed = listOf("p1.Unrelated")))
    }

    @Test
    fun `no early exit when a changed class has a NoSourceFile output`() {
        build(mapOf(File(NoSourceFile(base, "p1.L4").filePath) to setOf(aGen)))

        assertFalse(canExitEarly(changed = listOf("p1.L4")))
        assertTrue(canExitEarly(changed = listOf("p1.Unrelated")))
    }

    @Test
    fun `aggregating outputs don't prevent the early exit by themselves`() {
        build(mapOf(File(base, ANY_CHANGES) to setOf(aGen)))
        assertTrue(canExitEarly())
    }

    @Test
    fun `no early exit when the caches predate classpath lookups`() {
        build(mapOf(a to setOf(aGen)))
        FileToFilesMap(File(caches, "sourceToOutputs")).apply {
            remove(keys.single { it.path.startsWith("<This is a virtual key for classpath lookups") })
            flush()
        }

        assertFalse(canExitEarly())
    }

    @Test
    fun `no early exit when a processor asked for a changed class, even without outputs`() {
        build(sourceToOutputs = emptyMap()) {
            recordClasspathQuery("p1.Asked")
            recordPackageQuery("p2")
        }

        assertFalse(canExitEarly(changed = listOf("p1.Asked")))
        assertFalse(canExitEarly(changed = listOf("p2.Added")), "a class added to or removed from a scanned package")
        assertFalse(canExitEarly(changed = listOf("p2.Outer.Nested")), "a nested class in a scanned package")
        assertTrue(canExitEarly(changed = listOf("p1.Other", "p3.C")))
    }

    @Test
    fun `library classes that processors saw only prevent the early exit of aggregating outputs`() {
        build(mapOf(a to setOf(aGen))) { recordLibraryClass("p1.Seen") }
        assertTrue(canExitEarly(changed = listOf("p1.Seen")), "isolating outputs depend on their sources' lookups")

        build(mapOf(File(base, ANY_CHANGES) to setOf(aGen)), modified = listOf(a)) { recordLibraryClass("p1.Seen") }
        assertFalse(canExitEarly(changed = listOf("p1.Seen")))
        assertTrue(canExitEarly(changed = listOf("p1.Unrelated")))
    }

    @Test
    fun `classpath lookups are replaced by those of the next run`() {
        build(sourceToOutputs = emptyMap()) { recordClasspathQuery("p1.Old") }
        build(sourceToOutputs = emptyMap(), modified = listOf(a)) { recordClasspathQuery("p1.New") }

        assertTrue(canExitEarly(changed = listOf("p1.Old")))
        assertFalse(canExitEarly(changed = listOf("p1.New")))
    }

    @Test
    fun `no early exit when the module has an output without sources`() {
        build(sourceToOutputs = emptyMap(), outputs = setOf(aGen)) // Dependencies(false)
        assertFalse(canExitEarly())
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
    fun `no early exit when a source asked for sealed subclasses`() {
        build(mapOf(a to setOf(aGen)))
        FileToSymbolsMap(File(caches, "sealed")).apply {
            put(a.relativeTo(base), listOf(LookupSymbolWrapper("A", "p1")))
            flush()
        }

        assertFalse(canExitEarly())
    }

    @Test
    fun `no early exit when an output disappeared in the last run`() {
        build(mapOf(a to setOf(aGen)))
        build(sourceToOutputs = emptyMap(), modified = listOf(a)) // A.kt no longer generates AGen.kt.

        assertFalse(canExitEarly())
    }

    @Test
    fun `dropped aggregating output and its round-2 outputs are not resurrected on early exit`() {
        val aGen2 = gen("p1/AGen2.kt")
        val aGen2Backup = File(caches, "backups/kotlin/p1/AGen2.kt")
        build(mapOf(File(base, ANY_CHANGES) to setOf(aGen), aGen to setOf(aGen2)))
        assertTrue(aGenBackup.exists())
        assertTrue(aGen2Backup.exists())

        // Run 2: processor drops the aggregating output.
        build(sourceToOutputs = emptyMap(), modified = listOf(a))
        assertFalse(aGenBackup.exists(), "backup of dropped aggregating output should be deleted")
        assertFalse(aGen2Backup.exists(), "backup of round-2 child of dropped aggregating output should be deleted")
        assertFalse(canExitEarly(), "next run must process once to purge removedOutputsKey")

        // Run 3: processes cleanly and flushes removedOutputsKey.
        build(sourceToOutputs = emptyMap())
        out.deleteRecursively()

        // Run 4: exits early without resurrecting either dropped output.
        assertTrue(canExitEarly(changed = listOf("p1.Unrelated")))
        assertFalse(aGen.exists())
        assertFalse(aGen2.exists())
    }

    @Test
    fun `dropped aggregating output is not resurrected end-to-end when outputs are cleaned before processing`() {
        var generate = true
        val genFile = File(out, "kotlin/p1/Gen.kt")
        val provider = processor { _, codeGenerator ->
            if (generate) {
                codeGenerator.createNewFile(Dependencies(true), "p1", "Gen").use { it.write("gen".toByteArray()) }
            }
        }
        val runs = mutableListOf<Int>()
        var runNumber = 0
        fun execute(modified: List<File> = emptyList(), changed: List<String> = emptyList()) {
            runNumber++
            val current = runNumber
            runKsp(
                Supplier {
                    runs.add(current)
                    out.deleteRecursively() // Mirrors KspAATask.prepareProcessing.
                    listOf(provider)
                },
                changed = changed,
                modified = modified,
            )
        }

        execute()
        assertTrue(genFile.exists())

        generate = false
        execute(modified = listOf(a))
        assertFalse(genFile.exists())

        execute(changed = listOf("p5.Unrelated1")) // Processes once to purge removedOutputsKey.
        assertFalse(genFile.exists())

        execute(changed = listOf("p5.Unrelated2")) // Exits early cleanly.
        assertEquals(listOf(1, 2, 3), runs)
        assertFalse(genFile.exists())
    }

    @Test
    fun `AutoService pattern deleting last annotated source does not resurrect aggregating output`() {
        a.writeText("package p1\nannotation class MyService\n@MyService class Impl\n")
        val serviceFile = File(out, "resources/META-INF/services/MyService")
        val provider = processor { resolver, codeGenerator ->
            val annotated = resolver.getSymbolsWithAnnotation("p1.MyService")
                .filterIsInstance<KSClassDeclaration>()
                .toList()
            if (annotated.isNotEmpty()) {
                val sources = annotated.mapNotNull { it.containingFile }.toTypedArray()
                codeGenerator.createNewFileByPath(Dependencies(true, *sources), "META-INF/services/MyService", "")
                    .writer().use { w -> annotated.forEach { w.write("${it.qualifiedName!!.asString()}\n") } }
            }
        }
        fun runWithClean(removed: List<File> = emptyList(), changed: List<String> = emptyList()): Boolean {
            var ran = false
            runKsp(
                Supplier {
                    ran = true
                    out.deleteRecursively()
                    listOf(provider)
                },
                changed = changed,
                removed = removed,
            )
            return ran
        }

        assertTrue(runWithClean())
        assertEquals("p1.Impl\n", serviceFile.readText())

        // Keep another source file so sourceRoot stays non-empty while deleting the last annotated source.
        val other = src("p1/Other.kt")
        assertTrue(a.delete())
        assertTrue(runWithClean(removed = listOf(a), changed = emptyList()))
        assertFalse(serviceFile.exists())

        assertTrue(runWithClean(changed = listOf("p5.Unrelated1")))
        assertFalse(serviceFile.exists())

        assertFalse(runWithClean(changed = listOf("p5.Unrelated2")))
        assertFalse(serviceFile.exists())
        assertTrue(other.exists())
    }

    @Test
    fun `dropping an output also associated with a clean NoSourceFile prunes it cleanly`() {
        val noSource = File(NoSourceFile(base, "p1.L4").filePath)
        build(mapOf(a to setOf(aGen), noSource to setOf(aGen)))
        assertTrue(aGenBackup.exists())

        // Neither a nor noSource associates aGen anymore; must not throw NoSuchFileException or restore aGen.
        build(sourceToOutputs = emptyMap(), modified = listOf(a))
        assertFalse(aGenBackup.exists())

        build(sourceToOutputs = emptyMap())
        out.deleteRecursively()
        assertTrue(canExitEarly(changed = listOf("p1.Unrelated")))
        assertFalse(aGen.exists())
    }

    @Test
    fun `dropping an output associated with a changed NoSourceFile does not restore it`() {
        val noSource = File(NoSourceFile(base, "p1.L4").filePath)
        build(mapOf(noSource to setOf(aGen)))
        assertTrue(aGenBackup.exists())

        // p1.L4 changed and the processor no longer generates aGen.
        out.deleteRecursively()
        build(sourceToOutputs = emptyMap(), changed = listOf("p1.L4"))
        assertFalse(aGen.exists(), "dropped NoSourceFile output must not be restored in updateOutputs")
        assertFalse(aGenBackup.exists(), "backup of dropped NoSourceFile output should be deleted")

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
    fun `KSP runs the processors again when there are outputs without sources`() {
        var created = 0
        val processor = processor { _, codeGenerator ->
            codeGenerator.createNewFile(Dependencies(false), "p1", "Gen").use { it.write("gen".toByteArray()) }
        }
        val counting = SymbolProcessorProvider { created++; processor.create(it) }
        runKsp(counting)
        out.deleteRecursively()

        runKsp(counting, changed = listOf("other.Unrelated"))

        assertEquals(2, created)
        assertEquals("gen", File(out, "kotlin/p1/Gen.kt").readText())
    }

    @OptIn(KspExperimental::class)
    @Test
    fun `KSP records the classes and packages that processors ask the Resolver for`() {
        val asks = processor { resolver, _ ->
            resolver.getClassDeclarationByName("java.util.concurrent.Callable")
            resolver.getClassDeclarationByName("java.util.concurrent.TimeUnit.SECONDS")
            resolver.getDeclarationsFromPackage("java.util.function")
            resolver.getFunctionDeclarationsByName("java.util.zip.topLevelFunction", includeTopLevel = true)
            resolver.getPropertyDeclarationByName("java.time.topLevelProperty", includeTopLevel = true)
        }
        runKsp(asks)

        assertTrue(processes(asks, changed = listOf("java.util.concurrent.Callable")))
        assertTrue(processes(asks, changed = listOf("java.util.concurrent.TimeUnit")), "an enum entry is in its class")
        assertTrue(processes(asks, changed = listOf("java.util.function.Added")))
        assertTrue(processes(asks, changed = listOf("java.util.zip.FileKt")), "top-level functions are in facades")
        assertTrue(processes(asks, changed = listOf("java.time.FileKt")), "top-level properties are in facades")
        assertFalse(processes(asks, changed = listOf("java.util.concurrent.Executors")))
    }

    @Test
    fun `KSP records the library classes that processors see for aggregating outputs`() {
        val aggregates = processor { resolver, codeGenerator ->
            resolver.getClassDeclarationByName("java.util.Map")!!.declarations.toList() // Creates Map.Entry.
            resolveFutureInJavaLibrary(resolver)
            val kotlinMap = resolver.getClassDeclarationByName("kotlin.collections.Map")!!
            val entries = kotlinMap.getDeclaredProperties().single { it.simpleName.asString() == "entries" }
            entries.type.resolve() // Set<Map.Entry<K, V>>, without creating the declaration of Set.
            resolver.getClassDeclarationByName("java.lang.constant.ConstantDesc")!!.getSealedSubclasses().toList()
            codeGenerator.createNewFile(Dependencies(true), "p1", "Gen").use { it.write("gen".toByteArray()) }
        }
        runKsp(aggregates)

        assertTrue(processes(aggregates, changed = listOf("java.util.Map.Entry")), "a library class")
        assertTrue(processes(aggregates, changed = listOf("kotlin.collections.Set")), "a type resolved in a library")
        assertTrue(processes(aggregates, changed = listOf("java.util.concurrent.Future")), "and in a Java library")
        assertTrue(processes(aggregates, changed = listOf("java.lang.constant.NewDesc")), "a new sealed subclass")
        assertFalse(processes(aggregates, changed = listOf("java.util.concurrent.Executors")))
    }

    @Test
    fun `types resolved in Java libraries don't prevent the early exit of isolating outputs`() {
        val resolves = processor { resolver, _ -> resolveFutureInJavaLibrary(resolver) }
        runKsp(resolves)

        assertFalse(processes(resolves, changed = listOf("java.util.concurrent.Future")))
    }

    // Resolves List<Future<T>> in the Java library class ExecutorService, without creating the declaration of Future.
    private fun resolveFutureInJavaLibrary(resolver: Resolver) {
        val executorService = resolver.getClassDeclarationByName("java.util.concurrent.ExecutorService")!!
        executorService.getDeclaredFunctions().first { it.simpleName.asString() == "invokeAll" }.returnType!!.resolve()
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
    fun `aggregating outputs are invalidated when a Kotlin library top-level function changes`() {
        for (psiResolution in listOf(false, true)) {
            resetWorkspace()
            a.apply { parentFile.mkdirs() }.writeText("package p1\nval v = listOf(1)\n")
            val aggregates = processor { resolver, codeGenerator ->
                val prop = resolver.getAllFiles().flatMap { it.declarations }
                    .filterIsInstance<KSPropertyDeclaration>()
                    .single { it.simpleName.asString() == "v" }
                val resolved = prop.type.resolve().declaration.qualifiedName?.asString()
                codeGenerator.createNewFile(Dependencies(true), "p1", "Gen")
                    .use { it.write("v: $resolved".toByteArray()) }
            }
            val libs = listOf(STDLIB_JAR)
            runKsp(aggregates, libraries = libs, experimentalPsiResolution = psiResolution)

            assertTrue(
                processes(
                    aggregates,
                    changed = listOf("kotlin.collections.CollectionsKt"),
                    libraries = libs,
                    experimentalPsiResolution = psiResolution,
                ),
                "facade change must invalidate (psi=$psiResolution)",
            )
            assertTrue(
                processes(
                    aggregates,
                    changed = listOf("kotlin.collections.CollectionsKt__CollectionsKt"),
                    libraries = libs,
                    experimentalPsiResolution = psiResolution,
                ),
                "multifile part change must invalidate (psi=$psiResolution)",
            )
            assertFalse(
                processes(
                    aggregates,
                    changed = listOf("java.util.concurrent.Executors"),
                    libraries = libs,
                    experimentalPsiResolution = psiResolution,
                ),
                "unrelated class change should exit early (psi=$psiResolution)",
            )
        }
    }

    @Test
    fun `aggregating outputs are invalidated when a Kotlin library top-level const in an annotation changes`() {
        for (psiResolution in listOf(false, true)) {
            resetWorkspace()
            a.apply { parentFile.mkdirs() }.writeText(
                """
                package p1
                annotation class Anno(val n: Int)
                @Anno(kotlin.io.DEFAULT_BUFFER_SIZE)
                class A
                """.trimIndent()
            )
            val aggregates = processor { resolver, codeGenerator ->
                val cls = resolver.getSymbolsWithAnnotation("p1.Anno")
                    .filterIsInstance<KSClassDeclaration>()
                    .single()
                val arg = cls.annotations.single().arguments.single().value
                codeGenerator.createNewFile(Dependencies(true), "p1", "Gen")
                    .use { it.write("arg: $arg".toByteArray()) }
            }
            val libs = listOf(STDLIB_JAR)
            runKsp(aggregates, libraries = libs, experimentalPsiResolution = psiResolution)

            assertTrue(
                processes(
                    aggregates,
                    changed = listOf("kotlin.io.ConstantsKt"),
                    libraries = libs,
                    experimentalPsiResolution = psiResolution,
                ),
                "const val facade change must invalidate (psi=$psiResolution)",
            )
            assertFalse(
                processes(
                    aggregates,
                    changed = listOf("java.util.concurrent.Executors"),
                    libraries = libs,
                    experimentalPsiResolution = psiResolution,
                ),
                "unrelated class change should exit early (psi=$psiResolution)",
            )
        }
    }

    @Test
    fun `adding a new top-level overload in a new library facade invalidates the caller`() {
        val libV1 = compileKotlinLibrary(
            "libV1.jar",
            mapOf("p2/A.kt" to "package p2\nfun foo(x: Any): Int = 1\n"),
        )
        a.writeText("package p1\nimport p2.*\nval v = foo(1)\n")
        val aggregates = processor { resolver, codeGenerator ->
            val prop = resolver.getAllFiles().flatMap { it.declarations }
                .filterIsInstance<KSPropertyDeclaration>()
                .single { it.simpleName.asString() == "v" }
            val resolved = prop.type.resolve().declaration.qualifiedName!!.asString()
            codeGenerator.createNewFile(Dependencies(true), "p1", "Gen")
                .use { it.write(resolved.toByteArray()) }
        }
        runKsp(aggregates, libraries = listOf(libV1, STDLIB_JAR))
        assertEquals("kotlin.Int", File(out, "kotlin/p1/Gen.kt").readText())

        // Add a more-specific overload in a brand new facade BKt and an unrelated facade CKt.
        val libV2 = compileKotlinLibrary(
            "libV2.jar",
            mapOf(
                "p2/A.kt" to "package p2\nfun foo(x: Any): Int = 1\n",
                "p2/B.kt" to "package p2\nfun foo(x: Int): String = \"\"\n",
                "p2/C.kt" to "package p2\nfun unrelated(): Double = 0.0\n",
            ),
        )
        assertFalse(
            processes(aggregates, changed = listOf("p2.CKt"), libraries = listOf(libV2, STDLIB_JAR)),
            "unrelated facade in the same package must still exit early",
        )
        assertEquals(emptyList<String>(), openFilesIn(libV2.parentFile), "JAR handles must be closed on early exit")

        out.deleteRecursively()
        assertTrue(
            processes(aggregates, changed = listOf("p2.BKt"), libraries = listOf(libV2, STDLIB_JAR)),
            "new facade declaring matching overload must invalidate",
        )
        assertEquals("kotlin.String", File(out, "kotlin/p1/Gen.kt").readText())
    }

    @Test
    fun `deleting or moving a top-level member between facades invalidates the caller`() {
        val libV1 = compileKotlinLibrary(
            "moveV1.jar",
            mapOf("p2/A.kt" to "package p2\nfun foo(): Int = 1\nfun bar(): Int = 2\n"),
        )
        a.writeText("package p1\nval v = p2.foo()\n")
        val aggregates = processor { resolver, codeGenerator ->
            val prop = resolver.getAllFiles().flatMap { it.declarations }
                .filterIsInstance<KSPropertyDeclaration>()
                .single { it.simpleName.asString() == "v" }
            val resolved = prop.type.resolve().declaration.qualifiedName?.asString() ?: "<error>"
            codeGenerator.createNewFile(Dependencies(true), "p1", "Gen")
                .use { it.write(resolved.toByteArray()) }
        }
        runKsp(aggregates, libraries = listOf(libV1, STDLIB_JAR))
        assertEquals("kotlin.Int", File(out, "kotlin/p1/Gen.kt").readText())

        // Case 1: foo() removed from AKt (bar() stays) and moved to BKt; changedClasses only mentions old AKt.
        val libV2 = compileKotlinLibrary(
            "moveV2.jar",
            mapOf(
                "p2/A.kt" to "package p2\nfun bar(): Int = 2\n",
                "p2/B.kt" to "package p2\nfun foo(): String = \"\"\n",
            ),
        )
        out.deleteRecursively()
        assertTrue(
            processes(aggregates, changed = listOf("p2.AKt"), libraries = listOf(libV2, STDLIB_JAR)),
            "removing foo from AKt must invalidate via recorded facade lookup",
        )
        assertEquals("kotlin.String", File(out, "kotlin/p1/Gen.kt").readText())

        // Case 2: entire facade BKt is deleted from the library (no longer present on classpath).
        val libV3 = compileKotlinLibrary(
            "moveV3.jar",
            mapOf("p2/A.kt" to "package p2\nfun bar(): Int = 2\n"),
        )
        assertTrue(
            processes(aggregates, changed = listOf("p2.BKt"), libraries = listOf(libV3, STDLIB_JAR)),
            "deleting entire facade BKt must invalidate via recorded facade lookup",
        )
    }

    @Test
    fun `facade metadata decode failures conservatively decline early exit for gated packages`() {
        val libV1 = compileKotlinLibrary(
            "decodeV1.jar",
            mapOf("p2/SomeClass.kt" to "package p2\nclass SomeClass\n"),
        )
        a.writeText("package p1\nval v: p2.SomeClass? = null\n")
        val resolves = processor { resolver, codeGenerator ->
            resolver.getAllFiles().flatMap { it.declarations }
                .filterIsInstance<KSPropertyDeclaration>()
                .single().type.resolve()
            codeGenerator.createNewFile(Dependencies(true), "p1", "Gen").use { it.write("gen".toByteArray()) }
        }
        runKsp(resolves, libraries = listOf(libV1, STDLIB_JAR))

        val corruptDir = File(tmp, "corruptClasses").apply { mkdirs() }
        // 1. Corrupt bytecode in an unrelated package p9 (gate skips it).
        File(corruptDir, "p9/BrokenKt.class").apply { parentFile.mkdirs() }.writeBytes(byteArrayOf(1, 2, 3, 4))
        assertFalse(
            processes(resolves, changed = listOf("p9.BrokenKt"), libraries = listOf(corruptDir, libV1, STDLIB_JAR)),
            "ungated package should not inspect or fail on corrupt class",
        )

        // 2. Corrupt bytecode in gated package p2 must decline early exit.
        File(corruptDir, "p2/BrokenKt.class").apply { parentFile.mkdirs() }.writeBytes(byteArrayOf(1, 2, 3, 4))
        assertTrue(
            processes(resolves, changed = listOf("p2.BrokenKt"), libraries = listOf(corruptDir, libV1, STDLIB_JAR)),
            "corrupt class in gated package must decline early exit",
        )

        // 3. Incompatible future @kotlin.Metadata version in gated package p2 must decline early exit.
        File(corruptDir, "p2/FutureKt.class").writeBytes(makeFutureMetadataFacade("p2/FutureKt"))
        assertTrue(
            processes(resolves, changed = listOf("p2.FutureKt"), libraries = listOf(corruptDir, libV1, STDLIB_JAR)),
            "incompatible future metadata version in gated package must decline early exit",
        )

        // 4. Corrupt JAR on classpath when gated package p2 changes must decline early exit.
        val corruptJar = File(tmp, "corrupt.jar").apply { writeText("not a zip") }
        assertTrue(
            processes(resolves, changed = listOf("p2.Anything"), libraries = listOf(corruptJar, libV1, STDLIB_JAR)),
            "unreadable jar in classpath order must decline early exit",
        )
    }

    @Test
    fun `Java annotation constant, enum entry, and nested class-literal lookups invalidate on classpath changes`() {
        val javaLib = compileJavaLibrary(
            "javaAnnoLib",
            mapOf(
                "p2/JavaConsts.java" to """
                    package p2;
                    public class JavaConsts {
                        public static final String A = "a";
                        public static final String B = "b";
                    }
                """.trimIndent(),
                "p2/JavaEnum.java" to "package p2; public enum JavaEnum { ONE }",
                "p2/NestedTarget.java" to "package p2; public class NestedTarget {}",
            ),
        )
        val j = src("p1/J.java")
        j.writeText(
            """
            package p1;
            @interface Inner { Class<?> value(); }
            @interface Outer { Inner inner(); String s(); p2.JavaEnum e(); int buf(); }
            @Outer(
                inner = @Inner(p2.NestedTarget.class),
                s = p2.JavaConsts.A + p2.JavaConsts.B,
                e = p2.JavaEnum.ONE,
                buf = kotlin.io.ConstantsKt.DEFAULT_BUFFER_SIZE
            )
            public class J {}
            """.trimIndent()
        )
        val readsJavaAnno = processor { resolver, codeGenerator ->
            val cls = resolver.getAllFiles().flatMap { it.declarations }
                .filterIsInstance<KSClassDeclaration>()
                .single { it.simpleName.asString() == "J" }
            val outer = cls.annotations.single { it.shortName.asString() == "Outer" }
            val args = outer.arguments.associate { it.name!!.asString() to it.value }
            val inner = args["inner"] as com.google.devtools.ksp.symbol.KSAnnotation
            inner.arguments.forEach { it.value }
            codeGenerator.createNewFile(Dependencies(true, cls.containingFile!!), "p1", "Gen")
                .use { it.write("${args["s"]}:${args["e"]}:${args["buf"]}".toByteArray()) }
        }
        val libs = listOf(javaLib, STDLIB_JAR)
        runKsp(readsJavaAnno, libraries = libs)

        assertTrue(processes(readsJavaAnno, changed = listOf("p2.JavaConsts"), libraries = libs))
        assertTrue(processes(readsJavaAnno, changed = listOf("p2.JavaEnum"), libraries = libs))
        assertTrue(processes(readsJavaAnno, changed = listOf("p2.NestedTarget"), libraries = libs))
        assertTrue(processes(readsJavaAnno, changed = listOf("kotlin.io.ConstantsKt"), libraries = libs))
        assertFalse(processes(readsJavaAnno, changed = listOf("java.util.concurrent.Executors"), libraries = libs))
    }

    @Test
    fun `root-package library class matches Kotlin lookups and root-package source propagates to Java files`() {
        // Part A: root-package library class referenced from Kotlin source.
        val rootLib = compileKotlinLibrary(
            "rootLib.jar",
            mapOf("RootLibClass.kt" to "class RootLibClass\n"),
        )
        val rootKt = File(base, "src/main/kotlin/UseRoot.kt").apply {
            parentFile.mkdirs()
            writeText("val x: RootLibClass? = null\n")
        }
        val resolvesRoot = processor { resolver, codeGenerator ->
            resolver.getAllFiles().flatMap { it.declarations }
                .filterIsInstance<KSPropertyDeclaration>()
                .single { it.simpleName.asString() == "x" }
                .type.resolve()
            codeGenerator.createNewFile(Dependencies(false, resolver.getAllFiles().single()), "", "Gen")
                .use { it.write("gen".toByteArray()) }
        }
        val libs = listOf(rootLib, STDLIB_JAR)
        runKsp(resolvesRoot, libraries = libs)

        assertTrue(processes(resolvesRoot, changed = listOf("RootLibClass"), libraries = libs))
        assertFalse(processes(resolvesRoot, changed = listOf("OtherRootClass"), libraries = libs))
        assertTrue(rootKt.exists())

        // Part B: root-package Kotlin source change propagates to root-package Java file that extends it.
        resetWorkspace()
        val bKt = File(base, "src/main/kotlin/B.kt").apply {
            parentFile.mkdirs()
            writeText("open class B\n")
        }
        val aJava = File(base, "src/main/kotlin/A.java").apply {
            writeText("public class A extends B {}\n")
        }
        val seenFiles = mutableListOf<Set<String>>()
        val recordsSuper = processor { resolver, codeGenerator ->
            val files = resolver.getAllFiles().toList()
            seenFiles.add(files.map { it.fileName }.toSet())
            files.flatMap { it.declarations }
                .filterIsInstance<KSClassDeclaration>()
                .filter { it.simpleName.asString() == "A" }
                .forEach { cls ->
                    cls.superTypes.forEach { it.resolve() }
                    codeGenerator.createNewFile(Dependencies(false, cls.containingFile!!), "", "AGen")
                        .use { it.write("gen".toByteArray()) }
                }
        }
        runKsp(recordsSuper, libraries = listOf(STDLIB_JAR))
        assertEquals(setOf("A.java", "B.kt"), seenFiles.last())

        // Modify root-package B.kt -> A.java must be marked dirty too.
        bKt.writeText("open class B { val n = 1 }\n")
        runKsp(recordsSuper, modified = listOf(bKt), libraries = listOf(STDLIB_JAR))
        assertTrue("A.java" in seenFiles.last(), "root-package B.kt change must propagate to A.java (got ${seenFiles.last()})")
        assertTrue(aJava.exists())
    }

    @Test
    fun `unqualified top-level queries do not poison early exit while still tracking root facades`() {
        val rootLibV1 = compileKotlinLibrary(
            "rootTopV1.jar",
            mapOf("RootMembers.kt" to "fun rootFun(): Int = 1\nval rootProp: Int = 2\n"),
        )
        val asks = processor { resolver, _ ->
            resolver.getFunctionDeclarationsByName("rootFun", includeTopLevel = true).toList()
            resolver.getPropertyDeclarationByName("rootProp", includeTopLevel = true)
            resolver.getFunctionDeclarationsByName("addedRootFun", includeTopLevel = true).toList()
        }
        runKsp(asks, libraries = listOf(rootLibV1, STDLIB_JAR))

        assertFalse(
            processes(asks, changed = listOf("com.unrelated.Foo"), libraries = listOf(rootLibV1, STDLIB_JAR)),
            "unqualified top-level query must not record a root wildcard scan",
        )
        assertTrue(
            processes(asks, changed = listOf("RootMembersKt"), libraries = listOf(rootLibV1, STDLIB_JAR)),
            "changing the resolved root facade must process",
        )

        val rootLibV2 = compileKotlinLibrary(
            "rootTopV2.jar",
            mapOf(
                "RootMembers.kt" to "fun rootFun(): Int = 1\nval rootProp: Int = 2\n",
                "AddedRoot.kt" to "fun addedRootFun(): String = \"\"\n",
            ),
        )
        assertTrue(
            processes(asks, changed = listOf("AddedRootKt"), libraries = listOf(rootLibV2, STDLIB_JAR)),
            "adding a root facade with the queried top-level function must process",
        )
    }

    @Test
    fun `classpath queries made in round 2 or finish prevent early exit`() {
        val multiRound = SymbolProcessorProvider { env ->
            object : SymbolProcessor {
                private var round = 0
                private lateinit var lastResolver: Resolver

                override fun process(resolver: Resolver): List<KSAnnotated> {
                    lastResolver = resolver
                    round++
                    if (round == 1) {
                        val files = resolver.getAllFiles().toList().toTypedArray()
                        env.codeGenerator.createNewFile(Dependencies(true, *files), "p1", "Round1")
                            .use { it.write("package p1\nclass Round1\n".toByteArray()) }
                    } else if (round == 2) {
                        resolver.getClassDeclarationByName("java.util.concurrent.Callable")
                    }
                    return emptyList()
                }

                override fun finish() {
                    lastResolver.getClassDeclarationByName("java.util.concurrent.Future")
                }
            }
        }
        runKsp(multiRound)

        assertTrue(processes(multiRound, changed = listOf("java.util.concurrent.Callable")))
        assertTrue(processes(multiRound, changed = listOf("java.util.concurrent.Future")))
        assertFalse(processes(multiRound, changed = listOf("java.util.concurrent.Executors")))
    }

    @Test
    fun `getSymbolsWithAnnotation with a library typealias records its package`() {
        val aliasLib = compileKotlinLibrary(
            "aliasLib.jar",
            mapOf("AliasFile.kt" to "annotation class RealAnno\ntypealias AnnoAlias = RealAnno\n"),
        )
        val queriesAlias = processor { resolver, _ ->
            resolver.getSymbolsWithAnnotation("AnnoAlias").toList()
        }
        val libs = listOf(aliasLib, STDLIB_JAR)
        runKsp(queriesAlias, libraries = libs)

        assertTrue(processes(queriesAlias, changed = listOf("AliasFileKt"), libraries = libs))
    }

    private fun resetWorkspace() {
        base.deleteRecursively()
        caches.deleteRecursively()
        out.deleteRecursively()
    }

    private fun compileKotlinLibrary(jarName: String, files: Map<String, String>): File {
        val workDir = File(tmp, "compile-$jarName-${System.nanoTime()}").apply { mkdirs() }
        val srcDir = File(workDir, "src").apply { mkdirs() }
        files.forEach { (relPath, content) ->
            File(srcDir, relPath).apply { parentFile.mkdirs() }.writeText(content)
        }
        val jarFile = File(workDir, jarName)
        val outStream = ByteArrayOutputStream()
        val exitCode = K2JVMCompiler().exec(
            PrintStream(outStream),
            srcDir.absolutePath,
            "-d", jarFile.absolutePath,
            "-no-stdlib",
            "-classpath", STDLIB_JAR.absolutePath,
        )
        assertEquals(ExitCode.OK, exitCode, "Failed to compile $jarName:\n$outStream")
        return jarFile
    }

    private fun compileJavaLibrary(dirName: String, files: Map<String, String>): File {
        val workDir = File(tmp, "javac-$dirName-${System.nanoTime()}").apply { mkdirs() }
        val srcDir = File(workDir, "src").apply { mkdirs() }
        val classesDir = File(workDir, "classes").apply { mkdirs() }
        val sourceFiles = files.map { (relPath, content) ->
            File(srcDir, relPath).apply { parentFile.mkdirs() }.also { it.writeText(content) }
        }
        val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler()) { "Needs JDK javac" }
        val outStream = ByteArrayOutputStream()
        val args = arrayOf("-d", classesDir.absolutePath) + sourceFiles.map { it.absolutePath }
        val rc = compiler.run(null, outStream, outStream, *args)
        assertEquals(0, rc, "Failed to compile Java library $dirName:\n$outStream")
        return classesDir
    }

    private fun makeFutureMetadataFacade(internalName: String): ByteArray {
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, internalName, null, "java/lang/Object", null)
        cw.visitAnnotation("Lkotlin/Metadata;", true).apply {
            visit("k", 2)
            visit("mv", intArrayOf(99, 0, 0))
            visitArray("d1").apply { visit(null, "invalid"); visitEnd() }
            visitEnd()
        }
        cw.visitEnd()
        return cw.toByteArray()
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
        tracker: DualLookupTracker = DualLookupTracker(),
        classpathRoots: List<File> = emptyList(),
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
        classpathRoots = classpathRoots,
    )

    /**
     * Runs a full incremental build in which [outputs] were generated from the sources in [sourceToOutputs], and
     * processors made the lookups in [recordLookups].
     */
    private fun build(
        sourceToOutputs: Map<File, Set<File>>,
        outputs: Set<File> = sourceToOutputs.values.flatten().toSet(),
        modified: List<File> = emptyList(),
        changed: List<String> = emptyList(),
        sources: List<File> = listOf(a),
        recordLookups: IncrementalContextAA.(DualLookupTracker) -> Unit = {},
    ) {
        val tracker = DualLookupTracker()
        context(modified = modified, changed = changed, tracker = tracker).run {
            val dirty = calcDirtyFiles(sources.map(::FakeKSFile))
            recordLookups(tracker)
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
    ): Boolean {
        val context = context(modified, removed, changed, incremental)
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
        experimentalPsiResolution: Boolean = false,
    ): Boolean {
        var created = false
        runKsp(
            SymbolProcessorProvider { created = true; provider.create(it) },
            changed = changed,
            libraries = libraries,
            experimentalPsiResolution = experimentalPsiResolution,
        )
        return created
    }

    private fun runKsp(
        provider: SymbolProcessorProvider,
        changed: List<String> = emptyList(),
        log: Boolean = false,
        libraries: List<File> = emptyList(),
        modified: List<File> = emptyList(),
        removed: List<File> = emptyList(),
        experimentalPsiResolution: Boolean = false,
    ) = runKsp(
        Supplier { listOf(provider) },
        changed = changed,
        log = log,
        libraries = libraries,
        modified = modified,
        removed = removed,
        experimentalPsiResolution = experimentalPsiResolution,
    )

    private fun runKsp(
        providers: Supplier<List<SymbolProcessorProvider>>,
        changed: List<String> = emptyList(),
        log: Boolean = false,
        libraries: List<File> = emptyList(),
        modified: List<File> = emptyList(),
        removed: List<File> = emptyList(),
        experimentalPsiResolution: Boolean = false,
    ) {
        val exitCode = KotlinSymbolProcessing(
            config(
                changed = changed,
                log = log,
                libraries = libraries,
                modified = modified,
                removed = removed,
                experimentalPsiResolution = experimentalPsiResolution,
            ),
            providers,
            CommandLineKSPLogger(),
        ).execute()
        assertEquals(KotlinSymbolProcessing.ExitCode.OK, exitCode)
    }

    private fun config(
        changed: List<String> = emptyList(),
        log: Boolean = false,
        libraries: List<File> = emptyList(),
        modified: List<File> = emptyList(),
        removed: List<File> = emptyList(),
        experimentalPsiResolution: Boolean = false,
    ): KSPJvmConfig {
        val srcRoot = File(base, "src/main/kotlin").apply { if (!exists()) a }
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
            incremental = true
            incrementalLog = log
            this.experimentalPsiResolution = experimentalPsiResolution
            modifiedSources = modified
            removedSources = removed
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
