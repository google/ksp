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
import com.google.devtools.ksp.common.FileToFilesMap
import com.google.devtools.ksp.common.FileToSymbolsMap
import com.google.devtools.ksp.common.LookupSymbolWrapper
import com.google.devtools.ksp.common.NoSourceFile
import com.google.devtools.ksp.common.impl.KSNameImpl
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
import org.jetbrains.kotlin.cli.common.ExitCode as CompilerExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.incremental.components.Position
import org.jetbrains.kotlin.incremental.components.ScopeKind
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
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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
    fun `no early exit when the module has an aggregating output`() {
        build(mapOf(File(base, ANY_CHANGES) to setOf(aGen)))
        assertFalse(canExitEarly())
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

    @Test
    fun `isolating outputs are invalidated when a newly added library top-level const shadows a star import`() {
        val lib2Jar = compileKotlinJar(
            "lib2",
            mapOf("p2/ShadowedConst.kt" to "package p2\n\nconst val SHADOWED_CONST = \"from_p2\"\n")
        )
        a.writeText(
            """
            package p1
            import p2.*
            annotation class Anno(val s: String)
            @Anno(SHADOWED_CONST)
            class A
            """.trimIndent() + "\n"
        )
        val seenValues = mutableListOf<Any?>()
        val resolves = processor { resolver, codeGenerator ->
            val cls = resolver.getSymbolsWithAnnotation("p1.Anno").filterIsInstance<KSClassDeclaration>().single()
            seenValues.add(cls.annotations.single().arguments.single().value)
            codeGenerator.createNewFile(Dependencies(false, cls.containingFile!!), "p1", "Gen")
                .use { it.write("gen".toByteArray()) }
        }
        runKsp(resolves, libraries = listOf(STDLIB_JAR, lib2Jar))
        assertEquals(listOf("from_p2"), seenValues)

        val lib1Jar = compileKotlinJar(
            "lib1",
            mapOf("p1/ShadowConst.kt" to "package p1\n\nconst val SHADOWED_CONST = \"from_p1\"\n")
        )
        assertTrue(
            processes(resolves, changed = listOf("p1.ShadowConstKt"), libraries = listOf(STDLIB_JAR, lib2Jar, lib1Jar))
        )
        assertEquals(listOf("from_p2", "from_p1"), seenValues)
        assertFalse(
            processes(
                resolves,
                changed = listOf("java.util.concurrent.Executors"),
                libraries = listOf(STDLIB_JAR, lib2Jar, lib1Jar),
            )
        )
    }

    @Test
    fun `isolating outputs are invalidated when a library const referenced in a Java annotation changes`() {
        a.writeText("package p1\nannotation class Anno(val value: Int)\n")
        src("p1/J.java").writeText(
            """
            package p1;
            @Anno(kotlin.io.ConstantsKt.DEFAULT_BUFFER_SIZE)
            public class J {}
            """.trimIndent() + "\n"
        )
        val seenValues = mutableListOf<Any?>()
        val resolves = processor { resolver, codeGenerator ->
            val cls = resolver.getSymbolsWithAnnotation("p1.Anno").filterIsInstance<KSClassDeclaration>().single()
            seenValues.add(cls.annotations.single().arguments.single().value)
            codeGenerator.createNewFile(Dependencies(false, cls.containingFile!!), "p1", "Gen")
                .use { it.write("gen".toByteArray()) }
        }
        val libs = listOf(STDLIB_JAR)
        runKsp(resolves, libraries = libs)
        assertEquals(listOf(8192), seenValues)

        assertTrue(processes(resolves, changed = listOf("kotlin.io.ConstantsKt"), libraries = libs))
        assertFalse(processes(resolves, changed = listOf("java.util.concurrent.Executors"), libraries = libs))
    }

    @Test
    fun `isolating outputs are invalidated when a library const in a Java compound annotation expression changes`() {
        a.writeText("package p1\nannotation class Anno(val value: Int)\n")
        src("p1/J.java").writeText(
            """
            package p1;
            @Anno(kotlin.io.ConstantsKt.DEFAULT_BUFFER_SIZE + 1)
            public class J {}
            """.trimIndent() + "\n"
        )
        val seenValues = mutableListOf<Any?>()
        val resolves = processor { resolver, codeGenerator ->
            val cls = resolver.getSymbolsWithAnnotation("p1.Anno").filterIsInstance<KSClassDeclaration>().single()
            seenValues.add(cls.annotations.single().arguments.single().value)
            codeGenerator.createNewFile(Dependencies(false, cls.containingFile!!), "p1", "Gen")
                .use { it.write("gen".toByteArray()) }
        }
        val libs = listOf(STDLIB_JAR)
        runKsp(resolves, libraries = libs)
        assertEquals(listOf(8193), seenValues)

        assertTrue(processes(resolves, changed = listOf("kotlin.io.ConstantsKt"), libraries = libs))
        assertFalse(processes(resolves, changed = listOf("java.util.concurrent.Executors"), libraries = libs))
    }

    @Test
    fun `compiled Java library annotation constants do not record jar paths in lookup cache`() {
        val libJar = compileJavaJar(
            "javalib",
            mapOf(
                "p2/LibEnum.java" to "package p2;\npublic enum LibEnum { A }\n",
                "p2/LibConsts.java" to "package p2;\npublic class LibConsts { public static final int VAL = 42; }\n",
                "p2/LibAnno.java" to """
                    package p2;
                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;
                    @Retention(RetentionPolicy.RUNTIME)
                    public @interface LibAnno { LibEnum value(); }
                """.trimIndent() + "\n",
                "p2/LibHolder.java" to "package p2;\npublic class LibHolder { @LibAnno(LibEnum.A) public int field; }\n",
            ),
        )
        a.writeText("package p1\nannotation class Anno(val value: Int)\n")
        src("p1/J.java").writeText(
            """
            package p1;
            @Anno(p2.LibConsts.VAL)
            public class J {}
            """.trimIndent() + "\n"
        )
        val seenValues = mutableListOf<Any?>()
        val resolves = processor { resolver, codeGenerator ->
            val cls = resolver.getSymbolsWithAnnotation("p1.Anno").filterIsInstance<KSClassDeclaration>().single()
            seenValues.add(cls.annotations.single().arguments.single().value)
            val holder = resolver.getClassDeclarationByName(resolver.getKSNameFromString("p2.LibHolder"))!!
            val field = holder.declarations.filterIsInstance<KSPropertyDeclaration>()
                .single { it.simpleName.asString() == "field" }
            field.annotations.single().arguments.single().value
            codeGenerator.createNewFile(Dependencies(false, cls.containingFile!!), "p1", "Gen")
                .use { it.write("gen".toByteArray()) }
        }
        val libs = listOf(STDLIB_JAR, libJar)
        runKsp(resolves, log = true, libraries = libs, experimentalPsiResolution = true)
        assertEquals(listOf(42), seenValues)

        val lookupLog = File(caches, "logs/kspLookupGraph.log").readText()
        assertFalse(".jar!" in lookupLog, "Expected no raw jar paths in lookup log:\n$lookupLog")
        assertTrue(
            processes(resolves, changed = listOf("p2.LibConsts"), libraries = libs, experimentalPsiResolution = true)
        )
        assertFalse(
            processes(
                resolves,
                changed = listOf("java.util.concurrent.Executors"),
                libraries = libs,
                experimentalPsiResolution = true,
            )
        )
    }

    private fun compileJavaJar(name: String, sources: Map<String, String>): File {
        val srcDir = File(tmp, "java-lib-src/$name").apply { mkdirs() }
        val classesDir = File(tmp, "java-lib-classes/$name").apply { mkdirs() }
        val sourcePaths = sources.map { (path, content) ->
            File(srcDir, path).apply {
                parentFile.mkdirs()
                writeText(content)
            }.absolutePath
        }
        val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler())
        val out = ByteArrayOutputStream()
        val rc = compiler.run(null, PrintStream(out), PrintStream(out), *listOf("-d", classesDir.absolutePath).plus(sourcePaths).toTypedArray())
        assertEquals(0, rc, "Failed to compile Java jar $name:\n$out")
        val jar = File(tmp, "libs/$name.jar").apply { parentFile.mkdirs() }
        ZipOutputStream(jar.outputStream()).use { zos ->
            classesDir.walkTopDown().filter { it.isFile }.forEach { cls ->
                zos.putNextEntry(ZipEntry(cls.relativeTo(classesDir).path.replace(File.separatorChar, '/')))
                zos.write(cls.readBytes())
                zos.closeEntry()
            }
        }
        return jar
    }

    private fun compileKotlinJar(name: String, sources: Map<String, String>): File {
        val srcDir = File(tmp, "lib-src/$name").apply { mkdirs() }
        val sourcePaths = sources.map { (path, content) ->
            File(srcDir, path).apply {
                parentFile.mkdirs()
                writeText(content)
            }.absolutePath
        }
        val jar = File(tmp, "libs/$name.jar").apply { parentFile.mkdirs() }
        val output = ByteArrayOutputStream()
        val args = sourcePaths + listOf(
            "-d", jar.absolutePath,
            "-no-stdlib",
            "-jvm-target", "17",
            "-module-name", name,
            "-classpath", STDLIB_JAR.absolutePath,
        )
        val exitCode = K2JVMCompiler().exec(PrintStream(output), *args.toTypedArray())
        assertEquals(CompilerExitCode.OK, exitCode, "Failed to compile $name:\n$output")
        return jar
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
    )

    /** Runs a full incremental build in which [outputs] were generated from the sources in [sourceToOutputs]. */
    private fun build(
        sourceToOutputs: Map<File, Set<File>>,
        outputs: Set<File> = sourceToOutputs.values.flatten().toSet(),
        modified: List<File> = emptyList(),
        sources: List<File> = listOf(a),
        recordLookups: (DualLookupTracker) -> Unit = {},
    ) {
        val tracker = DualLookupTracker()
        context(modified = modified, tracker = tracker).run {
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
            changed,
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
        experimentalPsiResolution: Boolean = false,
    ) = runKsp(Supplier { listOf(provider) }, changed, log, libraries, experimentalPsiResolution)

    private fun runKsp(
        providers: Supplier<List<SymbolProcessorProvider>>,
        changed: List<String> = emptyList(),
        log: Boolean = false,
        libraries: List<File> = emptyList(),
        experimentalPsiResolution: Boolean = false,
    ) {
        val exitCode = KotlinSymbolProcessing(
            config(changed, log, libraries, experimentalPsiResolution),
            providers,
            CommandLineKSPLogger(),
        ).execute()
        assertEquals(KotlinSymbolProcessing.ExitCode.OK, exitCode)
    }

    private fun config(
        changed: List<String> = emptyList(),
        log: Boolean = false,
        libraries: List<File> = emptyList(),
        experimentalPsiResolution: Boolean = false,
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
            incremental = true
            incrementalLog = log
            this.experimentalPsiResolution = experimentalPsiResolution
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
