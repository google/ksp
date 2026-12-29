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

package com.google.devtools.ksp.test.secondary

import com.google.devtools.ksp.test.fixtures.TemporaryTestProject
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Assert
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

@RunWith(Parameterized::class)
class IncrementalAnnotationArgumentClassReferences(experimentalPsiResolution: Boolean) {

    @Rule
    @JvmField
    val project: TemporaryTestProject = TemporaryTestProject(
        "incremental-annotation-argument-class-references",
        experimentalPsiResolution = experimentalPsiResolution
    )

    companion object {

        @JvmStatic
        @Parameterized.Parameters
        fun data(): Collection<Boolean> = listOf(true, false)

        private const val TARGET: String = "downstream"
        private const val KSP_KOTLIN: String = ":$TARGET:kspKotlin"
        private const val ASSEMBLE: String = "assemble"
        private const val CLEAN: String = "clean"
        private const val PROCESSOR_LABEL: String = "[TestProcessor]"
        private const val LOADER_LABEL: String = "[KSPLoaderId]"
    }

    @Test
    fun testUpToDate() {
        val gradleRunner = GradleRunner.create().withProjectDir(project.root)

        gradleRunner.withArguments(CLEAN, ASSEMBLE).build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":$TARGET:assemble")?.outcome)
        }

        gradleRunner.withArguments(ASSEMBLE).build().let { result ->
            Assert.assertEquals(TaskOutcome.UP_TO_DATE, result.task(KSP_KOTLIN)?.outcome)
        }
    }

    @Test
    fun testProcessorChange() {
        val gradleRunner = GradleRunner.create().withProjectDir(project.root)
        // 1. Clean build
        val expected = mutableListOf<String>()
        gradleRunner.withArguments(CLEAN, ASSEMBLE).build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(KSP_KOTLIN)?.outcome)
            val processedClasses = result.output.lines().filter { it.startsWith(PROCESSOR_LABEL) }
            expected.addAll(processedClasses)
            Assert.assertTrue("Expected processed classes, but found none", expected.isNotEmpty())
        }

        // 2. Apply change to upstream class
        val fileToChange = "upstream/src/main/kotlin/UpstreamChanges.kt"
        val change = "{ val prop2 = false }"
        File(project.root, fileToChange).appendText(change)

        // 3. Rebuild
        gradleRunner.withArguments(ASSEMBLE).build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(KSP_KOTLIN)?.outcome)
            val actual = result.output.lines().filter { it.startsWith(PROCESSOR_LABEL) }
            Assert.assertEquals(
                "\n${expected.joinToString("\n")}\n[SEPARATOR]\n${actual.joinToString("\n")}",
                expected,
                actual
            )
        }
    }

    @Test
    fun testTransitiveJavaClasspathChange() {
        val gradleRunner = GradleRunner.create().withProjectDir(project.root)
        val downstreamProcessed = "$PROCESSOR_LABEL Processing DownstreamClass"
        // 1. Clean build
        gradleRunner.withArguments(CLEAN, ASSEMBLE).build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(KSP_KOTLIN)?.outcome)
            Assert.assertTrue(result.output.lines().contains(downstreamProcessed))
            Assert.assertTrue(result.output.lines().contains("$PROCESSOR_LABEL Processing UpstreamChangesJava"))
        }

        // 2. Apply an ABI change to the upstream Java class that only the classpath refers to
        val fileToChange = File(project.root, "upstream/src/main/java/com/example/upstream/UpstreamChangesJava.java")
        fileToChange.writeText(
            fileToChange.readText().replace("{", "{\n    public void addedMember() {\n    }\n")
        )

        // 3. Rebuild
        gradleRunner.withArguments(ASSEMBLE).build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(KSP_KOTLIN)?.outcome)
            // Bug: the downstream sources are wrongly considered up to date and nothing is
            // reprocessed, because invalidation stops at the class file path of the changed class.
            Assert.assertFalse(result.output.lines().contains(downstreamProcessed))
        }
    }

    /**
     * Both `:upstream` and `:downstream` apply the same processor, so they resolve an identical
     * processor classpath. By default (unset) and with `-Pksp.classloader.cache.processors=false`
     * each gets its own processor classloader; with `-Pksp.classloader.cache.processors=true`
     * they must share a single one within a build and get a fresh one on the next build.
     *
     * Also asserts that caching does not change what the processor does.
     *
     * Reuse, cross-build clearing, and output parity are asserted from the same builds rather than
     * split across separate tests: each build of this project is expensive, and sharing them avoids
     * repeating them. Worth splitting if this fixture ever becomes cheap to build.
     */
    @Test
    fun testProcessorClassloaderCaching() {
        val gradleRunner = GradleRunner.create().withProjectDir(project.root)

        data class RunResult(val loaders: Set<String>, val processed: List<String>)

        fun build(cacheEnabled: Boolean?, expectedLoaders: Int): RunResult {
            val result = gradleRunner
                .withArguments(
                    listOfNotNull(
                        CLEAN,
                        ASSEMBLE,
                        cacheEnabled?.let { "-Pksp.classloader.cache.processors=$it" }
                    )
                )
                .build()
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(KSP_KOTLIN)?.outcome)
            val loaders = result.output.lines().filter { it.startsWith(LOADER_LABEL) }.toSet()
            Assert.assertEquals(
                "expected $expectedLoaders processor classloader(s) for cacheEnabled=$cacheEnabled, got $loaders",
                expectedLoaders,
                loaders.size
            )
            return RunResult(loaders, result.output.lines().filter { it.startsWith(PROCESSOR_LABEL) })
        }

        val defaultRun = build(cacheEnabled = null, expectedLoaders = 2)
        val offRun = build(cacheEnabled = false, expectedLoaders = 2)
        val onRun = build(cacheEnabled = true, expectedLoaders = 1)
        val secondOnRun = build(cacheEnabled = true, expectedLoaders = 1)

        // Caching the classloader must not change processing behaviour.
        Assert.assertEquals(offRun.processed, defaultRun.processed)
        Assert.assertEquals(offRun.processed, onRun.processed)

        // The cache is build-scoped: loaders must be closed and cleared when a build finishes so
        // they do not leak across builds or keep processor jars locked on Windows.
        Assert.assertNotEquals(
            "expected processor classloader cache to be cleared between builds, got ${onRun.loaders}",
            onRun.loaders,
            secondOnRun.loaders
        )
    }

    @Test
    fun testRootPackageJavaOnDemandImportShadowing() {
        project.appendProperty("ksp.incremental.log=true")
        project.appendProperty("ksp.incremental.log.graph.origin=RootJavaConsumer")
        File(project.root, "downstream/src/main/java/RootJavaConsumer.java").apply {
            parentFile.mkdirs()
        }.writeText(
            """
            import com.example.upstream.*;

            @ExampleJavaReference(UpstreamExplicitTarget.class)
            public class RootJavaConsumer {
                public UpstreamChangesJava helper() {
                    return null;
                }
            }
            """.trimIndent() + "\n"
        )
        val gradleRunner = GradleRunner.create().withProjectDir(project.root)

        gradleRunner.withArguments(CLEAN, ASSEMBLE).build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(KSP_KOTLIN)?.outcome)
            Assert.assertTrue(result.output.lines().contains("$PROCESSOR_LABEL Processing RootJavaConsumer"))
        }

        val dotFiles = File(project.root, TARGET).walk().filter { it.name == "kspLookupGraphOrigin.dot" }.toList()
        Assert.assertTrue("Expected kspLookupGraphOrigin.dot to be generated in :$TARGET", dotFiles.isNotEmpty())
        val dotContent = dotFiles.single().readText()
        Assert.assertTrue(
            "Expected root-package edge in kspLookupGraphOrigin.dot, got:\n$dotContent",
            dotContent.contains("\"RootJavaConsumer\" -> \"UpstreamExplicitTarget\";")
        )
        Assert.assertFalse(
            "Expected no <anonymous> scope prefix in kspLookupGraphOrigin.dot, got:\n$dotContent",
            dotContent.contains("<anonymous>")
        )

        File(project.root, "downstream/src/main/kotlin/UpstreamChangesJava.kt").writeText(
            "class UpstreamChangesJava\n"
        )

        gradleRunner.withArguments(ASSEMBLE).build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(KSP_KOTLIN)?.outcome)
            Assert.assertTrue(
                "Expected RootJavaConsumer to be reprocessed when root-package UpstreamChangesJava shadows * import",
                result.output.lines().contains("$PROCESSOR_LABEL Processing RootJavaConsumer")
            )
        }
    }

    @Test
    fun testBacktickedDottedKotlinFunctionIncrementalInvalidation() {
        File(project.root, "downstream/src/main/kotlin/DottedTarget.kt").writeText(
            """
            package com.example.downstream

            @JvmName("dottedTarget")
            fun `dotted.target`(): Int = 1
            """.trimIndent() + "\n"
        )
        File(project.root, "downstream/src/main/kotlin/DownstreamClass.kt").writeText(
            """
            @ExampleReference(UpstreamExplicitTarget::class)
            class DownstreamClass {
                fun callDotted() = com.example.downstream.`dotted.target`()
            }
            """.trimIndent() + "\n"
        )
        val gradleRunner = GradleRunner.create().withProjectDir(project.root)

        gradleRunner.withArguments(CLEAN, KSP_KOTLIN).build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(KSP_KOTLIN)?.outcome)
            Assert.assertTrue(result.output.lines().contains("$PROCESSOR_LABEL Processing DownstreamClass"))
        }

        File(project.root, "downstream/src/main/kotlin/DottedTarget.kt").writeText(
            """
            package com.example.downstream

            @JvmName("dottedTarget")
            fun `dotted.target`(): Int = 2
            """.trimIndent() + "\n"
        )

        gradleRunner.withArguments(KSP_KOTLIN).build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(KSP_KOTLIN)?.outcome)
            Assert.assertTrue(
                "Expected DownstreamClass to be reprocessed after modifying backticked `dotted.target` function",
                result.output.lines().contains("$PROCESSOR_LABEL Processing DownstreamClass")
            )
        }
    }
}
