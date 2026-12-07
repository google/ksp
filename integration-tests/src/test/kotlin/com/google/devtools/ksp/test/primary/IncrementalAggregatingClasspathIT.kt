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

package com.google.devtools.ksp.test.primary

import com.google.devtools.ksp.test.fixtures.TemporaryTestProject
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

/**
 * End-to-end incremental Gradle runs of `:workload:kspKotlin` with aggregating outputs and real KAPT classpath diffs.
 */
@RunWith(Parameterized::class)
class IncrementalAggregatingClasspathIT(experimentalPsiResolution: Boolean) {
    @Rule
    @JvmField
    val project = TemporaryTestProject(
        "incremental-aggregating-classpath",
        "incremental-classpath",
        experimentalPsiResolution = experimentalPsiResolution,
    )

    private val p6Log by lazy { File(project.root, "workload/build/generated/ksp/main/resources/p6.log") }
    private val servicesLog by lazy { File(project.root, "workload/build/generated/ksp/main/resources/services.log") }
    private val detailsLog by lazy { File(project.root, "workload/build/generated/ksp/main/resources/details.log") }

    @Test
    fun `the aggregating output is regenerated only when a class in its package changes`() {
        addToClasspath("p6", "A")
        build()
        assertEquals("p6.A\n", p6Log.readText())

        addToClasspath("p5", "Unrelated")
        build().let { result ->
            assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
            assertFalse(result.output.contains(LOADED_PROVIDERS))
        }
        assertEquals("p6.A\n", p6Log.readText())

        addToClasspath("p6", "B")
        assertTrue(build().output.contains(LOADED_PROVIDERS))
        assertEquals("p6.A\np6.B\n", p6Log.readText())

        removeFromClasspath("p6", "A")
        build()
        assertEquals("p6.B\n", p6Log.readText())
    }

    @Test
    fun `a processor that found nothing in a classpath package runs when a class is added to it`() {
        build()
        assertFalse(p6Log.exists())

        addToClasspath("p6", "A")
        build()
        assertEquals("p6.A\n", p6Log.readText())
    }

    @Test
    fun `removing all classes in the watched package does not resurrect the aggregating output on early exit`() {
        addToClasspath("p6", "A")
        build()
        assertEquals("p6.A\n", p6Log.readText())

        removeFromClasspath("p6", "A")
        build()
        assertFalse("p6.log must be removed when p6 becomes empty", p6Log.exists())

        addToClasspath("p5", "Unrelated1")
        build()
        assertFalse("p6.log must not reappear on the next build", p6Log.exists())

        addToClasspath("p5", "Unrelated2")
        build().let { result ->
            assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
            assertFalse("subsequent unrelated change should exit early", result.output.contains(LOADED_PROVIDERS))
        }
        assertFalse("p6.log must not be resurrected on early exit", p6Log.exists())
    }

    @Test
    fun `AutoService pattern deleting the last annotated source does not resurrect the aggregating output`() {
        val serviceFile = File(project.root, "workload/src/main/kotlin/p1/MyService.kt")
        serviceFile.writeText(
            """
            package p1
            annotation class Service
            @Service
            class Impl
            """.trimIndent()
        )
        build()
        assertEquals("p1.Impl\n", servicesLog.readText())

        assertTrue(serviceFile.delete())
        build()
        assertFalse("services.log must be removed when last annotated source is deleted", servicesLog.exists())

        addToClasspath("p5", "Unrelated1")
        build()
        assertFalse("services.log must not reappear on the next build", servicesLog.exists())

        addToClasspath("p5", "Unrelated2")
        build().let { result ->
            assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
            assertFalse("subsequent unrelated change should exit early", result.output.contains(LOADED_PROVIDERS))
        }
        assertFalse("services.log must not be resurrected on early exit", servicesLog.exists())
    }

    @Test
    fun `aggregating output tracks nested class, sealed subclass, enum entry, traversed type, and top-level members`() {
        writeInL4(
            "p7/Outer.kt",
            """
            package p7
            class Outer {
                class Inner {
                    val a: Int = 1
                }
            }
            """.trimIndent(),
        )
        writeInL4(
            "p7/MySealed.kt",
            """
            package p7
            sealed class MySealed
            class Sub1 : MySealed()
            """.trimIndent(),
        )
        writeInL4(
            "p7/MyEnum.kt",
            """
            package p7
            enum class MyEnum { ONE }
            """.trimIndent(),
        )
        writeInL4(
            "p8/Target.kt",
            """
            package p8
            class Target {
                val x: Int = 1
            }
            """.trimIndent(),
        )
        writeInL4(
            "p7/Holder.kt",
            """
            package p7
            class Holder {
                val target: p8.Target = p8.Target()
            }
            """.trimIndent(),
        )
        writeInL4(
            "p8/TopHelpers.kt",
            """
            package p8
            const val TAG = "v1"
            fun makeValue(): Int = 1
            """.trimIndent(),
        )
        File(project.root, "workload/src/main/kotlin/p1/UseTop.kt").writeText(
            """
            package p1
            annotation class Tag(val value: String)
            @Tag(p8.TAG)
            class UseTop {
                val v = p8.makeValue()
            }
            """.trimIndent()
        )

        build()
        assertEquals(
            """
            nested:p7.Outer.Inner:a
            sealed:p7.Sub1
            enum:ONE
            traversed:p8.Target:x
            top:tag=v1,type=kotlin.Int
            """.trimIndent() + "\n",
            detailsLog.readText(),
        )

        // Unrelated classpath change exits early.
        addToClasspath("p5", "Unrelated1")
        build().let { result ->
            assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
            assertFalse(result.output.contains(LOADED_PROVIDERS))
        }

        // Nested class change (real KAPT name p7/Outer$Inner -> p7.Outer.Inner).
        writeInL4(
            "p7/Outer.kt",
            """
            package p7
            class Outer {
                class Inner {
                    val a: Int = 1
                    val b: String = ""
                }
            }
            """.trimIndent(),
        )
        assertTrue(build().output.contains(LOADED_PROVIDERS))
        assertEquals(
            """
            nested:p7.Outer.Inner:a,b
            sealed:p7.Sub1
            enum:ONE
            traversed:p8.Target:x
            top:tag=v1,type=kotlin.Int
            """.trimIndent() + "\n",
            detailsLog.readText(),
        )

        // New sealed subclass in a separate file in the same package.
        writeInL4(
            "p7/Sub2.kt",
            """
            package p7
            class Sub2 : MySealed()
            """.trimIndent(),
        )
        assertTrue(build().output.contains(LOADED_PROVIDERS))
        assertEquals(
            """
            nested:p7.Outer.Inner:a,b
            sealed:p7.Sub1,p7.Sub2
            enum:ONE
            traversed:p8.Target:x
            top:tag=v1,type=kotlin.Int
            """.trimIndent() + "\n",
            detailsLog.readText(),
        )

        // Library enum entry change.
        writeInL4(
            "p7/MyEnum.kt",
            """
            package p7
            enum class MyEnum { ONE, TWO }
            """.trimIndent(),
        )
        assertTrue(build().output.contains(LOADED_PROVIDERS))
        assertEquals(
            """
            nested:p7.Outer.Inner:a,b
            sealed:p7.Sub1,p7.Sub2
            enum:ONE,TWO
            traversed:p8.Target:x
            top:tag=v1,type=kotlin.Int
            """.trimIndent() + "\n",
            detailsLog.readText(),
        )

        // Traversed library type change (p8.Target reached via p7.Holder.target, not getClassDeclarationByName).
        writeInL4(
            "p8/Target.kt",
            """
            package p8
            class Target {
                val x: Int = 1
                val y: String = ""
            }
            """.trimIndent(),
        )
        assertTrue(build().output.contains(LOADED_PROVIDERS))
        assertEquals(
            """
            nested:p7.Outer.Inner:a,b
            sealed:p7.Sub1,p7.Sub2
            enum:ONE,TWO
            traversed:p8.Target:x,y
            top:tag=v1,type=kotlin.Int
            """.trimIndent() + "\n",
            detailsLog.readText(),
        )

        // Top-level const val change used in an annotation.
        writeInL4(
            "p8/TopHelpers.kt",
            """
            package p8
            const val TAG = "v2"
            fun makeValue(): Int = 1
            """.trimIndent(),
        )
        assertTrue(build().output.contains(LOADED_PROVIDERS))
        assertEquals(
            """
            nested:p7.Outer.Inner:a,b
            sealed:p7.Sub1,p7.Sub2
            enum:ONE,TWO
            traversed:p8.Target:x,y
            top:tag=v2,type=kotlin.Int
            """.trimIndent() + "\n",
            detailsLog.readText(),
        )

        // Top-level function return type change.
        writeInL4(
            "p8/TopHelpers.kt",
            """
            package p8
            const val TAG = "v2"
            fun makeValue(): String = ""
            """.trimIndent(),
        )
        assertTrue(build().output.contains(LOADED_PROVIDERS))
        assertEquals(
            """
            nested:p7.Outer.Inner:a,b
            sealed:p7.Sub1,p7.Sub2
            enum:ONE,TWO
            traversed:p8.Target:x,y
            top:tag=v2,type=kotlin.String
            """.trimIndent() + "\n",
            detailsLog.readText(),
        )

        // Unrelated classpath change still exits early afterward.
        addToClasspath("p5", "Unrelated2")
        build().let { result ->
            assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
            assertFalse(result.output.contains(LOADED_PROVIDERS))
        }
    }

    @Test
    fun `typealias metadata-only edit is ignored by KAPT snapshot while facade removal invalidates`() {
        writeInL4(
            "p8/Aliases.kt",
            """
            package p8
            typealias MyAlias = String
            """.trimIndent(),
        )
        File(project.root, "workload/src/main/kotlin/p1/UseAlias.kt").writeText(
            """
            package p1
            class UseAlias {
                val aliasProp: p8.MyAlias? = null
            }
            """.trimIndent()
        )

        build()
        assertEquals("alias:p8.MyAlias=kotlin.String\n", detailsLog.readText())

        // Known KAPT limitation: ClassAbiExtractor strips @kotlin.Metadata, so editing an existing typealias target
        // alone does not change the classpath structure hash and Gradle treats the task as UP-TO-DATE.
        writeInL4(
            "p8/Aliases.kt",
            """
            package p8
            typealias MyAlias = Int
            """.trimIndent(),
        )
        build().let { result ->
            assertEquals(TaskOutcome.UP_TO_DATE, result.task(":workload:kspKotlin")?.outcome)
        }

        // Removing the facade class IS visible in KAPT's snapshot and invalidates the aggregating output.
        assertTrue(File(project.root, "l4/src/main/kotlin/p8/Aliases.kt").delete())
        val afterRemove = build()
        assertEquals(TaskOutcome.SUCCESS, afterRemove.task(":workload:kspKotlin")?.outcome)
        assertTrue(afterRemove.output.contains(LOADED_PROVIDERS))
    }

    private fun build(): BuildResult =
        GradleRunner.create().withProjectDir(project.root).withArguments("--info", ":workload:kspKotlin").build()

    /** l4 is on the classpath of workload. */
    private fun classInL4(packageName: String, className: String) =
        File(project.root, "l4/src/main/kotlin/$packageName/$className.kt")

    private fun writeInL4(relativePath: String, content: String) {
        File(project.root, "l4/src/main/kotlin/$relativePath").apply { parentFile.mkdirs() }.writeText(content)
    }

    private fun addToClasspath(packageName: String, className: String) {
        classInL4(packageName, className).apply { parentFile.mkdirs() }
            .writeText("package $packageName\n\nclass $className\n")
    }

    private fun removeFromClasspath(packageName: String, className: String) {
        assertTrue(classInL4(packageName, className).delete())
    }

    companion object {
        private const val LOADED_PROVIDERS = "i: [ksp] loaded provider(s): [TestProcessorProvider]"

        @JvmStatic
        @Parameterized.Parameters(name = "experimentalPsiResolution={0}")
        fun data(): Collection<Boolean> = listOf(true, false)
    }
}
