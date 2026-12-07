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

    // No source uses MyTopProp1, and the processor doesn't look at it.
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
        // Type changes reach KSP, since such changes apply to the AST. The aggregating outputs are only reprocessed if
        // a processor looked at the changed class.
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
    }

    @Test
    fun testUsedTopLevelFunctionAndConstChanges() {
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

        // Unused MyTopProp1 still exits early.
        File(project.root, "l1/src/main/kotlin/p1/TopProp1.kt").writeText("package p1\n\nval MyTopProp1: Boolean = true")
        gradleRunner.withArguments("assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
            val dirties = result.output.lines().filter { it.startsWith("w: [ksp]") }.toSet()
            Assert.assertEquals(emptySet<String>(), dirties)
        }

        // Changing MyTopFunc1's return type must reprocess K4.kt (and aggregating outputs).
        File(project.root, "l1/src/main/kotlin/p1/TopFunc1.kt").writeText("package p1\n\nfun MyTopFunc1(): String = \"\"")
        gradleRunner.withArguments("assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
            val dirties = result.output.lines().filter { it.startsWith("w: [ksp]") }.toSet()
            Assert.assertTrue("Expected K4.kt to be reprocessed, got: $dirties", "w: [ksp] p1/K4.kt" in dirties)
        }

        // Changing MyTopConst1's value must reprocess K4.kt (and aggregating outputs).
        topConst.writeText("package p1\n\nconst val MyTopConst1 = \"v2\"\n")
        gradleRunner.withArguments("assemble").build().let { result ->
            Assert.assertEquals(TaskOutcome.SUCCESS, result.task(":workload:kspKotlin")?.outcome)
            val dirties = result.output.lines().filter { it.startsWith("w: [ksp]") }.toSet()
            Assert.assertTrue("Expected K4.kt to be reprocessed, got: $dirties", "w: [ksp] p1/K4.kt" in dirties)
        }
    }
}
