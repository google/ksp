/*
 * Copyright 2020 Google LLC
 * Copyright 2010-2020 JetBrains s.r.o. and Kotlin Programming Language contributors.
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
package com.google.devtools.ksp.gradle

import com.google.common.truth.Truth.assertThat
import com.google.devtools.ksp.gradle.processor.TestSymbolProcessorProvider
import com.google.devtools.ksp.gradle.testing.DependencyDeclaration.Companion.artifact
import com.google.devtools.ksp.gradle.testing.DependencyDeclaration.Companion.module
import com.google.devtools.ksp.gradle.testing.KspIntegrationTestRule
import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.symbol.KSAnnotated
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class GradleCompilationTest(isExperimentalPsiResolution: Boolean) {

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "experimentalPsiResolution={0}")
        fun params() = listOf(arrayOf(true), arrayOf(false))
    }

    @Rule
    @JvmField
    val tmpDir = TemporaryFolder()

    @Rule
    @JvmField
    val testRule = KspIntegrationTestRule(tmpDir, isExperimentalPsiResolution)

    @Test
    fun errorMessageFailsCompilation() {
        testRule.setupAppAsJvmApp()
        testRule.appModule.dependencies.add(
            module(configuration = "ksp", testRule.processorModule)
        )
        testRule.appModule.addSource(
            "Foo.kt",
            """
            class Foo {
            }
            """.trimIndent()
        )
        class ErrorReporting(private val logger: KSPLogger) : SymbolProcessor {
            override fun process(resolver: Resolver): List<KSAnnotated> {
                logger.error("my processor failure")
                return emptyList()
            }
        }

        class Provider : TestSymbolProcessorProvider({ env -> ErrorReporting(env.logger) })

        testRule.addProvider(Provider::class)
        val failure = testRule.runner()
            .withArguments("app:assemble")
            .buildAndFail()
        assertThat(failure.output).contains("my processor failure")
    }

    @Test
    fun missingTypeReportedOnFailure() {
        testRule.setupAppAsJvmApp()
        testRule.appModule.dependencies.add(
            module(configuration = "ksp", testRule.processorModule)
        )
        testRule.appModule.addSource(
            "TestFailure.kt",
            """
            package com.example

            class TestFailure {
                val field: UnresolvedClass = UnresolvedClass()
            }
            """.trimIndent()
        )
        class ErrorReporting(private val logger: KSPLogger) : SymbolProcessor {
            override fun process(resolver: Resolver): List<KSAnnotated> {
                logger.error("Fatal KSP processor error!")
                return emptyList()
            }
        }

        class Provider : TestSymbolProcessorProvider({ env -> ErrorReporting(env.logger) })

        testRule.addProvider(Provider::class)
        val failure = testRule.runner()
            .withArguments("app:assemble")
            .buildAndFail()
        assertThat(failure.output).contains("Fatal KSP processor error!")
        assertThat(failure.output).contains("TestFailure.kt:4: Unresolved reference \'UnresolvedClass\'")
    }

    @Test
    fun onlyLastRoundFilesAreCheckedOnFailure() {
        testRule.setupAppAsJvmApp()
        testRule.appModule.dependencies.add(
            module(configuration = "ksp", testRule.processorModule)
        )
        testRule.appModule.addSource(
            "Round0File.kt",
            """
            package com.example

            class Round0File {
                val round0Field: UnresolvedInRound0 = UnresolvedInRound0()
            }
            """.trimIndent()
        )
        class MultiRoundProcessor(
            private val codeGenerator: CodeGenerator,
            private val logger: KSPLogger,
        ) : SymbolProcessor {
            private var round = 0

            override fun process(resolver: Resolver): List<KSAnnotated> {
                if (round == 0) {
                    round++
                    codeGenerator.createNewFile(
                        Dependencies.ALL_FILES,
                        "com.example",
                        "GeneratedInRound0"
                    ).use { stream ->
                        stream.writer(Charsets.UTF_8).use {
                            it.write(
                                """
                                package com.example

                                class GeneratedInRound0 {
                                    val round1Field: UnresolvedInRound1 = UnresolvedInRound1()
                                }
                                """.trimIndent()
                            )
                        }
                    }
                } else {
                    logger.error("Fatal KSP processor error in round 1!")
                }
                return emptyList()
            }
        }

        class Provider : TestSymbolProcessorProvider({ env ->
            MultiRoundProcessor(env.codeGenerator, env.logger)
        })

        testRule.addProvider(Provider::class)
        val failure = testRule.runner()
            .withArguments("app:assemble")
            .buildAndFail()

        assertThat(failure.output).contains("Fatal KSP processor error in round 1!")
        assertThat(failure.output).contains("GeneratedInRound0.kt:4: Unresolved reference 'UnresolvedInRound1'.")
        assertThat(failure.output).doesNotContain("UnresolvedInRound0")
    }

    @Test
    fun missingTypeInJavaSourceReportedOnFailure() {
        testRule.setupAppAsJvmApp()
        testRule.appModule.dependencies.add(
            module(configuration = "ksp", testRule.processorModule)
        )
        testRule.appModule.addSource(
            "JavaTestFailure.java",
            """
            package com.example;

            public class JavaTestFailure {
                private final UnresolvedClass field = new UnresolvedClass();
            }
            """.trimIndent()
        )
        // Java sources resolve Kotlin declarations through light classes, they must not be
        // reported as unresolved.
        testRule.appModule.addSource(
            "KotlinType.kt",
            """
            package com.example

            class KotlinType
            """.trimIndent()
        )
        testRule.appModule.addSource(
            "JavaUsingKotlin.java",
            """
            package com.example;

            public class JavaUsingKotlin {
                private final KotlinType field = new KotlinType();
            }
            """.trimIndent()
        )
        class ErrorReporting(private val logger: KSPLogger) : SymbolProcessor {
            override fun process(resolver: Resolver): List<KSAnnotated> {
                logger.error("Fatal KSP processor error!")
                return emptyList()
            }
        }

        class Provider : TestSymbolProcessorProvider({ env -> ErrorReporting(env.logger) })

        testRule.addProvider(Provider::class)
        val failure = testRule.runner()
            .withArguments("app:assemble")
            .buildAndFail()

        assertThat(failure.output).contains("Fatal KSP processor error!")
        assertThat(failure.output).contains("e: [ksp] JavaTestFailure.java:4: Unresolved reference 'UnresolvedClass'")
        assertThat(failure.output).doesNotContain("KotlinType")
    }

    @Test
    fun applicationCanAccessGeneratedCode_multiplatform_withConfigCache() {
        testRule.setupAppAsMultiplatformApp(
            """
                kotlin {
                    jvm { }
                    js(IR) { browser() }
                    linuxX64 {}
                    macosArm64 {}
                    androidTarget()
                }
            """.trimIndent()
        )
        val kspConfigs =
            """configurations.matching { 
                |it.name.startsWith("ksp") && it.name != "ksp" && !it.name.endsWith("ProcessorClasspath") 
                |}""".trimMargin()
        testRule.appModule.buildFileAdditions.add(
            """
                $kspConfigs.all {
                    // Make sure ksp configs are not empty.
                    project.dependencies.add(name, project(":${testRule.processorModule.name}"))
                }
            """.trimIndent()
        )

        class MyProcessor(private val codeGenerator: CodeGenerator) : SymbolProcessor {
            var count = 0
            override fun process(resolver: Resolver): List<KSAnnotated> {
                /**
                 * The source file accessing the generated code is added later to be able to test the configuration
                 * cache and the workaround for https://youtrack.jetbrains.com/issue/KT-61657.
                 */
                val needToGenerate = resolver.getAllFiles().any { it.fileName == "Foo.kt" }
                if (count == 0 && needToGenerate) {
                    codeGenerator.createNewFile(Dependencies.ALL_FILES, "", "Generated").use {
                        it.writer(Charsets.UTF_8).use {
                            it.write("class ToBeGenerated")
                        }
                    }
                    count += 1
                }
                return emptyList()
            }
        }

        class Provider : TestSymbolProcessorProvider({ env -> MyProcessor(env.codeGenerator) })

        testRule.addProvider(Provider::class)

        val compileArgs = listOf(
            "app:compileKotlinLinuxX64", "--configuration-cache", "--configuration-cache-problems=fail"
        )
        val runner = testRule.runner()
        // compile, no sources, nothing will run
        runner
            .withArguments(compileArgs)
            .forwardOutput()
            .build()
        // add a file that needs access to the generated file
        testRule.appModule.addMultiplatformSource(
            "linuxX64Main", "Foo.kt",
            """
            class Foo {
                val x = ToBeGenerated()
            }
            """.trimIndent()
        )
        // now compile again
        runner
            .withArguments(compileArgs)
            .forwardOutput()
            .build()
    }

    @Test
    fun applicationCanAccessGeneratedCode() {
        testRule.setupAppAsJvmApp()
        testRule.appModule.dependencies.add(
            module(configuration = "ksp", testRule.processorModule)
        )
        testRule.appModule.addSource(
            "Foo.kt",
            """
            class Foo {
                val x = ToBeGenerated()
            }
            """.trimIndent()
        )
        testRule.appModule.addSource(
            "JavaSrc.java",
            """
            class JavaSrc {
                ToBeGenerated x;
            }
            """.trimIndent()
        )
        class MyProcessor(private val codeGenerator: CodeGenerator) : SymbolProcessor {
            var count = 0
            override fun process(resolver: Resolver): List<KSAnnotated> {
                if (count == 0) {
                    codeGenerator.createNewFile(Dependencies.ALL_FILES, "", "Generated").use {
                        it.writer(Charsets.UTF_8).use {
                            it.write("class ToBeGenerated")
                        }
                    }
                    count += 1
                }
                return emptyList()
            }
        }

        class Provider : TestSymbolProcessorProvider({ env -> MyProcessor(env.codeGenerator) })

        testRule.addProvider(Provider::class)

        testRule.runner()
            .withArguments("app:assemble")
            .forwardOutput()
            .build()
    }

    @Test
    fun testCommandLineArgumentProvider() {
        // FIXME
        Assume.assumeFalse(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        testRule.setupAppAsAndroidApp()
        testRule.appModule.addSource("Foo.kt", "class Foo")
        testRule.appModule.addSource(
            "Entity.kt",
            """
            import androidx.room.Entity
            import androidx.room.PrimaryKey
            import androidx.room.ColumnInfo

            @Entity
            data class User(
                @PrimaryKey val uid: Int,
                @ColumnInfo(name = "first_name") val firstName: String?,
                @ColumnInfo(name = "last_name") val lastName: String?
            )
            """.trimIndent()
        )
        testRule.appModule.addSource(
            "UserDao.kt",
            """
            import androidx.room.Dao
            import androidx.room.Query

            @Dao
            interface UserDao {
                @Query("SELECT * FROM User")
                fun getAll(): List<User>
            }
            """.trimIndent()
        )
        testRule.appModule.addSource(
            "Database.kt",
            """
            import androidx.room.Database
            import androidx.room.RoomDatabase

            @Database(entities = [User::class], version = 1)
            abstract class Database : RoomDatabase() {
                abstract fun userDao(): UserDao
            }
            """.trimIndent()
        )
        testRule.appModule.dependencies.addAll(
            listOf(
                artifact(configuration = "ksp", "androidx.room:room-compiler:2.6.1"),
                artifact(configuration = "implementation", "androidx.room:room-runtime:2.6.1")
            )
        )
        testRule.appModule.buildFileAdditions.add(
            """
                ksp {
                    arg(Provider(project.layout.projectDirectory.dir("schemas").asFile))
                }
                class Provider(roomOutputDir: File) : CommandLineArgumentProvider {

                    @OutputDirectory
                    val outputDir = roomOutputDir

                    override fun asArguments(): Iterable<String> {
                        return listOf(
                            "room.schemaLocation=${'$'}{outputDir.path}",
                            "room.generateKotlin=true"
                        )
                    }
                }
                tasks.withType<com.google.devtools.ksp.gradle.KspAATask>().configureEach {
                    doFirst {
                        kspConfig.processorOptions.get().forEach { (key, value) ->
                            println("apoption=${'$'}key=${'$'}value")
                        }
                    }
                }

            """.trimIndent()
        )
        val result = testRule.runner().withArguments(":app:assembleDebug").build()
        val pattern1 = Regex.escape("apoption=room.schemaLocation=")
        val pattern2 = Regex.escape("${testRule.appModule.moduleRoot}/schemas")
        assertThat(result.output).containsMatch("$pattern1\\S*$pattern2")
        assertThat(result.output).contains("apoption=room.generateKotlin=true")
        val schemasFolder = testRule.appModule.moduleRoot.resolve("schemas")
        assertThat(result.task(":app:kspDebugKotlin")!!.outcome).isEquivalentAccordingToCompareTo(TaskOutcome.SUCCESS)
        assertThat(schemasFolder.exists()).isTrue()
        assertThat(schemasFolder.resolve("Database/1.json").exists()).isTrue()
    }

    @Test
    fun invalidArguments() {
        testRule.setupAppAsJvmApp()
        testRule.appModule.addSource("Foo.kt", "class Foo")
        testRule.appModule.buildFileAdditions.add(
            """
            ksp {
                arg(Provider())
            }
            class Provider() : CommandLineArgumentProvider {
                override fun asArguments(): Iterable<String> {
                    return listOf(
                        "invalid"
                    )
                }
            }
            """.trimIndent()
        )
        testRule.appModule.dependencies.addAll(
            listOf(
                artifact(configuration = "ksp", "androidx.room:room-compiler:2.4.2")
            )
        )

        val result = testRule.runner().withArguments(":app:assemble").buildAndFail()
        assertThat(result.output).contains("Processor arguments not in the format \\S+=\\S+: invalid")
    }

    @Test
    fun commandLineArgumentIsIncludedInApoptionsWhenAddedInKspTask() {
        Assume.assumeFalse(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        testRule.setupAppAsAndroidApp()
        testRule.appModule.dependencies.addAll(
            listOf(
                artifact(configuration = "ksp", "androidx.room:room-compiler:2.4.2")
            )
        )
        testRule.appModule.buildFileAdditions.add(
            """
                 class Provider(roomOutputDir: File) : CommandLineArgumentProvider {

                     @OutputDirectory
                     val outputDir = roomOutputDir

                     override fun asArguments(): Iterable<String> {
                         return listOf(
                             "room.schemaLocation=${'$'}{outputDir.path}"
                         )
                     }
                 }
                 afterEvaluate {
                   tasks.withType<com.google.devtools.ksp.gradle.KspAATask>().configureEach {
                     val destination = project.layout.projectDirectory.dir("schemas-${'$'}{this.name}")
                     commandLineArgumentProviders.add(Provider(destination.asFile))

                     kspConfig.processorOptions.get().forEach { (key, value) ->
                         println("apoption=${'$'}key=${'$'}value")
                     }
                     commandLineArgumentProviders.get().forEach { commandLine ->
                       println("commandLine=${'$'}{commandLine.asArguments()}")
                     }
                   }
                 }
            """.trimIndent()
        )
        val result = testRule.runner().withArguments(":app:assembleDebug").build()
        val pattern1 = Regex.escape("apoption=room.schemaLocation=")
        val pattern2 = Regex.escape(testRule.appModule.moduleRoot.resolve("schemas-kspDebugKotlin").path)
        val pattern3 = Regex.escape("commandLine=[")
        assertThat(result.output).containsMatch("$pattern1\\S*$pattern2")
        assertThat(result.output).containsMatch("$pattern3\\S*$pattern2")
    }

    @Test
    fun kspLibrariesHaveNoGenerated() {
        testRule.setupAppAsJvmApp()
        testRule.appModule.addSource("Foo.kt", "class Foo")
        testRule.appModule.buildFileAdditions.add(
            """
                 afterEvaluate {
                   tasks.withType<com.google.devtools.ksp.gradle.KspAATask>().configureEach {
                     kspConfig.libraries.files.forEach {
                       println("HAS LIBRARY: ${'$'}{it.path}")
                     }
                   }
                 }
            """.trimIndent()
        )

        testRule.appModule.dependencies.add(
            module(configuration = "ksp", testRule.processorModule)
        )

        class DummyProcessor : SymbolProcessor {
            override fun process(resolver: Resolver): List<KSAnnotated> = emptyList()
        }

        class Provider : TestSymbolProcessorProvider({ DummyProcessor() })

        testRule.addProvider(Provider::class)

        val result = testRule.runner().withArguments(":app:assemble").build()
        assertThat(result.output).contains("HAS LIBRARY: ")
        assertThat(result.output).doesNotContain("app/build/generated/ksp/main/classes")
    }

    /**
     * Regression test for b/362279380
     */
    @Test
    fun androidGradlePluginBuiltInKotlin() {
        testRule.setupAppAsAndroidApp(enableAgpBuiltInKotlinSupport = true)
        testRule.appModule.dependencies.addAll(
            listOf(
                artifact(configuration = "ksp", "androidx.room:room-compiler:2.4.2"),
                artifact(configuration = "kspTest", "androidx.room:room-compiler:2.4.2")
            )
        )
        testRule.runner().withArguments(":app:assembleDebug", "--stacktrace").build()
    }

    /**
     * Regression test for https://github.com/google/ksp/issues/2174
     */
    @Test
    fun androidGradlePluginBuiltInKotlinWithKspAppliedFirst() {
        testRule.setupAppAsAndroidApp(applyKspPluginFirst = true)
        // Enable AGP's built-in Kotlin support for test fixtures
        testRule.runner()
            .withArguments("tasks", "-Pandroid.experimental.enableTestFixturesKotlinSupport=true")
            .build()
    }

    /**
     * Regression test for https://github.com/google/ksp/issues/3046
     */
    @Test
    fun testStaleOutputCleanupWhenProcessorRemoved() {
        testRule.setupAppAsJvmApp()
        val processorDep = module(configuration = "ksp", testRule.processorModule)
        testRule.appModule.dependencies.add(processorDep)
        testRule.appModule.addSource(
            "Foo.kt",
            """
            class Foo {
                val x = ToBeGenerated()
            }
            """.trimIndent()
        )
        class MyProcessor(private val codeGenerator: CodeGenerator) : SymbolProcessor {
            var count = 0
            override fun process(resolver: Resolver): List<KSAnnotated> {
                if (count == 0) {
                    codeGenerator.createNewFile(Dependencies.ALL_FILES, "", "Generated").use {
                        it.writer(Charsets.UTF_8).use {
                            it.write("class ToBeGenerated")
                        }
                    }
                    count += 1
                }
                return emptyList()
            }
        }

        class Provider : TestSymbolProcessorProvider({ env -> MyProcessor(env.codeGenerator) })

        testRule.addProvider(Provider::class)

        testRule.runner().withArguments("app:assemble").build()

        val generatedFile = testRule.appModule.moduleRoot.resolve("build/generated/ksp/main/kotlin/Generated.kt")
        assertThat(generatedFile.exists()).isTrue()

        // Remove KSP dependency and update source so it compiles without generated code
        testRule.appModule.dependencies.remove(processorDep)
        testRule.appModule.addSource("Foo.kt", "class Foo")

        // Run an incremental build without clean and verify stale output directory is cleaned up
        testRule.runner().withArguments("app:assemble").build()

        assertThat(generatedFile.exists()).isFalse()
    }

    /**
     * Regression test for https://github.com/google/ksp/issues/3050
     */
    @Test
    fun testKspDebugAndroidTestKotlinExecution() {
        testRule.setupAndroidLibraryModule(enableAgpBuiltInKotlinSupport = true)
        testRule.appModule.buildFileAdditions.add(
            """
            configurations.matching { it.name == "kspAndroidTestDebug" }.all {
                project.dependencies.add(name, project(":processor"))
            }
            """.trimIndent()
        )
        testRule.appModule.addAndroidTestSource(
            "FooTest.kt",
            """
            class FooTest {
                val x = ToBeGenerated()
            }
            """.trimIndent()
        )
        class MyProcessor(private val codeGenerator: CodeGenerator) : SymbolProcessor {
            var processed = false
            override fun process(resolver: Resolver): List<KSAnnotated> {
                if (!processed) {
                    codeGenerator.createNewFile(Dependencies.ALL_FILES, "", "Generated").use {
                        it.writer(Charsets.UTF_8).use {
                            it.write("class ToBeGenerated")
                        }
                    }
                    processed = true
                }
                return emptyList()
            }
        }

        class Provider : TestSymbolProcessorProvider({ env -> MyProcessor(env.codeGenerator) })

        testRule.addProvider(Provider::class)

        val result = testRule.runner().withArguments(":app:kspDebugAndroidTestKotlin", "--info").build()
        val task = result.task(":app:kspDebugAndroidTestKotlin")
        require(task != null)
        require(task.outcome == TaskOutcome.SUCCESS)

        val generatedFile = testRule.appModule.moduleRoot.resolve("build/generated/ksp/debugAndroidTest/kotlin/Generated.kt")
        assertThat(generatedFile.exists()).isTrue()
    }

    private fun verifyCompileLibrariesTaskDependency(
        compileTaskName: String,
        kspTaskName: String,
        assembleTaskName: String,
        setup: () -> Unit,
    ) {
        setup()
        testRule.appModule.dependencies.add(module(configuration = "ksp", testRule.processorModule))
        testRule.appModule.addSource(
            "Sample.kt",
            """
            package com.example.lib

            class Sample {
                fun greet(name: String): String = "Hello, ${'$'}name"
            }
            """.trimIndent()
        )
        class NoOpProcessor : SymbolProcessor {
            override fun process(resolver: Resolver): List<KSAnnotated> = emptyList()
        }
        class Provider : TestSymbolProcessorProvider({ NoOpProcessor() })
        testRule.addProvider(Provider::class)
        testRule.appModule.buildFileAdditions.add(
            """
            abstract class ReadLibraries : DefaultTask() {
                @get:Classpath
                abstract val libraries: ConfigurableFileCollection

                @TaskAction
                fun read() = logger.lifecycle("entries=${'$'}{libraries.files.size}")
            }

            tasks.register<ReadLibraries>("readKotlinLibraries") {
                libraries.from(
                    tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>("$compileTaskName")
                        .flatMap { it.libraries.elements }
                )
            }
            """.trimIndent()
        )

        val args = listOf(
            ":app:$assembleTaskName",
            ":app:readKotlinLibraries",
            "--configuration-cache",
            "--configuration-cache-problems=fail",
            "--stacktrace",
        )
        val firstResult = testRule.runner().withArguments(args).build()
        assertThat(firstResult.task(":app:$kspTaskName")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
        assertThat(firstResult.task(":app:readKotlinLibraries")?.outcome).isEqualTo(TaskOutcome.SUCCESS)

        // On a cold runner AGP can download compileSdk during the first build, which invalidates
        // the initial cache entry once; retry once so we still assert actual cache reuse.
        var secondResult = testRule.runner().withArguments(args).build()
        if (!secondResult.output.contains("Configuration cache entry reused")) {
            secondResult = testRule.runner().withArguments(args).build()
        }
        assertThat(secondResult.output).contains("Configuration cache entry reused")
        assertThat(secondResult.task(":app:readKotlinLibraries")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
    }

    @Test
    fun testCompileLibrariesTaskDependencyAndroidBuiltIn() {
        verifyCompileLibrariesTaskDependency(
            compileTaskName = "compileDebugKotlin",
            kspTaskName = "kspDebugKotlin",
            assembleTaskName = "assembleDebug",
        ) {
            testRule.setupAndroidLibraryModule(enableAgpBuiltInKotlinSupport = true)
        }
    }

    @Test
    fun testCompileLibrariesTaskDependencyAndroidLegacy() {
        verifyCompileLibrariesTaskDependency(
            compileTaskName = "compileDebugKotlin",
            kspTaskName = "kspDebugKotlin",
            assembleTaskName = "assembleDebug",
        ) {
            testRule.setupAndroidLibraryModule(enableAgpBuiltInKotlinSupport = false)
        }
    }

    @Test
    fun testCompileLibrariesTaskDependencyJvm() {
        verifyCompileLibrariesTaskDependency(
            compileTaskName = "compileKotlin",
            kspTaskName = "kspKotlin",
            assembleTaskName = "assemble",
        ) {
            testRule.setupAppAsJvmApp()
        }
    }

    @Test
    fun outOfMemoryLogsProcessorCacheHintOnlyWhenEnabled() {
        testRule.setupAppAsJvmApp()
        testRule.appModule.dependencies.add(
            module(configuration = "ksp", testRule.processorModule)
        )
        testRule.appModule.addSource("Foo.kt", "class Foo\n")

        class OomProcessor : SymbolProcessor {
            override fun process(resolver: Resolver): List<KSAnnotated> {
                throw OutOfMemoryError("simulated heap exhaustion")
            }
        }

        class Provider : TestSymbolProcessorProvider({ OomProcessor() })

        testRule.addProvider(Provider::class)

        val oomHint = "KSP ran out of memory while processor classloader caching is enabled."

        val defaultFailure = testRule.runner()
            .withArguments("app:assemble")
            .buildAndFail()
        assertThat(defaultFailure.output).contains(oomHint)
        assertThat(defaultFailure.output).contains("-Pksp.classloader.cache.processors=false")

        val disabledFailure = testRule.runner()
            .withArguments("app:assemble", "-Pksp.classloader.cache.processors=false")
            .buildAndFail()
        assertThat(disabledFailure.output).doesNotContain(oomHint)
    }
}

