/*
 * Copyright 2023 Google LLC
 * Copyright 2010-2023 JetBrains s.r.o. and Kotlin Programming Language contributors.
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

import com.android.build.api.variant.AndroidComponentsExtension
import com.google.devtools.ksp.gradle.utils.allKotlinSourceSetsObservable
import com.google.devtools.ksp.gradle.utils.canUseGeneratedKotlinApi
import com.google.devtools.ksp.gradle.utils.enableProjectIsolationCompatibleCodepath
import com.google.devtools.ksp.gradle.utils.isAgpBuiltInKotlinUsed
import com.google.devtools.ksp.gradle.utils.isLegacyKaptPluginApplied
import com.google.devtools.ksp.gradle.utils.kotlinSourceSetsObservable
import com.google.devtools.ksp.impl.KotlinSymbolProcessing
import com.google.devtools.ksp.processing.ExitCode
import com.google.devtools.ksp.processing.KSPCommonConfig
import com.google.devtools.ksp.processing.KSPConfig
import com.google.devtools.ksp.processing.KSPJsConfig
import com.google.devtools.ksp.processing.KSPJvmConfig
import com.google.devtools.ksp.processing.KSPNativeConfig
import com.google.devtools.ksp.processing.KspGradleLogger
import org.gradle.api.DefaultTask
import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.Usage
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileCollection
import org.gradle.api.logging.LogLevel
import org.gradle.api.logging.Logging
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.SetProperty
import org.gradle.api.services.ServiceReference
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.IgnoreEmptyDirectories
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.LocalState
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.SkipWhenEmpty
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.TaskProvider
import org.gradle.process.CommandLineArgumentProvider
import org.gradle.work.ChangeType
import org.gradle.work.Incremental
import org.gradle.work.InputChanges
import org.gradle.work.NormalizeLineEndings
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters
import org.gradle.workers.WorkerExecutor
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmCompilerOptions
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.getKotlinPluginVersion
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinCommonCompilation
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinJvmAndroidCompilation
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeCompilation
import org.jetbrains.kotlin.gradle.tasks.AbstractKotlinCompileTool
import org.jetbrains.kotlin.konan.target.HostManager
import org.jetbrains.kotlin.tooling.core.KotlinToolingVersion
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.ObjectOutputStream
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.nio.file.Paths
import java.util.*
import java.util.concurrent.Callable
import java.util.function.Supplier
import javax.inject.Inject

@CacheableTask
abstract class KspAATask @Inject constructor(
    private val workerExecutor: WorkerExecutor,
) : DefaultTask() {
    @get:Classpath
    abstract val kspClasspath: ConfigurableFileCollection

    /** The KSP API and kotlin-stdlib jars of [kspClasspath]; already tracked there, hence [Internal]. */
    @get:Internal
    abstract val kspApiClasspath: ConfigurableFileCollection

    @get:Nested
    abstract val kspConfig: KspGradleConfig

    @get:Nested
    abstract val commandLineArgumentProviders: ListProperty<CommandLineArgumentProvider>

    // Metadata JSONs from dependencies indicating cross-compilation support.
    // Declared as input so Gradle runs the exporting tasks before this task executes.
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    @get:Optional
    abstract val crossCompilationMetadata: ConfigurableFileCollection

    @get:ServiceReference
    abstract val isolatedClassLoaderCacheBuildService: Property<IsolatedClassLoaderCacheBuildService>

    @TaskAction
    fun execute(inputChanges: InputChanges) {
        if (kspConfig.processorClasspath.isEmpty) {
            kspConfig.outputBaseDir.get().asFile.deleteRecursively()
            kspConfig.cachesDir.get().asFile.deleteRecursively()
            return
        }

        // FIXME: Create a class loader with clean classpath instead of shadowing existing ones. It'll require either:
        //  1. passing arguments by data structures in stdlib, or
        //  2. hoisting and publishing KspGradleConfig into another package.

        val modifiedSources: MutableList<File> = mutableListOf()
        val removedSources: MutableList<File> = mutableListOf()

        if (inputChanges.isIncremental) {
            listOf(
                kspConfig.sourceRoots,
                kspConfig.javaSourceRoots,
                kspConfig.commonSourceRoots
            ).forEach { fileCollection ->
                inputChanges.getFileChanges(fileCollection).forEach {
                    when (it.changeType) {
                        ChangeType.ADDED, ChangeType.MODIFIED -> modifiedSources.add(it.file)
                        ChangeType.REMOVED -> removedSources.add(it.file)
                    }
                }
            }
        }

        val changedClasses = if (kspConfig.incremental.get()) {
            when (kspConfig.platformType.get()) {
                KotlinPlatformType.jvm, KotlinPlatformType.androidJvm -> {
                    getCPChanges(
                        inputChanges,
                        listOf(
                            kspConfig.sourceRoots,
                            kspConfig.javaSourceRoots,
                            kspConfig.commonSourceRoots,
                            kspConfig.classpathStructure,
                        ),
                        kspConfig.cachesDir.asFile.get(),
                        kspConfig.classpathStructure,
                        kspConfig.libraries,
                        kspConfig.processorClasspath,
                        logger,
                    )
                }

                else -> {
                    if (
                        !inputChanges.isIncremental ||
                        inputChanges.getFileChanges(kspConfig.nonJvmLibraries).iterator().hasNext()
                    )
                        kspConfig.cachesDir.get().asFile.deleteRecursively()
                    emptyList()
                }
            }
        } else {
            kspConfig.cachesDir.get().asFile.deleteRecursively()
            emptyList()
        }

        // Materialize the build service so Gradle invokes its close() at the end of the build
        // and closes/clears the cached processor classloaders in IsolatedClassLoaderCache.
        isolatedClassLoaderCacheBuildService.get()

        val workerQueue = workerExecutor.noIsolation()
        workerQueue.submit(KspAAWorkerAction::class.java) {
            it.config.set(kspConfig)
            it.kspClasspath.from(kspClasspath)
            it.kspApiClasspath.from(kspApiClasspath)
            it.modifiedSources = modifiedSources
            it.removedSources = removedSources
            it.changedClasses = changedClasses
        }
    }

    companion object {
        @Internal
        internal fun registerKspAATask(
            kotlinCompilation: KotlinCompilation<*>,
            kotlinCompileProvider: TaskProvider<AbstractKotlinCompileTool<*>>,
            processorClasspath: Configuration,
            kspExtension: KspExtension,
            kspClassOutput: FileCollection,
        ): TaskProvider<KspAATask> {
            val project = kotlinCompilation.target.project
            val isolatedClassLoaderCacheBuildServiceProvider = project.gradle.sharedServices.registerIfAbsent(
                IsolatedClassLoaderCacheBuildService.KEY,
                IsolatedClassLoaderCacheBuildService::class.java
            ) {}

            val target = kotlinCompilation.target.name
            val sourceSetName = kotlinCompilation.defaultSourceSet.name
            val kspTaskName = kotlinCompileProvider.name.replaceFirst("compile", "ksp")
            val kspAADepCfg = project.configurations.detachedConfiguration(
                project.dependencies.create("${KspGradleSubplugin.KSP_GROUP_ID}:symbol-processing-api:$KSP_VERSION"),
                project.dependencies.create(
                    "${KspGradleSubplugin.KSP_GROUP_ID}:symbol-processing-common-deps:$KSP_VERSION"
                ),
                project.dependencies.create(
                    "${KspGradleSubplugin.KSP_GROUP_ID}:symbol-processing-aa-embeddable:$KSP_VERSION"
                ),
                project.dependencies.create("org.jetbrains.kotlin:kotlin-stdlib:${project.getKotlinPluginVersion()}"),
            ).apply {
                isTransitive = false
            }
            val kspApiDepCfg = project.configurations.detachedConfiguration(
                project.dependencies.create("${KspGradleSubplugin.KSP_GROUP_ID}:symbol-processing-api:$KSP_VERSION"),
                project.dependencies.create("org.jetbrains.kotlin:kotlin-stdlib:${project.getKotlinPluginVersion()}"),
            ).apply {
                isTransitive = false
            }
            // Opt-in: load processors next to KSP instead of under it.
            val isolateProcessors = project.providers
                .gradleProperty("ksp.classloader.isolateProcessors")
                .map { it.toBoolean() }
                .getOrElse(false)
            // Processors cannot see KSP's libraries then, so KSP can use the Analysis API with its real package names.
            val kspAAIsolatedDepCfg = project.configurations.detachedConfiguration(
                project.dependencies.create("${KspGradleSubplugin.KSP_GROUP_ID}:symbol-processing-aa:$KSP_VERSION"),
            ).apply {
                // Both come from kspApiDepCfg, which is shared with processors.
                exclude(mapOf("group" to "org.jetbrains.kotlin"))
                exclude(mapOf("group" to KspGradleSubplugin.KSP_GROUP_ID, "module" to "symbol-processing-api"))
            }
            val incomingProcessors = processorClasspath.incoming.artifactView { }.files
            val kspTaskProvider = project.tasks.register(kspTaskName, KspAATask::class.java) { kspAATask ->
                kspAATask.usesService(isolatedClassLoaderCacheBuildServiceProvider)
                kspAATask.isolatedClassLoaderCacheBuildService.set(isolatedClassLoaderCacheBuildServiceProvider)
                if (isolateProcessors) {
                    kspAATask.kspClasspath.from(
                        kspAAIsolatedDepCfg.incoming.artifactView { }.files,
                        kspApiDepCfg.incoming.artifactView { }.files,
                    )
                } else {
                    kspAATask.kspClasspath.from(kspAADepCfg.incoming.artifactView { }.files)
                }
                kspAATask.kspApiClasspath.from(kspApiDepCfg.incoming.artifactView { }.files)
                kspAATask.kspConfig.let { cfg ->
                    cfg.processorClasspath.from(incomingProcessors)
                    val kotlinOutputDir = KspGradleSubplugin.getKspKotlinOutputDir(project, sourceSetName, target)
                    val javaOutputDir = KspGradleSubplugin.getKspJavaOutputDir(project, sourceSetName, target)
                    val filteredTasks = if (kspExtension.excludedSources.isEmpty.not()) {
                        kspExtension.excludedSources.buildDependencies.getDependencies(null).map { it.name }
                    } else emptyList()
                    // Opt-in: metadata compilations process only their own source sets, matching the
                    // compiler; upstream stays resolvable via its klib on `cfg.libraries`. Without it,
                    // an intermediate compilation regenerates its upstream's output (#2814).
                    val ownSourcesOnly = project.providers
                        .gradleProperty("ksp.experimental.metadata.own.sources.only")
                        .map { it.toBoolean() }
                        .getOrElse(false)
                    val sourceSetsToProcess = if (ownSourcesOnly && kotlinCompilation is KotlinCommonCompilation) {
                        kotlinCompilation.kotlinSourceSetsObservable
                    } else {
                        kotlinCompilation.allKotlinSourceSetsObservable
                    }
                    sourceSetsToProcess.forAll { sourceSet ->
                        val filtered = kotlinOutputDir.zip(javaOutputDir) { kotlinOut, javaOut ->
                            sourceSet.kotlin.srcDirs.filter {
                                !kotlinOut.asFile.isParentOf(it) && !javaOut.asFile.isParentOf(it) &&
                                    it !in kspExtension.excludedSources
                            }.map { srcDir ->
                                // @SkipWhenEmpty doesn't work well with File.
                                // Filter to only include Kotlin/Java sources so that Gradle can correctly
                                // skip the task as NO-SOURCE if the directories contain only non-source files.
                                project.objects.fileTree().from(srcDir).matching {
                                    it.include("**/*.kt", "**/*.kts", "**/*.java")
                                }
                            }
                        }
                        cfg.sourceRoots.from(filtered)
                        cfg.javaSourceRoots.from(filtered)
                    }
                    // Dependencies span the full closure even when only a subset is processed:
                    // upstream must be compiled first so its klib exists.
                    kotlinCompilation.allKotlinSourceSetsObservable.forAll { sourceSet ->
                        if (project.canUseGeneratedKotlinApi() && project.enableProjectIsolationCompatibleCodepath()) {
                            kspAATask.dependsOn(sourceSet.kotlin.buildDependencies)
                        } else {
                            kspAATask.dependsOn(
                                sourceSet.kotlin.nonSelfDeps(kspTaskName).filter { it.name !in filteredTasks }
                            )
                        }
                    }
                    if (kotlinCompilation is KotlinCommonCompilation) {
                        cfg.commonSourceRoots.from(kotlinCompilation.defaultSourceSet.kotlin)
                    }

                    if (kotlinCompilation is KotlinJvmAndroidCompilation) {
                        if (project.isAgpBuiltInKotlinUsed()) {
                            val androidComponents =
                                project.extensions.getByType(AndroidComponentsExtension::class.java)

                            if (project.isLegacyKaptPluginApplied()) {
                                // Fallback to workaround to avoid circular dependency with KAPT.
                                cfg.libraries.from(androidComponents.sdkComponents.bootClasspath)
                                cfg.libraries.from(
                                    project.provider {
                                        val configuration = project.configurations.getByName(
                                            kotlinCompilation.compileDependencyConfigurationName
                                        )
                                        configuration.incoming.artifactView { config ->
                                            config.attributes.attribute(
                                                Attribute.of("artifactType", String::class.java), "android-classes-jar"
                                            )
                                        }.files
                                    }
                                )
                            } else {
                                val compileLibraries = kotlinCompileProvider.get().libraries
                                cfg.libraries.from(
                                    project.files(
                                        Callable {
                                            // Exclude the exact kspClassOutput FileCollection by identity to break
                                            // the self-dependency without resolving compileLibraries.from entries.
                                            project.files(compileLibraries.from.filter { it !== kspClassOutput })
                                        }
                                    )
                                )
                                cfg.libraries.from(androidComponents.sdkComponents.bootClasspath)
                            }
                        } else {
                            val kaptGeneratedClassesDir = getKaptGeneratedClassesDir(project, sourceSetName)
                            val kspOutputDir = KspGradleSubplugin.getKspOutputDir(project, sourceSetName, target)
                            cfg.libraries.from(
                                project.files(
                                    Callable {
                                        project.files(
                                            kotlinCompileProvider.get().libraries.from.filter { it !== kspClassOutput }
                                        ).filter {
                                            !kspOutputDir.get().asFile.isParentOf(it) &&
                                                !kaptGeneratedClassesDir.isParentOf(it) &&
                                                !(it.isDirectory && it.listFiles()?.isEmpty() == true)
                                        }
                                    }
                                )
                            )
                        }
                    } else {
                        cfg.libraries.from(
                            project.provider {
                                kotlinCompilation.compileDependencyFiles
                            }
                        )
                    }

                    val classOutputDir = KspGradleSubplugin.getKspClassOutputDir(project, sourceSetName, target)
                    val compileTask = kotlinCompilation.compileTaskProvider
                    val defaultKotlinVersion = project.getKotlinPluginVersion()
                        .split('.', '-')
                        .take(2)
                        .joinToString(".")

                    cfg.languageVersion.set(
                        compileTask.flatMap { task ->
                            task.compilerOptions.languageVersion.map { it.version }.orElse(defaultKotlinVersion)
                        }
                    )

                    cfg.apiVersion.set(
                        compileTask.flatMap { task ->
                            task.compilerOptions.apiVersion.map { it.version }.orElse(defaultKotlinVersion)
                        }
                    )

                    cfg.projectBaseDir.set(project.layout.projectDirectory)
                    cfg.cachesDir.set(KspGradleSubplugin.getKspCachesDir(project, sourceSetName, target))
                    cfg.outputBaseDir.set(KspGradleSubplugin.getKspOutputDir(project, sourceSetName, target))
                    cfg.kotlinOutputDir.set(kotlinOutputDir)
                    cfg.javaOutputDir.set(javaOutputDir)
                    cfg.classOutputDir.set(classOutputDir)
                    cfg.resourceOutputDir.set(
                        KspGradleSubplugin.getKspResourceOutputDir(
                            project,
                            sourceSetName,
                            target
                        )
                    )
                    cfg.processorOptions.putAll(kspExtension.apOptions)
                    cfg.apOptions.putAll(kspExtension.apOptions)

                    fun ListProperty<CommandLineArgumentProvider>.mapArgProviders() =
                        map { providers ->
                            buildMap {
                                for (provider in providers) {
                                    provider.asArguments().forEach { argument ->
                                        val kv = Regex("(\\S+)=(\\S+)").matchEntire(argument)?.groupValues
                                        require(kv != null && kv.size == 3) {
                                            "Processor arguments not in the format \\S+=\\S+: $argument"
                                        }
                                        put(kv[1], kv[2])
                                    }
                                }
                            }
                        }

                    kspAATask.commandLineArgumentProviders.addAll(kspExtension.commandLineArgumentProviders)
                    cfg.processorOptions.putAll(kspAATask.commandLineArgumentProviders.mapArgProviders())

                    val logLevel = LogLevel.entries.first {
                        project.logger.isEnabled(it)
                    }
                    cfg.logLevel.value(logLevel)
                    cfg.allWarningsAsErrors.value(kspExtension.allWarningsAsErrors)
                    cfg.excludedProcessors.value(kspExtension.excludedProcessors)

                    cfg.incremental.value(
                        project.providers
                            .gradleProperty("ksp.incremental")
                            .map { it.toBoolean() }
                            .orElse(true)
                    )
                    cfg.incrementalLog.value(
                        project.providers
                            .gradleProperty("ksp.incremental.log")
                            .map { it.toBoolean() }
                            .orElse(false)
                    )
                    cfg.incrementalGraphOrigin.value(
                        project.providers
                            .gradleProperty("ksp.incremental.log.graph.origin")
                    )

                    cfg.experimentalPsiResolution.value(
                        project.providers
                            .gradleProperty("ksp.experimental.psi.resolution")
                            .map { it.toBoolean() }
                            .orElse(false)
                    )

                    // Ref: https://github.com/JetBrains/kotlin/blob/6535f86dfe36effeba976802ebd56a5a56071f45/libraries/tools/kotlin-gradle-plugin/src/common/kotlin/org/jetbrains/kotlin/gradle/plugin/mpp/kotlinCompilations.kt#L92
                    val moduleName = when (val compilationName = kotlinCompilation.name) {
                        KotlinCompilation.MAIN_COMPILATION_NAME -> project.name
                        else -> "${project.name}_$compilationName"
                    }

                    if (kotlinCompilation.platformType == KotlinPlatformType.jvm ||
                        kotlinCompilation.platformType == KotlinPlatformType.androidJvm
                    ) {
                        cfg.jdkHome.set(File(System.getProperty("java.home")))
                        val javaVersion = JavaVersion.toVersion(System.getProperty("java.version"))
                        cfg.jdkVersion.value(javaVersion.majorVersion.toInt())

                        val oldJvmDefaultMode = compileTask.flatMap { task ->
                            task.compilerOptions.freeCompilerArgs
                                .map { args ->
                                    args.filter {
                                        // Support both new and deprecated arguments (-Xjvm-* is deprecated)
                                        it.startsWith("-jvm-default=") || it.startsWith("-Xjvm-default=")
                                    }
                                }
                                .map { it.lastOrNull()?.substringAfter("=") ?: "undefined" }
                        }

                        val compilerArgument = compileTask.flatMap { task ->
                            (task.compilerOptions as KotlinJvmCompilerOptions).jvmDefault.map { it.compilerArgument }
                                .orElse(JvmDefaultMode.ENABLE.compilerArgument)
                        }

                        cfg.jvmDefaultMode.value(
                            project.provider {
                                when (oldJvmDefaultMode.get()) {
                                    "all" -> "no-compatibility"
                                    "all-compatibility" -> "enable"
                                    "disable" -> "disable"
                                    else -> compilerArgument.get()
                                }
                            }
                        )

                        cfg.jvmTarget.value(
                            compileTask.flatMap { task ->
                                (task.compilerOptions as KotlinJvmCompilerOptions).jvmTarget.map { it.target }
                            }
                        )

                        cfg.classpathStructure.from(getClassStructureFiles(project, cfg.libraries))

                        // Don't support binary generation for non-JVM platforms yet.
                        // FIXME: figure out how to add user generated libraries.
                        kotlinCompilation.output.classesDirs.from(classOutputDir)

                        cfg.moduleName.set(
                            compileTask.flatMap { task ->
                                (task.compilerOptions as KotlinJvmCompilerOptions).moduleName.orElse(moduleName)
                            }
                        )
                    } else {
                        cfg.nonJvmLibraries.from(cfg.libraries)
                        cfg.moduleName.value(moduleName)
                    }

                    cfg.platformType.value(kotlinCompilation.platformType)
                    if (kotlinCompilation is KotlinNativeCompilation) {
                        val konanTargetName = kotlinCompilation.target.konanTarget.name
                        cfg.konanTargetName.value(konanTargetName)

                        val isHostSupported = HostManager().enabled.any {
                            it.name == konanTargetName
                        }
                        if (!isHostSupported) {
                            configureCrossCompilationSkipCondition(project, kotlinCompilation, kspAATask)
                        }
                    }

                    cfg.profilingMode.value(
                        project.providers
                            .gradleProperty("ksp.ksp2.profiling.mode")
                            .map { it.toBoolean() }
                            .orElse(false)
                    )
                    // Reuse processor classloaders across modules in the same build by default.
                    // Can be disabled via -Pksp.classloader.cache.processors=false if extended
                    // classloader/static-state lifetimes cause heap or metaspace pressure or break stateful processors.
                    cfg.cacheProcessorClassloader.value(
                        project.providers
                            .gradleProperty("ksp.classloader.cache.processors")
                            .map { it.toBoolean() }
                            .orElse(true)
                    )
                    cfg.isolateProcessors.value(isolateProcessors)
                    // TODO: pass targets of common
                }
            }

            return kspTaskProvider
        }

        private const val ENABLE_KLIBS_CROSSCOMPILATION_PROPERTY = "kotlin.native.enableKlibsCrossCompilation"
        private const val CROSS_COMPILATION_SHARED_DATA_KEY = "crossCompilationMetadata"
        private val KOTLIN_PROJECT_SHARED_DATA_ATTRIBUTE =
            Attribute.of("org.jetbrains.kotlin.project-shared-data", String::class.java)

        /**
         * Configures [kspAATask] to skip when cross-compilation is not possible on the current host,
         * mirroring how KGP skips compile tasks (see KGP's KotlinCreateNativeCompileTasksSideEffect).
         *
         * To remain compatible with the Configuration Cache, we split KGP's check:
         *  1. Target-level check (evaluated during configuration): Checks host compatibility,
         *     cross-compilation properties, and cinterops.
         *  2. Dependency-level check (evaluated during execution): Reads shared metadata JSONs
         *     from project dependencies (declared as task inputs to ensure correct task ordering).
         *
         * TODO(https://youtrack.jetbrains.com/issue/KT-87411): Replace with the public KGP API once available.
         */
        private fun configureCrossCompilationSkipCondition(
            project: Project,
            kotlinCompilation: KotlinNativeCompilation,
            kspAATask: KspAATask,
        ) {
            val kotlinVersion = project.getKotlinPluginVersion()
            val isCrossCompilationMetadataAvailable =
                KotlinToolingVersion(kotlinVersion) >= KotlinToolingVersion("2.3.20-Beta2")

            val isKlibCrossCompilationEnabled = getKlibCrossCompilationEnabledProvider(project)

            if (!isCrossCompilationMetadataAvailable) {
                kspAATask.onlyIf { isKlibCrossCompilationEnabled.get() }
                return
            }

            val target = kotlinCompilation.target
            val hasCinterops = project.objects.property(Boolean::class.java).convention(false)
            target.compilations.configureEach { compilation ->
                compilation.cinterops.configureEach {
                    hasCinterops.set(true)
                }
            }

            val isTargetCrossCompilationPossible = isKlibCrossCompilationEnabled.zip(hasCinterops) { klibCrossCompilationEnabled, targetHasCinterops ->
                HostManager.hostOrNull != null &&
                    klibCrossCompilationEnabled &&
                    !targetHasCinterops
            }
            kspAATask.onlyIf("Cross compilation should be supported on host") {
                isTargetCrossCompilationPossible.get()
            }

            val metadataFiles = getCrossCompilationMetadataFiles(project, kotlinCompilation)
            kspAATask.crossCompilationMetadata.from(metadataFiles)
            kspAATask.onlyIf("Cross compilation should be possible with project dependencies") { task ->
                (task as KspAATask).crossCompilationMetadata.files.all(::isCrossCompilationSupportedBy)
            }
        }

        private fun getKlibCrossCompilationEnabledProvider(project: Project): Provider<Boolean> {
            val gradlePropertiesSetting = project.providers.gradleProperty(ENABLE_KLIBS_CROSSCOMPILATION_PROPERTY)
                .map { it.toBoolean() }
                .orElse(true)

            val subprojectPropertiesSetting = project.providers
                .fileContents(project.layout.projectDirectory.file("gradle.properties"))
                .asText
                .map { text ->
                    val props = Properties().apply { load(java.io.StringReader(text)) }
                    props.getProperty(ENABLE_KLIBS_CROSSCOMPILATION_PROPERTY)?.toBoolean()
                }

            return subprojectPropertiesSetting.orElse(gradlePropertiesSetting)
        }

        private fun getCrossCompilationMetadataFiles(
            project: Project,
            kotlinCompilation: KotlinNativeCompilation
        ): FileCollection {
            val configurationProvider = project.configurations.named(kotlinCompilation.compileDependencyConfigurationName)
            val sharedDataUsage = project.objects.named(Usage::class.java, "kotlin-project-shared-data")
            val filesProvider = configurationProvider.map { configuration ->
                configuration.incoming.artifactView { view ->
                    view.isLenient = true
                    view.attributes.attribute(Usage.USAGE_ATTRIBUTE, sharedDataUsage)
                    view.attributes.attribute(KOTLIN_PROJECT_SHARED_DATA_ATTRIBUTE, CROSS_COMPILATION_SHARED_DATA_KEY)
                    view.attributes.attribute(
                        Attribute.of("artifactType", String::class.java),
                        "kotlin-project-shared-data-$CROSS_COMPILATION_SHARED_DATA_KEY"
                    )
                }.files
            }
            return project.files(filesProvider)
        }

        /**
         * Parses the cross-compilation metadata JSON exported by KGP.
         * Missing or malformed files default to supported (matching KGP's parser).
         */
        private fun isCrossCompilationSupportedBy(metadataFile: File): Boolean {
            val content = runCatching { metadataFile.readText() }.getOrNull() ?: return true
            return runCatching {
                val parser = groovy.json.JsonSlurper()
                val map = parser.parseText(content) as Map<*, *>
                map["crossCompilationSupported"] as? Boolean
            }.getOrNull() ?: true
        }
    }
}

abstract class KspGradleConfig @Inject constructor() {
    @get:Classpath
    abstract val processorClasspath: ConfigurableFileCollection

    @get:Input
    abstract val moduleName: Property<String>

    @get:InputFiles
    @get:SkipWhenEmpty
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    @get:NormalizeLineEndings
    abstract val sourceRoots: ConfigurableFileCollection

    @get:InputFiles
    @get:SkipWhenEmpty
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    @get:NormalizeLineEndings
    abstract val commonSourceRoots: ConfigurableFileCollection

    @get:InputFiles
    @get:SkipWhenEmpty
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    @get:NormalizeLineEndings
    abstract val javaSourceRoots: ConfigurableFileCollection

    // Marked as Internal for compilation avoidance.
    // classpathStructure has the needed incremental properties.
    @get:Internal
    abstract val libraries: ConfigurableFileCollection

    @get:Internal
    abstract val jdkHome: DirectoryProperty

    @get:Input
    @get:Optional
    abstract val jdkVersion: Property<Int>

    @get:Internal
    abstract val projectBaseDir: DirectoryProperty

    @get:Internal
    abstract val outputBaseDir: DirectoryProperty

    @get:LocalState
    abstract val cachesDir: DirectoryProperty

    @get:OutputDirectory
    abstract val kotlinOutputDir: DirectoryProperty

    @get:OutputDirectory
    abstract val javaOutputDir: DirectoryProperty

    @get:OutputDirectory
    abstract val classOutputDir: DirectoryProperty

    @get:OutputDirectory
    abstract val resourceOutputDir: DirectoryProperty

    @get:Input
    abstract val languageVersion: Property<String>

    @get:Input
    abstract val apiVersion: Property<String>

    @get:Internal
    abstract val processorOptions: MapProperty<String, String>

    @get:Input
    abstract val apOptions: MapProperty<String, String>

    // Unfortunately, passing project.logger over is not possible.
    @get:Internal
    abstract val logLevel: Property<LogLevel>

    @get:Input
    abstract val allWarningsAsErrors: Property<Boolean>

    @get:Input
    abstract val excludedProcessors: SetProperty<String>

    @get:Input
    @get:Optional
    abstract val jvmTarget: Property<String>

    @get:Input
    @get:Optional
    abstract val jvmDefaultMode: Property<String>

    @get:Input
    abstract val incremental: Property<Boolean>

    @get:Input
    abstract val incrementalLog: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val incrementalGraphOrigin: Property<String>

    @get:Input
    abstract val experimentalPsiResolution: Property<Boolean>

    @get:PathSensitive(PathSensitivity.NONE)
    @get:Incremental
    @get:IgnoreEmptyDirectories
    @get:NormalizeLineEndings
    @get:Optional
    @get:InputFiles
    abstract val classpathStructure: ConfigurableFileCollection

    @get:PathSensitive(PathSensitivity.RELATIVE)
    @get:Incremental
    @get:IgnoreEmptyDirectories
    @get:NormalizeLineEndings
    @get:Optional
    @get:InputFiles
    abstract val nonJvmLibraries: ConfigurableFileCollection

    @get:Input
    abstract val platformType: Property<KotlinPlatformType>

    @get:Input
    @get:Optional
    abstract val konanTargetName: Property<String>

    @get:Internal
    abstract val profilingMode: Property<Boolean>

    /**
     * Whether processor classloaders may be reused across modules within a build.
     *
     * Purely a performance knob; it must not affect task outputs, hence [Internal].
     */
    @get:Internal
    abstract val cacheProcessorClassloader: Property<Boolean>

    /**
     * Whether processors are loaded in a sibling of KSP's classloader that shares only the KSP API
     * and kotlin-stdlib with it, rather than in a child of KSP's classloader. KSP then runs from
     * `symbol-processing-aa`, whose libraries keep their real package names, instead of
     * `symbol-processing-aa-embeddable`.
     *
     * Like [cacheProcessorClassloader], it only changes how classes are loaded, hence [Internal].
     */
    @get:Internal
    abstract val isolateProcessors: Property<Boolean>
}

interface KspAAWorkParameter : WorkParameters {
    val config: Property<KspGradleConfig>
    val kspClasspath: ConfigurableFileCollection
    val kspApiClasspath: ConfigurableFileCollection
    var modifiedSources: List<File>
    var removedSources: List<File>
    var changedClasses: List<String>
}

val doNotGC = mutableSetOf<Any>()

abstract class KspAAWorkerAction : WorkAction<KspAAWorkParameter> {
    private data class KspClassLoaders(
        /** Loader that runs KSP (`KSPLoader` and the Analysis API), isolated from Gradle's classpath. */
        val kspClassLoader: URLClassLoader,
        /** Parent of the processor classloader: shared API+stdlib when isolated, else a [kspClassLoader] wrapper. */
        val processorParentClassLoader: ClassLoader,
    )

    override fun execute() {
        val gradleCfg = parameters.config.get()
        val kspClasspath = parameters.kspClasspath
        val (kspClassLoader, processorParentClassLoader) = setupClassLoaders(
            kspClasspath = kspClasspath,
            kspApiClasspath = parameters.kspApiClasspath,
            isolateProcessors = gradleCfg.isolateProcessors.get(),
        )

        val kspGradleLogger = KspGradleLogger(gradleCfg.logLevel.get().ordinal)
        val cacheProcessorLoader = gradleCfg.cacheProcessorClassloader.get()
        var processorClassloader: URLClassLoader? = null

        // KSP calls this only when it is going to process, so an incremental run with nothing to process keeps its
        // outputs in place and never loads the processors.
        val prepareProcessing = Supplier<List<Any>> {
            // Clean stale files for now.
            // TODO: support incremental processing.
            gradleCfg.outputBaseDir.get().asFile.deleteRecursively()

            val classloader =
                getProcessorClassLoader(gradleCfg, processorParentClassLoader, kspClasspath, cacheProcessorLoader)
            processorClassloader = classloader
            if (gradleCfg.profilingMode.get()) {
                // Pin both the processor loader (whose parent chain reaches sharedClassLoader or kspClassLoader)
                // and kspClassLoader (a sibling of classloader when isolateProcessors is true) so profilers can
                // inspect loaded classes after execution.
                doNotGC.add(classloader)
                doNotGC.add(kspClassLoader)
            } else if (!cacheProcessorLoader) {
                doNotGC.clear()
            }

            val excludedProcessors = gradleCfg.excludedProcessors.get()
            val processorProviders = ServiceLoader.load(
                classloader.loadClass("com.google.devtools.ksp.processing.SymbolProcessorProvider"),
                classloader
            ).filter {
                it.javaClass.name !in excludedProcessors
            }.toList()

            if (processorProviders.isEmpty()) {
                kspGradleLogger.error("No providers found in processor classpath.")
                throw NoProcessorProvidersException()
            }
            kspGradleLogger.info(
                "loaded provider(s): " +
                    processorProviders.joinToString(separator = ", ", prefix = "[", postfix = "]") { it.javaClass.name }
            )
            processorProviders
        }

        fun KSPConfig.Builder.setupSuper() {
            moduleName = gradleCfg.moduleName.get()
            sourceRoots = gradleCfg.sourceRoots.files.toList()
            commonSourceRoots = gradleCfg.commonSourceRoots.files.toList()
            libraries = gradleCfg.libraries.files.toList()
            projectBaseDir = gradleCfg.projectBaseDir.get().asFile
            outputBaseDir = gradleCfg.outputBaseDir.get().asFile
            cachesDir = gradleCfg.cachesDir.get().asFile
            kotlinOutputDir = gradleCfg.kotlinOutputDir.get().asFile
            classOutputDir = gradleCfg.classOutputDir.get().asFile
            resourceOutputDir = gradleCfg.resourceOutputDir.get().asFile

            languageVersion = gradleCfg.languageVersion.get()
            apiVersion = gradleCfg.apiVersion.get()

            // Gradle's MapProperty returns a Guava map and forces the deserializer to depend on Guava.
            // Let's convert to Kotlin's choice of map instead.
            processorOptions = gradleCfg.processorOptions.get().toMap()
            allWarningsAsErrors = gradleCfg.allWarningsAsErrors.get()

            incremental = gradleCfg.incremental.get()
            incrementalLog = gradleCfg.incrementalLog.get()
            incrementalLogGraphOrigin = gradleCfg.incrementalGraphOrigin.orNull
            experimentalPsiResolution = gradleCfg.experimentalPsiResolution.get()

            modifiedSources = parameters.modifiedSources
            removedSources = parameters.removedSources
            changedClasses = parameters.changedClasses
        }

        val kspConfig = when (val platformType = gradleCfg.platformType.get()) {
            KotlinPlatformType.jvm, KotlinPlatformType.androidJvm -> {
                KSPJvmConfig.Builder().apply {
                    this.setupSuper()
                    javaSourceRoots = gradleCfg.javaSourceRoots.files.toList()
                    jdkHome = gradleCfg.jdkHome.get().asFile
                    javaOutputDir = gradleCfg.javaOutputDir.get().asFile
                    jvmTarget = gradleCfg.jvmTarget.get()
                    jvmDefaultMode = gradleCfg.jvmDefaultMode.get()
                }.build()
            }

            KotlinPlatformType.js, KotlinPlatformType.wasm -> {
                KSPJsConfig.Builder().apply {
                    this.setupSuper()
                    backend = if (platformType == KotlinPlatformType.js) "JS" else "WASM"
                }.build()
            }

            KotlinPlatformType.native -> {
                KSPNativeConfig.Builder().apply {
                    this.setupSuper()
                    target = gradleCfg.konanTargetName.get()
                }.build()
            }

            KotlinPlatformType.common -> {
                KSPCommonConfig.Builder().apply {
                    this.setupSuper()
                    // FIXME: targets
                    targets = emptyList()
                }.build()
            }
        }
        val byteArrayOutputStream = ByteArrayOutputStream()
        val objectOutputStream = ObjectOutputStream(byteArrayOutputStream)
        objectOutputStream.writeObject(kspConfig)

        val exitCode = try {
            val kspLoaderClass = kspClassLoader.loadClass("com.google.devtools.ksp.impl.KSPLoader")
            val runMethod = kspLoaderClass.getMethod(
                "loadAndRunKSP",
                ByteArray::class.java,
                Supplier::class.java,
                Int::class.java
            )
            val returnCode = runMethod.invoke(
                null,
                byteArrayOutputStream.toByteArray(),
                prepareProcessing,
                gradleCfg.logLevel.get().ordinal
            ) as Int
            ExitCode.entries[returnCode]
        } catch (e: InvocationTargetException) {
            // A missing provider has already been reported.
            if (e.targetException !is NoProcessorProvidersException) {
                kspGradleLogger.exception(e.targetException)
            }
            if (cacheProcessorLoader && e.targetException is OutOfMemoryError) {
                logProcessorCacheOomHint(kspGradleLogger)
            }
            throw e.targetException
        } catch (e: OutOfMemoryError) {
            if (cacheProcessorLoader) {
                logProcessorCacheOomHint(kspGradleLogger)
            }
            throw e
        } finally {
            // Cached loaders are shared across modules for the lifetime of the build service,
            // so closing here would break every subsequent module that reuses them.
            if (!cacheProcessorLoader) {
                processorClassloader?.close()
            }
        }

        if (exitCode != ExitCode.OK) {
            throw Exception("KSP failed with exit code: $exitCode")
        }
    }

    /**
     * Builds (or reuses from [IsolatedClassLoaderCache]) the classloaders that isolate KSP from Gradle's
     * classpath (`platform` as root).
     *
     * - When [isolateProcessors] is `false`: one loader over [kspClasspath] runs KSP and (wrapped in
     *   [LeakWarningClassLoader]) is the parent of processor classloaders.
     * - When [isolateProcessors] is `true`: KSP and processors are siblings under a shared API+stdlib
     *   loader (`platform -> shared -> {kspClassLoader, processor}`), so API/stdlib types are loaded once
     *   while processors cannot see KSP's implementation libraries.
     */
    private fun setupClassLoaders(
        kspClasspath: FileCollection,
        kspApiClasspath: FileCollection,
        isolateProcessors: Boolean,
    ): KspClassLoaders {
        if (isolateProcessors) {
            val kspApiFiles = kspApiClasspath.files
            val sharedClassLoader = IsolatedClassLoaderCache.sharedCache.computeIfAbsent(kspApiFiles.map { it.path }) {
                URLClassLoader(
                    kspApiFiles.map { it.toURI().toURL() }.toTypedArray(),
                    ClassLoader.getPlatformClassLoader()
                )
            }
            val kspImplFiles = kspClasspath.files - kspApiFiles
            // Keyed by both classpaths, so a cached loader always has the same parent.
            val kspImplKey = kspApiFiles.map { it.path } to kspImplFiles.map { it.path }
            val kspClassLoader = IsolatedClassLoaderCache.kspImplCache.computeIfAbsent(kspImplKey) {
                URLClassLoader(kspImplFiles.map { it.toURI().toURL() }.toTypedArray(), sharedClassLoader)
            }
            return KspClassLoaders(kspClassLoader, processorParentClassLoader = sharedClassLoader)
        }
        val key = kspClasspath.files.map { it.toURI().toURL() }.joinToString { it.path }
        val kspClassLoader = IsolatedClassLoaderCache.cache.computeIfAbsent(key) {
            URLClassLoader(
                kspClasspath.files.map { it.toURI().toURL() }.toTypedArray(),
                ClassLoader.getPlatformClassLoader()
            )
        }
        return KspClassLoaders(
            kspClassLoader,
            processorParentClassLoader = LeakWarningClassLoader(kspClassLoader, kspApiClasspath.files),
        )
    }

    /**
     * Creates a classloader over the processor classpath, delegating to [parentClassLoader] so
     * that processors resolve KSP's own API classes from the shared, already-cached parent. That
     * parent wraps KSP's loader, or with [KspGradleConfig.isolateProcessors], is the API loader it shares.
     */
    private fun createProcessorClassLoader(
        gradleCfg: KspGradleConfig,
        parentClassLoader: ClassLoader,
    ): URLClassLoader = URLClassLoader(
        gradleCfg.processorClasspath.files.map { it.toURI().toURL() }.toTypedArray(),
        parentClassLoader
    )

    /**
     * Returns the classloader to load symbol processors from, reusing a cached one when
     * [cacheProcessorLoader] is set.
     *
     * See [ProcessorClassLoaderKey] for why both classpaths take part in the cache key.
     */
    private fun getProcessorClassLoader(
        gradleCfg: KspGradleConfig,
        parentClassLoader: ClassLoader,
        kspClasspath: ConfigurableFileCollection,
        cacheProcessorLoader: Boolean,
    ): URLClassLoader {
        if (!cacheProcessorLoader) {
            return createProcessorClassLoader(gradleCfg, parentClassLoader)
        }
        val processorKey = ProcessorClassLoaderKey(
            kspClasspath = kspClasspath.files.map { it.path },
            processorClasspath = gradleCfg.processorClasspath.files.map { it.path },
            isolateProcessors = gradleCfg.isolateProcessors.get(),
        )
        return IsolatedClassLoaderCache.processorCache.computeIfAbsent(processorKey) {
            createProcessorClassLoader(gradleCfg, parentClassLoader)
        }
    }

    private fun logProcessorCacheOomHint(logger: KspGradleLogger) {
        runCatching {
            logger.error(
                "KSP ran out of memory while processor classloader caching is enabled. " +
                    "Try increasing the Gradle daemon heap/metaspace size (e.g., via org.gradle.jvmargs) " +
                    "or disabling caching with -Pksp.classloader.cache.processors=false."
            )
        }
    }
}

private class NoProcessorProvidersException :
    Exception("KSP failed with exit code: ${KotlinSymbolProcessing.ExitCode.PROCESSING_ERROR}")

/**
 * Parent of processor classloaders unless [KspGradleConfig.isolateProcessors] is set. Delegates to [kspClassLoader]
 * and warns once per build about each class processors load from it that is in neither [kspApiFiles] nor their own
 * classpath, as processors will no longer see such classes once isolation is the default.
 */
private class LeakWarningClassLoader(
    private val kspClassLoader: ClassLoader,
    private val kspApiFiles: Set<File>,
) : ClassLoader(kspClassLoader) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        val cls = kspClassLoader.loadClass(name)
        if (cls.classLoader !== kspClassLoader) return cls
        val location = cls.protectionDomain.codeSource?.location ?: return cls
        if (File(location.toURI()) in kspApiFiles) return cls
        val caller = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk { frames ->
            frames.map { it.declaringClass }.filter { it.classLoader?.parent === this }
                .filter { it.protectionDomain.codeSource?.location != null }.findFirst().orElse(null)
        }
        (caller?.classLoader as? URLClassLoader)?.findResource(name.replace('.', '/') + ".class")?.let { return cls }
        if (!IsolatedClassLoaderCache.warnedClasses.add(name)) return cls
        val processorJar = caller?.let { File(it.protectionDomain.codeSource.location.path).name } ?: "A processor"
        Logging.getLogger(KspAATask::class.java).warn(
            "w: [ksp] $processorJar uses $name, which is not part of the KSP API. This will fail once processors " +
                "are isolated from KSP by default; set ksp.classloader.isolateProcessors=true to try it now."
        )
        return cls
    }
}

internal fun File.isParentOf(childCandidate: File): Boolean {
    val parentPath = Paths.get(this.absolutePath).normalize()
    val childCandidatePath = Paths.get(childCandidate.absolutePath).normalize()

    return childCandidatePath.startsWith(parentPath)
}
