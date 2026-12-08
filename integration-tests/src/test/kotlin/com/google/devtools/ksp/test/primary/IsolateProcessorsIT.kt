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
import org.gradle.testkit.runner.GradleRunner
import org.junit.Assert
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

class IsolateProcessorsIT {
    @Rule
    @JvmField
    val project = TemporaryTestProject("isolate-processors", "test-processor", experimentalPsiResolution = false)

    @Before
    fun useNewerGuavaThanKsp() {
        File(project.root, "test-processor/build.gradle.kts")
            .appendText("\ndependencies { implementation(\"com.google.guava:guava:33.4.0-jre\") }\n")
    }

    private fun kspOutput(vararg args: String): String =
        GradleRunner.create().withProjectDir(project.root).withArguments(":workload:kspKotlin", *args).build().output

    @Test
    fun processorsSeeKspImplementationByDefault() {
        val output = kspOutput()
        Assert.assertTrue(output.contains("KSPLoader visible: true"))
        val warning = "test-processor-1.0-SNAPSHOT.jar uses com.google.devtools.ksp.impl.KSPLoader"
        Assert.assertTrue(output.contains(warning))
        Assert.assertTrue(output.contains("set ksp.classloader.isolateProcessors=true to try it now."))
    }

    @Test
    fun wellBehavedProcessorsAreNotWarned() {
        File(project.root, "workload/build.gradle.kts").appendText("\nksp { arg(\"probeKsp\", \"false\") }\n")
        val output = kspOutput()
        Assert.assertTrue(output.contains("Resolved: Foo"))
        Assert.assertFalse(output.contains("not part of the KSP API"))
    }

    @Test
    fun isolatedProcessorsDoNotSeeKspImplementation() {
        val output = kspOutput("-Pksp.classloader.isolateProcessors=true")
        Assert.assertTrue(output.contains("KSPLoader visible: false"))
        Assert.assertTrue(output.contains("Resolved: Foo"))
        Assert.assertFalse(output.contains("not part of the KSP API"))
    }
}
