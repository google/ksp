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

@RunWith(Parameterized::class)
class IncrementalEmptyCPIT(experimentalPsiResolution: Boolean) {
    @Rule
    @JvmField
    val project: TemporaryTestProject =
        TemporaryTestProject(
            "incremental-classpath2",
            "incremental-classpath",
            experimentalPsiResolution = experimentalPsiResolution
        )

    companion object {
        @JvmStatic
        @Parameterized.Parameters
        fun data(): Collection<Boolean> = listOf(true, false)
    }

    // Neither the sources nor the processor use MyTopProp1.
    private val prop2Dirty = listOf(
        "l1/src/main/kotlin/p1/TopProp1.kt" to emptySet<String>(),
    )

    @Test
    fun testTrivialChanges() {
        // Trivial (non-AST) changes should not result in re-processing.
        val gradleRunner = GradleRunner.create().withProjectDir(project.root)

        gradleRunner.withArguments("clean", "assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:assemble")?.outcome)
        }

        prop2Dirty.forEach { (src, _) ->
            File(project.root, src).appendText("\n\n")
            gradleRunner.withArguments("assemble").build().let { result ->
                Assert.assertEquals(TaskOutcome.UP_TO_DATE, result.task(":workload:kspKotlin")?.outcome)
            }
        }
    }

    @Test
    fun testValueChanges() {
        // Value changes should not result in re-processing, since values are not part of the AST.
        val gradleRunner = GradleRunner.create().withProjectDir(project.root)

        gradleRunner.withArguments("clean", "assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:assemble")?.outcome)
        }

        prop2Dirty.forEach { (src, _) ->
            File(project.root, src).writeText("package p1\n\nval MyTopProp1: Int = 1")
            gradleRunner.withArguments("assemble").build().let { result ->
                Assert.assertEquals(TaskOutcome.UP_TO_DATE, result.task(":workload:kspKotlin")?.outcome)
            }
        }
    }

    @Test
    fun testTypeChanges() {
        // Type changes should result in re-processing of aggregating outputs if the changed class was looked at.
        val gradleRunner = GradleRunner.create().withProjectDir(project.root)

        gradleRunner.withArguments("clean", "assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:assemble")?.outcome)
        }

        prop2Dirty.forEach { (src, expectedDirties) ->
            File(project.root, src).writeText("package p1\n\nval MyTopProp1: Boolean = true")
            gradleRunner.withArguments("assemble").build().let { result ->
                Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
                val dirties = result.output.lines().filter { it.startsWith("w: [ksp]") }.toSet()
                Assert.assertEquals(expectedDirties, dirties)
            }
        }

        // K1.kt uses L1. All aggregating outputs are re-processed, not only the one from K1.kt.
        File(project.root, "l1/src/main/kotlin/p1/L1.kt").appendText("\n\nopen class L1Sibling\n")
        gradleRunner.withArguments("assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
            Assert.assertEquals(emptyList<String>(), result.output.lines().filter { it.startsWith("w: [ksp]") })
        }
        File(project.root, "l1/src/main/kotlin/p1/L1.kt").writeText("package p1\n\nopen class L1 {\n    val v = 1\n}\n")
        gradleRunner.withArguments("assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
            val dirties = result.output.lines().filter { it.startsWith("w: [ksp]") }.toSet()
            Assert.assertEquals(setOf("w: [ksp] p1/K1.kt", "w: [ksp] p1/K2.kt", "w: [ksp] p1/K3.kt"), dirties)
        }
    }
}
