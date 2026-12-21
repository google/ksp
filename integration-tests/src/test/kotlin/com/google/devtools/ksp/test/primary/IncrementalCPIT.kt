package com.google.devtools.ksp.test.primary

import com.google.devtools.ksp.test.fixtures.TemporaryTestProject
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Assert
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.tools.ToolProvider

@RunWith(Parameterized::class)
class IncrementalCPIT(experimentalPsiResolution: Boolean) {
    @Rule
    @JvmField
    val project: TemporaryTestProject = TemporaryTestProject(
        "incremental-classpath",
        experimentalPsiResolution = experimentalPsiResolution
    )

    companion object {
        @JvmStatic
        @Parameterized.Parameters
        fun data(): Collection<Boolean> = listOf(true, false)
    }

    private val src2Dirty = listOf(
        "l1/src/main/kotlin/p1/L1.kt" to setOf(
            "w: [ksp] p1/K1.kt",
            "w: [ksp] processing done",
        ),
        "l2/src/main/kotlin/p1/L2.kt" to setOf(
            "w: [ksp] p1/K1.kt",
            "w: [ksp] p1/K2.kt",
            "w: [ksp] processing done",
        ),
        "l3/src/main/kotlin/p1/L3.kt" to setOf(
            "w: [ksp] p1/K3.kt",
            "w: [ksp] processing done",
        ),
        "l4/src/main/kotlin/p1/L4.kt" to setOf(
            "w: [ksp] p1/K3.kt",
            "w: [ksp] processing done",
        ),
        "l5/src/main/kotlin/p1/L5.kt" to setOf(
            "w: [ksp] processing done",
        ),
    )

    private val emptyMessage = setOf("w: [ksp] processing done")

    private fun writeJar(file: File, entries: Map<String, ByteArray>) {
        ZipOutputStream(file.outputStream()).use { zos ->
            entries.forEach { (name, content) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(content)
                zos.closeEntry()
            }
        }
    }

    private fun compileClass(pkg: String, name: String): ByteArray {
        val dir = Files.createTempDirectory("ksp-cp-snapshot-test").toFile()
        try {
            val src = File(dir, "$pkg/$name.java").apply {
                parentFile.mkdirs()
                writeText("package $pkg; public class $name {}")
            }
            val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler())
            Assert.assertEquals(0, compiler.run(null, null, null, src.path))
            return File(dir, "$pkg/$name.class").readBytes()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun testClasspathSnapshotDataFileCountMismatchRecovery() {
        val task = ":workload:kspKotlin"
        val gradleRunner = GradleRunner.create().withProjectDir(project.root)
            .withArguments(task, "--no-build-cache", "--info")
        val allSources = emptyMessage + setOf("w: [ksp] p1/K1.kt", "w: [ksp] p1/K2.kt", "w: [ksp] p1/K3.kt")

        // Two same-named jars at different paths: when their contents match, Gradle's
        // StructureTransformAction deduplicates them to the same output.bin, changing
        // classpathStructure's file count while `libraries` stays identical (#3334).
        File(project.root, "workload/build.gradle.kts").appendText(
            "\ndependencies { implementation(files(\"dirA/classes.jar\", \"dirB/classes.jar\")) }\n"
        )
        val jar1 = File(project.root, "workload/dirA/classes.jar").apply { parentFile.mkdirs() }
        val jar2 = File(project.root, "workload/dirB/classes.jar").apply { parentFile.mkdirs() }
        val manifest = "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\n".toByteArray()
        val extraClass = "p2/Extra.class" to compileClass("p2", "Extra")
        writeJar(jar1, mapOf(manifest))
        writeJar(jar2, mapOf(manifest, extraClass))

        val initial = gradleRunner.build()
        Assert.assertEquals(TaskOutcome.SUCCESS, initial.task(task)?.outcome)

        // Shrink: dirB/classes.jar now matches dirA/classes.jar (allDataFiles shrinks by 1).
        writeJar(jar2, mapOf(manifest))
        val afterShrink = gradleRunner.build()
        Assert.assertEquals(TaskOutcome.SUCCESS, afterShrink.task(task)?.outcome)
        Assert.assertTrue(afterShrink.output.contains("[ksp] Classpath snapshot data file count changed"))
        Assert.assertEquals(allSources, afterShrink.output.lines().filter { it.startsWith("w: [ksp]") }.toSet())

        // Expand: dirB/classes.jar diverges again (allDataFiles grows by 1).
        writeJar(jar2, mapOf(manifest, extraClass))
        val afterExpand = gradleRunner.build()
        Assert.assertEquals(TaskOutcome.SUCCESS, afterExpand.task(task)?.outcome)
        Assert.assertTrue(afterExpand.output.contains("[ksp] Classpath snapshot data file count changed"))
        Assert.assertEquals(allSources, afterExpand.output.lines().filter { it.startsWith("w: [ksp]") }.toSet())

        // Incremental processing should resume normally after recovery.
        File(project.root, "l2/src/main/kotlin/p1/L2.kt").appendText("\n{ val v100 = 100 }\n")
        val incremental = gradleRunner.build()
        Assert.assertEquals(TaskOutcome.SUCCESS, incremental.task(task)?.outcome)
        val dirties = incremental.output.lines().filter { it.startsWith("w: [ksp]") }.toSet()
        Assert.assertEquals(emptyMessage + setOf("w: [ksp] p1/K1.kt", "w: [ksp] p1/K2.kt"), dirties)
    }

    @Test
    fun testCorruptedClasspathSnapshotRecovery() {
        val task = ":workload:kspKotlin"
        val gradleRunner = GradleRunner.create().withProjectDir(project.root)
            .withArguments(task, "--no-build-cache", "--info")

        val initial = gradleRunner.build()
        Assert.assertEquals(TaskOutcome.SUCCESS, initial.task(task)?.outcome)

        val snapshot = File(project.root, "workload/build/kspCaches/main/classpath-structure.bin")
        Assert.assertTrue("Expected a classpath snapshot", snapshot.exists())
        snapshot.writeText("unused")

        File(project.root, "workload/src/main/kotlin/p1/K1.kt").appendText("\n// Trigger KSP again.\n")
        val rebuilt = gradleRunner.build()
        Assert.assertEquals(TaskOutcome.SUCCESS, rebuilt.task(task)?.outcome)
        Assert.assertTrue(rebuilt.output.contains("[ksp] Could not read the previous classpath snapshot"))
        val processed = rebuilt.output.lines().filter { it.startsWith("w: [ksp]") }.toSet()
        Assert.assertEquals(
            emptyMessage + setOf("w: [ksp] p1/K1.kt", "w: [ksp] p1/K2.kt", "w: [ksp] p1/K3.kt"),
            processed,
        )

        // K2 depends on L2, so changing L2 should reprocess the untouched K2 after recovery.
        File(project.root, "l2/src/main/kotlin/p1/L2.kt").appendText("\n{ val v100 = 100 }\n")
        val incremental = gradleRunner.build()
        Assert.assertEquals(TaskOutcome.SUCCESS, incremental.task(task)?.outcome)
        val dirties = incremental.output.lines().filter { it.startsWith("w: [ksp]") }.toSet()
        Assert.assertEquals(emptyMessage + setOf("w: [ksp] p1/K1.kt", "w: [ksp] p1/K2.kt"), dirties)
    }

    @Test
    fun testCPChanges() {
        val gradleRunner = GradleRunner.create().withProjectDir(project.root)

        gradleRunner.withArguments("clean", "assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:assemble")?.outcome)
        }

        src2Dirty.forEach { (src, _) ->
            File(project.root, src).appendText("\n\n")
            gradleRunner.withArguments("assemble").build().let { result ->
                // Trivial changes should not result in re-processing.
                Assert.assertEquals(TaskOutcome.UP_TO_DATE, result.task(":workload:kspKotlin")?.outcome)
            }
        }

        var i = 100
        src2Dirty.forEach { (src, expectedDirties) ->
            File(project.root, src).appendText("\n{ val v$i = ${i++} }\n")
            gradleRunner.withArguments("assemble").build().let { result ->
                Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
                val dirties = result.output.lines().filter { it.startsWith("w: [ksp]") }.toSet()
                Assert.assertEquals(expectedDirties, dirties)
            }
        }

        src2Dirty.forEach { (src, _) ->
            File(project.root, src).appendText("\n\nclass C${i++}\n")
            gradleRunner.withArguments("assemble").build().let { result ->
                Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
                val dirties = result.output.lines().filter { it.startsWith("w: [ksp]") }.toSet()
                // Non-signature changes should not affect anything.
                Assert.assertEquals(emptyMessage, dirties)
            }
        }
    }

    private val func2Dirty = listOf(
        "l1/src/main/kotlin/p1/TopFunc1.kt" to setOf(
            "w: [ksp] processing done",
        ),
    )

    @Test
    fun testCPChangesForFunctions() {
        val gradleRunner = GradleRunner.create().withProjectDir(project.root)

        gradleRunner.withArguments("clean", "assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:assemble")?.outcome)
        }

        // Dummy changes
        func2Dirty.forEach { (src, _) ->
            File(project.root, src).appendText("\n\n")
            gradleRunner.withArguments("assemble").build().let { result ->
                // Trivial changes should not result in re-processing.
                Assert.assertEquals(TaskOutcome.UP_TO_DATE, result.task(":workload:kspKotlin")?.outcome)
            }
        }

        // Value changes
        func2Dirty.forEach { (src, _) ->
            File(project.root, src).writeText("package p1\n\nfun MyTopFunc1(): Int = 1")
            gradleRunner.withArguments("assemble").build().let { result ->
                // Value changes should not result in re-processing.
                Assert.assertEquals(TaskOutcome.UP_TO_DATE, result.task(":workload:kspKotlin")?.outcome)
            }
        }

        // Signature changes
        func2Dirty.forEach { (src, expectedDirties) ->
            File(project.root, src).writeText("package p1\n\nfun MyTopFunc1(): Double = 1.0")
            gradleRunner.withArguments("assemble").build().let { result ->
                Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
                val dirties = result.output.lines().filter { it.startsWith("w: [ksp]") }.toSet()
                Assert.assertEquals(expectedDirties, dirties)
            }
        }
    }

    private val prop2Dirty = listOf(
        "l1/src/main/kotlin/p1/TopProp1.kt" to setOf(
            "w: [ksp] processing done",
        ),
    )

    @Test
    fun testCPChangesForProperties() {
        val gradleRunner = GradleRunner.create().withProjectDir(project.root)

        gradleRunner.withArguments("clean", "assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:assemble")?.outcome)
        }

        // Dummy changes
        prop2Dirty.forEach { (src, _) ->
            File(project.root, src).appendText("\n\n")
            gradleRunner.withArguments("assemble").build().let { result ->
                // Trivial changes should not result in re-processing.
                Assert.assertEquals(TaskOutcome.UP_TO_DATE, result.task(":workload:kspKotlin")?.outcome)
            }
        }

        // Value changes
        prop2Dirty.forEach { (src, _) ->
            File(project.root, src).writeText("package p1\n\nval MyTopProp1: Int = 1")
            gradleRunner.withArguments("assemble").build().let { result ->
                // Value changes should not result in re-processing.
                Assert.assertEquals(TaskOutcome.UP_TO_DATE, result.task(":workload:kspKotlin")?.outcome)
            }
        }

        // Signature changes
        prop2Dirty.forEach { (src, expectedDirties) ->
            File(project.root, src).writeText("package p1\n\nval MyTopProp1: Double = 1.0")
            gradleRunner.withArguments("assemble").build().let { result ->
                Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
                val dirties = result.output.lines().filter { it.startsWith("w: [ksp]") }.toSet()
                Assert.assertEquals(expectedDirties, dirties)
            }
        }
    }

    private fun toggleFlags(vararg extras: String) {
        val gradleRunner = GradleRunner.create().withProjectDir(project.root)

        gradleRunner.withArguments(
            *extras,
            "--rerun-tasks",
            "-Pksp.incremental=true",
            "-Pksp.incremental.intermodule=true",
            "assemble"
        ).build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
        }

        gradleRunner.withArguments(
            *extras,
            "--rerun-tasks",
            "-Pksp.incremental=false",
            "-Pksp.incremental.intermodule=true",
            "assemble"
        ).build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
        }

        gradleRunner.withArguments(
            *extras,
            "--rerun-tasks",
            "-Pksp.incremental=true",
            "-Pksp.incremental.intermodule=false",
            "assemble"
        ).build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
        }

        gradleRunner.withArguments(
            *extras,
            "--rerun-tasks",
            "-Pksp.incremental=false",
            "-Pksp.incremental.intermodule=false",
            "assemble"
        ).build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
        }
    }

    @Test
    fun toggleIncrementalFlagsWithoutConfigurationCache() {
        toggleFlags("--no-configuration-cache")
    }

    @Test
    fun testTopLevelFunctionAndConstChanges() {
        val gradleRunner = GradleRunner.create().withProjectDir(project.root)

        val topConst = File(project.root, "l1/src/main/kotlin/p1/TopConst1.kt")
        topConst.writeText("package p1\n\nconst val MyTopConst1 = \"v1\"\n")
        File(project.root, "workload/src/main/kotlin/p1/K4.kt").writeText(
            """
            package p1

            annotation class MyAnno(val s: String)

            @MyAnno(MyTopConst1)
            open class K4 {
                val v = MyTopFunc1()
            }
            """.trimIndent()
        )

        gradleRunner.withArguments("clean", "assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:assemble")?.outcome)
        }

        File(project.root, "l1/src/main/kotlin/p1/TopFunc1.kt").writeText("package p1\n\nfun MyTopFunc1(): String = \"\"")
        gradleRunner.withArguments("assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
            val dirties = result.output.lines().filter { it.startsWith("w: [ksp]") }.toSet()
            Assert.assertEquals(emptyMessage + setOf("w: [ksp] p1/K4.kt"), dirties)
        }

        topConst.writeText("package p1\n\nconst val MyTopConst1 = \"v2\"\n")
        gradleRunner.withArguments("assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
            val dirties = result.output.lines().filter { it.startsWith("w: [ksp]") }.toSet()
            Assert.assertEquals(emptyMessage + setOf("w: [ksp] p1/K4.kt"), dirties)
        }
    }

    @Test
    fun testMultifileClassChanges() {
        val gradleRunner = GradleRunner.create().withProjectDir(project.root)
        // Two parts of the multifile class p1.Utils. Classpath changes are reported for the facade p1.Utils.
        fun writeUtilsPart(name: String, declaration: String) =
            File(project.root, "l1/src/main/kotlin/p1/$name.kt")
                .writeText("@file:JvmMultifileClass\n@file:JvmName(\"Utils\")\n\npackage p1\n\n$declaration\n")
        writeUtilsPart("UtilsFunc", "fun utilsFunc(): Int = 0")
        writeUtilsPart("UtilsConst", "const val UTILS_CONST = \"v1\"")
        File(project.root, "workload/src/main/kotlin/p1/K5.kt").writeText(
            """
            package p1

            annotation class MyAnno(val s: String)

            @MyAnno(UTILS_CONST)
            open class K5 {
                val v = utilsFunc()
            }
            """.trimIndent()
        )
        gradleRunner.withArguments("clean", "assemble").build()
        val k5 = "w: [ksp] p1/K5.kt"

        File(project.root, "l1/src/main/kotlin/p9/Unrelated.kt").apply { parentFile.mkdirs() }
            .writeText("package p9\n\nclass Unrelated\n")
        gradleRunner.withArguments("assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
            val dirties = result.output.lines().filter { it.startsWith("w: [ksp]") }.toSet()
            Assert.assertFalse(k5 in dirties)
        }

        writeUtilsPart("UtilsFunc", "fun utilsFunc(): String = \"\"")
        gradleRunner.withArguments("assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
            val dirties = result.output.lines().filter { it.startsWith("w: [ksp]") }.toSet()
            Assert.assertEquals(emptyMessage + k5, dirties)
        }

        writeUtilsPart("UtilsConst", "const val UTILS_CONST = \"v2\"")
        gradleRunner.withArguments("assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
            val dirties = result.output.lines().filter { it.startsWith("w: [ksp]") }.toSet()
            Assert.assertEquals(emptyMessage + k5, dirties)
        }
    }

    @Test
    fun testShadowingTopLevelConstAddedInLibrary() {
        val gradleRunner = GradleRunner.create().withProjectDir(project.root)

        File(project.root, "l2/src/main/kotlin/p2/ShadowedConst.kt").apply {
            parentFile.mkdirs()
        }.writeText("package p2\n\nconst val SHADOWED_CONST = \"from_p2\"\n")
        File(project.root, "workload/src/main/kotlin/p1/KShadow.kt").writeText(
            """
            package p1

            import p2.*

            annotation class MyAnno(val s: String)

            @MyAnno(SHADOWED_CONST)
            open class KShadow
            """.trimIndent() + "\n"
        )

        gradleRunner.withArguments("clean", "assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:assemble")?.outcome)
        }

        File(project.root, "l1/src/main/kotlin/p1/ShadowConst.kt")
            .writeText("package p1\n\nconst val SHADOWED_CONST = \"from_p1\"\n")
        gradleRunner.withArguments("assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
            val dirties = result.output.lines().filter { it.startsWith("w: [ksp]") }.toSet()
            Assert.assertEquals(emptyMessage + setOf("w: [ksp] p1/KShadow.kt"), dirties)
        }
    }

    @Test
    fun testJavaAnnotationConstantReferenceChange() {
        val gradleRunner = GradleRunner.create().withProjectDir(project.root)

        val topConst = File(project.root, "l1/src/main/kotlin/p1/TopConst1.kt")
        topConst.writeText("package p1\n\nconst val MyTopConst1 = \"v1\"\n")
        File(project.root, "workload/src/main/kotlin/p1/MyAnno.kt").writeText(
            "package p1\n\nannotation class MyAnno(val s: String)\n"
        )
        File(project.root, "workload/src/main/kotlin/p1/K4.kt").writeText(
            """
            package p1

            @MyAnno(MyTopConst1)
            open class K4
            """.trimIndent() + "\n"
        )
        File(project.root, "workload/src/main/java/p1/JConst.java").apply {
            parentFile.mkdirs()
        }.writeText(
            """
            package p1;

            @MyAnno(s = TopConst1Kt.MyTopConst1)
            public class JConst {}
            """.trimIndent() + "\n"
        )

        gradleRunner.withArguments("clean", "assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:assemble")?.outcome)
        }

        topConst.writeText("package p1\n\nconst val MyTopConst1 = \"v2\"\n")
        gradleRunner.withArguments("assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
            val dirties = result.output.lines().filter { it.startsWith("w: [ksp]") }.toSet()
            Assert.assertTrue("w: [ksp] p1/K4.kt" in dirties)
            Assert.assertEquals(emptyMessage + setOf("w: [ksp] p1/K4.kt", "w: [ksp] p1/JConst.java"), dirties)
        }
    }

    @Test
    fun toggleIncrementalFlagsWithConfigurationCache() {
        toggleFlags("--configuration-cache")
    }
}
