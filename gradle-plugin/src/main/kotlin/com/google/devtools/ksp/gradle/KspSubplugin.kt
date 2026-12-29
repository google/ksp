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

import com.android.build.api.dsl.KotlinMultiplatformAndroidCompilation
import com.android.build.api.variant.Component
import com.google.devtools.ksp.KspExperimental
import com.google.devtools.ksp.gradle.model.builder.KspModelBuilder
import com.google.devtools.ksp.gradle.utils.canUseGeneratedKotlinApi
import com.google.devtools.ksp.gradle.utils.canUseInternalKspApis
import com.google.devtools.ksp.gradle.utils.checkMinimumAgpVersion
import com.google.devtools.ksp.gradle.utils.checkMinimumGradleVersion
import com.google.devtools.ksp.gradle.utils.checkMinimumKgpVersion
import com.google.devtools.ksp.gradle.utils.enableProjectIsolationCompatibleCodepath
import com.google.devtools.ksp.gradle.utils.isAgpBuiltInKotlinUsed
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.UnknownTaskException
import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.logging.Logger
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.language.jvm.tasks.ProcessResources
import org.gradle.tooling.provider.model.ToolingModelBuilderRegistry
import org.gradle.work.ChangeType
import org.gradle.work.InputChanges
import org.jetbrains.kotlin.buildtools.api.SourcesChanges
import org.jetbrains.kotlin.gradle.internal.Kapt3GradleSubplugin
import org.jetbrains.kotlin.gradle.internal.kapt.incremental.CLASS_STRUCTURE_ARTIFACT_TYPE
import org.jetbrains.kotlin.gradle.internal.kapt.incremental.ClasspathSnapshot
import org.jetbrains.kotlin.gradle.internal.kapt.incremental.KaptClasspathChanges
import org.jetbrains.kotlin.gradle.internal.kapt.incremental.StructureTransformAction
import org.jetbrains.kotlin.gradle.plugin.KotlinBasePlugin
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilationWithResources
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilerPluginSupportPlugin
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.SubpluginArtifact
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption
import org.jetbrains.kotlin.gradle.plugin.getKotlinPluginVersion
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinCommonCompilation
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinJvmAndroidCompilation
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinJvmCompilation
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinSharedNativeCompilation
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinWithJavaCompilation
import org.jetbrains.kotlin.gradle.tasks.AbstractKotlinCompile
import org.jetbrains.kotlin.gradle.tasks.AbstractKotlinCompileTool
import org.jetbrains.kotlin.tooling.core.KotlinToolingVersion
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

@OptIn(KspExperimental::class)
class KspGradleSubplugin @Inject internal constructor(private val registry: ToolingModelBuilderRegistry) :
    KotlinCompilerPluginSupportPlugin {
    companion object {
        const val KSP_PLUGIN_ID = "com.google.devtools.ksp.symbol-processing"
        const val KSP_API_ID = "symbol-processing-api"
        const val KSP_GROUP_ID = "com.google.devtools.ksp"
        const val KSP_PLUGIN_CLASSPATH_CONFIGURATION_NAME = "kspPluginClasspath"
        const val KSP_PLUGIN_CLASSPATH_CONFIGURATION_NAME_NON_EMBEDDABLE = "kspPluginClasspathNonEmbeddable"

        const val agpBasePluginId = "com.android.base"
        const val agpKmpPluginId = "com.android.kotlin.multiplatform.library"

        @JvmStatic
        fun getKspOutputDir(project: Project, sourceSetName: String, target: String): Provider<Directory> =
            project.layout.buildDirectory.dir("generated/ksp/$target/$sourceSetName")

        @JvmStatic
        fun getKspClassOutputDir(project: Project, sourceSetName: String, target: String): Provider<Directory> =
            getKspOutputDir(project, sourceSetName, target).map { it.dir("classes") }

        @JvmStatic
        fun getKspJavaOutputDir(project: Project, sourceSetName: String, target: String): Provider<Directory> =
            getKspOutputDir(project, sourceSetName, target).map { it.dir("java") }

        @JvmStatic
        fun getKspKotlinOutputDir(project: Project, sourceSetName: String, target: String): Provider<Directory> =
            getKspOutputDir(project, sourceSetName, target).map { it.dir("kotlin") }

        @JvmStatic
        fun getKspResourceOutputDir(project: Project, sourceSetName: String, target: String): Provider<Directory> =
            getKspOutputDir(project, sourceSetName, target).map { it.dir("resources") }

        @JvmStatic
        fun getKspCachesDir(project: Project, sourceSetName: String, target: String): Provider<Directory> =
            project.layout.buildDirectory.dir("kspCaches/$target/$sourceSetName")
    }

    private lateinit var kspConfigurations: KspConfigurations

    private val androidComponentCache = ConcurrentHashMap<String, Component>()

    override fun apply(target: Project) {
        checkMinimumGradleVersion()
        target.plugins.withType(KotlinBasePlugin::class.java).configureEach {
            checkMinimumKgpVersion(KotlinToolingVersion(target.getKotlinPluginVersion()))
        }

        val ksp = target.extensions.create("ksp", KspExtension::class.java)
        ksp.useKsp2.convention(
            target.providers
                .gradleProperty("ksp.useKSP2")
                .map { it.toBoolean() }
                .orElse(true)
        )
        kspConfigurations = KspConfigurations(target)
        registry.register(KspModelBuilder())

        listOf(agpBasePluginId, agpKmpPluginId).forEach { pluginId ->
            target.plugins.withId(pluginId) {
                val componentsExtension =
                    target.extensions.findByType(com.android.build.api.variant.AndroidComponentsExtension::class.java)
                        ?: throw GradleException("Could not find the Android Gradle Plugin (AGP) extension.")

                checkMinimumAgpVersion(componentsExtension.pluginVersion)
                val selector = componentsExtension.selector().all()
                componentsExtension.onVariants(selector) { variant ->
                    for (component in variant.components) {
                        androidComponentCache.computeIfAbsent(component.name) {
                            component
                        }
                    }
                }
            }
        }
    }

    override fun isApplicable(kotlinCompilation: KotlinCompilation<*>): Boolean {
        val project = kotlinCompilation.target.project
        val useKsp2 = project.extensions.getByType(KspExtension::class.java).useKsp2.get()

        if (useKsp2.not()) {
            throw RuntimeException(
                "KSP1 is no longer available. Please use KSP2 instead and do not explicitly set ksp.useKsp2 to false " +
                    "via the DSL or the Gradle property. " +
                    "The ksp.useKSP2 property will be removed in the future."
            )
        }
        return true
    }

    override fun applyToCompilation(kotlinCompilation: KotlinCompilation<*>): Provider<List<SubpluginOption>> {
        val project = kotlinCompilation.target.project
        val kotlinCompileProvider: TaskProvider<AbstractKotlinCompileTool<*>> =
            project.locateTask(kotlinCompilation.compileKotlinTaskName) ?: return project.provider { emptyList() }
        val kspExtension = project.extensions.getByType(KspExtension::class.java)
        if (kotlinCompileProvider.name == "compileKotlinMetadata") {
            return project.provider { emptyList() }
        }
        if ((kotlinCompilation as? KotlinSharedNativeCompilation)?.platformType == KotlinPlatformType.common) {
            return project.provider { emptyList() }
        }
        assert(kotlinCompileProvider.name.startsWith("compile"))
        val kspTaskName = kotlinCompileProvider.name.replaceFirst("compile", "ksp")
        val processorClasspath =
            project.configurations.maybeCreate("${kspTaskName}ProcessorClasspath").markResolvable()
        if (kotlinCompilation.platformType != KotlinPlatformType.androidJvm ||
            project.pluginManager.hasPlugin("kotlin-multiplatform")
        ) {
            val nonEmptyKspConfigurations =
                kspConfigurations.find(kotlinCompilation)
                    .filter { it.allDependencies.isNotEmpty() }
            processorClasspath.extendsFrom(*nonEmptyKspConfigurations.toTypedArray())
        }

        val target = kotlinCompilation.target.name
        val sourceSetName = kotlinCompilation.defaultSourceSet.name
        val classOutputDir = getKspClassOutputDir(project, sourceSetName, target)
        val javaOutputDir = getKspJavaOutputDir(project, sourceSetName, target)
        val kotlinOutputDir = getKspKotlinOutputDir(project, sourceSetName, target)
        val resourceOutputDir = getKspResourceOutputDir(project, sourceSetName, target)

        val kspClasspathCfg = project.configurations.maybeCreate(
            KSP_PLUGIN_CLASSPATH_CONFIGURATION_NAME
        ).markResolvable()
        project.dependencies.add(
            kspClasspathCfg.name,
            "$KSP_GROUP_ID:$KSP_API_ID:$KSP_VERSION"
        )

        val kspClasspathCfgNonEmbeddable = project.configurations.maybeCreate(
            KSP_PLUGIN_CLASSPATH_CONFIGURATION_NAME_NON_EMBEDDABLE
        ).markResolvable()
        project.dependencies.add(
            kspClasspathCfgNonEmbeddable.name,
            "$KSP_GROUP_ID:$KSP_API_ID:$KSP_VERSION"
        )

        // Create and configure KSP tasks.
        val kspClassOutput = project.files(classOutputDir)
        val kspTaskProvider = KspAATask.registerKspAATask(
            kotlinCompilation,
            kotlinCompileProvider,
            processorClasspath,
            kspExtension,
            kspClassOutput,
        )
        kspClassOutput.builtBy(kspTaskProvider)

        val isAndroidKmp = project.isAndroidKmpProject() &&
            kotlinCompilation is KotlinMultiplatformAndroidCompilation

        val generatedSources = arrayOf(
            project.files(kotlinOutputDir).builtBy(kspTaskProvider),
            project.files(javaOutputDir).builtBy(kspTaskProvider),
        )
        if (kotlinCompilation is KotlinCommonCompilation) {
            // Do not add generated sources to common source sets.
            // They will be observed by downstreams and violate current build scheme.
            kotlinCompileProvider.configure { it.source(*generatedSources) }
        } else {
            val skipAddingSources = (kotlinCompilation is KotlinJvmAndroidCompilation &&
                project.isAgpBuiltInKotlinUsed() && project.canUseInternalKspApis()) ||
                isAndroidKmp

            if (!skipAddingSources) {
                registerOutputWithKotlinSrcdirs(project, kotlinCompilation, kspTaskProvider, *generatedSources)
            }
        }

        kotlinCompileProvider.configure { kotlinCompile ->
            when (kotlinCompile) {
                is AbstractKotlinCompile<*> -> kotlinCompile.libraries.from(kspClassOutput)
                // is KotlinNativeCompile -> TODO: support binary generation?
            }
        }

        findJavaTaskForKotlinCompilation(kotlinCompilation)?.configure { javaCompile ->
            val generatedJavaSources = javaCompile.project.fileTree(javaOutputDir).builtBy(kspTaskProvider)
            generatedJavaSources.include("**/*.java")
            javaCompile.source(generatedJavaSources)
            javaCompile.classpath += project.files(classOutputDir)
        }

        val processResourcesTaskName =
            (kotlinCompilation as? KotlinCompilationWithResources)?.processResourcesTaskName ?: "processResources"
        project.locateTask<ProcessResources>(processResourcesTaskName)?.let { provider ->
            provider.configure { resourcesTask ->
                resourcesTask.from(project.files(resourceOutputDir).builtBy(kspTaskProvider))
            }
        }
        if (kotlinCompilation is KotlinJvmAndroidCompilation) {
            val component = androidComponentCache.get(kotlinCompilation.name)
            AndroidPluginIntegration.syncSourceSets(
                project = project,
                kotlinCompilation = kotlinCompilation,
                kspTaskProvider = kspTaskProvider,
                javaOutputDir = javaOutputDir,
                kotlinOutputDir = kotlinOutputDir,
                classOutputDir = classOutputDir,
                resourcesOutputDir = resourceOutputDir,
                androidComponent = component,
            )
            if (!kspConfigurations.allowAllTargetConfiguration &&
                project.pluginManager.hasPlugin("kotlin-multiplatform")
            ) {
                project.configurations.findByName("ksp")?.let { kspConfig ->
                    processorClasspath.setExtendsFrom(processorClasspath.extendsFrom.filter { it != kspConfig })
                }
            }
        }

        // The variant API in KMP runs after KotlinCompilerPluginSupportPlugin.applyToCompilation()
        // afterEvaluate is needed here to ensure the Variant API onVariants callback has run and populated the
        // androidComponentCache, before we attempt to query for the Component object
        project.afterEvaluate {
            if (project.isAndroidKmpProject() &&
                kotlinCompilation is KotlinMultiplatformAndroidCompilation
            ) {
                val component = androidComponentCache.get(kotlinCompilation.componentName)
                AndroidPluginIntegration.registerGeneratedSourcesKmp(
                    kspTaskProvider = kspTaskProvider,
                    androidComponent = component,
                )
            }
        }

        return project.provider { emptyList() }
    }

    private fun registerOutputWithKotlinSrcdirs(
        project: Project,
        kotlinCompilation: KotlinCompilation<*>,
        kspTaskProvider: TaskProvider<KspAATask>,
        vararg generatedSources: FileCollection
    ) {
        if (project.canUseGeneratedKotlinApi() && project.enableProjectIsolationCompatibleCodepath()) {
            kotlinCompilation.defaultSourceSet.generatedKotlin.srcDir(
                kspTaskProvider.map { task -> task.kspConfig.kotlinOutputDir }
            )
            kotlinCompilation.defaultSourceSet.generatedKotlin.srcDir(
                kspTaskProvider.map { task -> task.kspConfig.javaOutputDir }
            )
        } else {
            @Suppress("DEPRECATION")
            kotlinCompilation.defaultSourceSet.kotlin.srcDirs(*generatedSources)
        }
    }

    override fun getCompilerPluginId() = KSP_PLUGIN_ID
    override fun getPluginArtifact(): SubpluginArtifact =
        SubpluginArtifact(
            groupId = KSP_GROUP_ID,
            artifactId = KSP_API_ID,
            version = KSP_VERSION
        )
}

// Copied from kotlin-gradle-plugin, because they are internal.
internal inline fun <reified T : Task> Project.locateTask(name: String): TaskProvider<T>? =
    try {
        tasks.withType(T::class.java).named(name)
    } catch (e: UnknownTaskException) {
        null
    }

// Copied from kotlin-gradle-plugin, because they are internal.
internal fun findJavaTaskForKotlinCompilation(compilation: KotlinCompilation<*>): TaskProvider<out JavaCompile>? =
    when (compilation) {
        is KotlinJvmAndroidCompilation -> compilation.compileJavaTaskProvider
        is KotlinWithJavaCompilation<*, *> -> compilation.compileJavaTaskProvider
        is KotlinJvmCompilation -> compilation.compileJavaTaskProvider // may be null for Kotlin-only JVM target in MPP
        else -> null
    }

internal val artifactType = Attribute.of("artifactType", String::class.java)

internal fun maybeRegisterTransform(project: Project) {
    // Use the same flag with KAPT, so as to share the same transformation in case KAPT and KSP are both enabled.
    if (!project.extensions.extraProperties.has("KaptStructureTransformAdded")) {
        project.dependencies.registerTransform(StructureTransformAction::class.java) { transformSpec ->
            transformSpec.from.attribute(artifactType, "jar")
            transformSpec.to.attribute(artifactType, CLASS_STRUCTURE_ARTIFACT_TYPE)
        }

        project.dependencies.registerTransform(StructureTransformAction::class.java) { transformSpec ->
            transformSpec.from.attribute(artifactType, "directory")
            transformSpec.to.attribute(artifactType, CLASS_STRUCTURE_ARTIFACT_TYPE)
        }

        project.extensions.extraProperties["KaptStructureTransformAdded"] = true
    }
}

internal fun getClassStructureFiles(
    project: Project,
    libraries: ConfigurableFileCollection,
): FileCollection {
    maybeRegisterTransform(project)

    val classStructureIfIncremental = project.configurations.detachedConfiguration(
        project.dependencies.create(project.files(project.provider { libraries }))
    ).markResolvable()

    return classStructureIfIncremental.incoming.artifactView { viewConfig ->
        viewConfig.attributes.attribute(artifactType, CLASS_STRUCTURE_ARTIFACT_TYPE)
    }.files
}

// Reuse Kapt's infrastructure to compute affected names in classpath.
// This is adapted from KaptTask.findClasspathChanges.
internal fun findClasspathChanges(
    changes: SourcesChanges,
    cacheDir: File,
    allDataFiles: Set<File>,
    libs: List<File>,
    processorCP: List<File>,
    logger: Logger,
): KaptClasspathChanges {
    cacheDir.mkdirs()

    val changedFiles =
        (changes as? SourcesChanges.Known)?.let { it.modifiedFiles + it.removedFiles }?.toSet() ?: allDataFiles

    val loadedPrevious = if (changes is SourcesChanges.Unknown) {
        // On a non-incremental run the previous snapshot is unused
        ClasspathSnapshot.ClasspathSnapshotFactory.getEmptySnapshot()
    } else {
        try {
            ClasspathSnapshot.ClasspathSnapshotFactory.loadFrom(cacheDir)
        } catch (e: Exception) {
            // A corrupted or incompatible snapshot fails to deserialize.
            logger.warn(
                "[ksp] Could not read the previous classpath snapshot in $cacheDir ($e). " +
                    "Performing a full rebuild."
            )
            logger.info("[ksp] Classpath snapshot read failure", e)
            // An empty snapshot makes the classpath diff unknown and triggers a full cache rebuild.
            ClasspathSnapshot.ClasspathSnapshotFactory.getEmptySnapshot()
        }
    }
    val previousDataFiles = loadedPrevious.getAllDataFiles()
    val previousAndCurrentDataFiles = lazy { previousDataFiles + allDataFiles }
    val allChangesRecognized = changedFiles.all {
        val extension = it.extension
        if (extension.isEmpty() || extension == "kt" || extension == "java" || extension == "jar" ||
            extension == "class"
        ) {
            return@all true
        }
        // if not a directory, Java source file, jar, or class, it has to be a structure file, in order to understand changes
        it in previousAndCurrentDataFiles.value
    }
    // ClasspathSnapshot.diff checks that both snapshots have the same number of structure files, which can
    // diverge even when `libs` is unchanged (e.g. identical transform outputs collapsing in `allDataFiles`,
    // or a classpath directory appearing/disappearing). Fall back to a full rebuild in that case.
    val hasMatchingDataFileCount = previousDataFiles.size == allDataFiles.size
    if (allChangesRecognized && !hasMatchingDataFileCount && previousDataFiles.isNotEmpty()) {
        logger.info(
            "[ksp] Classpath snapshot data file count changed " +
                "(${previousDataFiles.size} -> ${allDataFiles.size}). Performing a full rebuild."
        )
    }
    val previousSnapshot = if (allChangesRecognized && hasMatchingDataFileCount) {
        loadedPrevious
    } else {
        ClasspathSnapshot.ClasspathSnapshotFactory.getEmptySnapshot()
    }

    val currentSnapshot =
        ClasspathSnapshot.ClasspathSnapshotFactory.createCurrent(
            cacheDir,
            libs,
            processorCP,
            allDataFiles
        )

    val classpathChanges = currentSnapshot.diff(previousSnapshot, changedFiles)
    if (classpathChanges is KaptClasspathChanges.Unknown || changes is SourcesChanges.Unknown) {
        cacheDir.deleteRecursively()
        cacheDir.mkdirs()
    } else if (
        allDataFiles == previousDataFiles &&
        changedFiles.none { it in allDataFiles }
    ) {
        // KaptClasspathChanges is sealed (Known/Unknown), so here it is Known: Kapt verified that
        // all snapshot files loaded, both ordered classpaths match, and every structure file entry
        // was reused unchanged, so rewriting the snapshot would be a no-op.
        return classpathChanges
    }
    currentSnapshot.writeToCache()

    return classpathChanges
}

internal fun getCPChanges(
    inputChanges: InputChanges,
    incrementalProps: List<FileCollection>,
    cacheDir: File,
    classpathStructure: FileCollection,
    libraries: FileCollection,
    processorCP: FileCollection,
    logger: Logger,
): List<String> {
    val apClasspath = processorCP.files.toList()
    val changedFiles = if (!inputChanges.isIncremental) {
        SourcesChanges.Unknown
    } else {
        incrementalProps.fold(mutableListOf<File>() to mutableListOf<File>()) { (modified, removed), prop ->
            inputChanges.getFileChanges(prop).forEach {
                when (it.changeType) {
                    ChangeType.ADDED, ChangeType.MODIFIED -> modified.add(it.file)
                    ChangeType.REMOVED -> removed.add(it.file)
                }
            }
            modified to removed
        }.run {
            SourcesChanges.Known(first, second)
        }
    }
    val classpathChanges = findClasspathChanges(
        changedFiles,
        cacheDir,
        classpathStructure.files,
        libraries.files.toList(),
        apClasspath,
        logger,
    )
    return if (classpathChanges is KaptClasspathChanges.Known) {
        classpathChanges.names.map {
            it.replace('/', '.').replace('$', '.')
        }
    } else {
        emptyList()
    }
}

internal fun Configuration.markResolvable(): Configuration = apply {
    isCanBeResolved = true
    isCanBeConsumed = false
}

/**
 * A [SubpluginOption] that returns the joined path for files in the given [fileCollection].
 */
internal class FileCollectionSubpluginOption(
    key: String,
    val fileCollection: FileCollection
) : SubpluginOption(
    key = key,
    lazyValue = lazy {
        val files = fileCollection.files
        files.joinToString(File.pathSeparator) { it.normalize().absolutePath }
    }
) {
    companion object {
        fun create(
            name: String,
            classpath: Configuration
        ): FileCollectionSubpluginOption {
            return FileCollectionSubpluginOption(
                key = name,
                fileCollection = classpath.incoming.artifactView { }.files
            )
        }
    }
}

internal fun FileCollection.nonSelfDeps(selfTaskName: String): List<Task> =
    buildDependencies.getDependencies(null).filterNot {
        it.name == selfTaskName
    }

internal fun getKaptGeneratedClassesDir(project: Project, sourceSetName: String) =
    Kapt3GradleSubplugin.getKaptGeneratedClassesDir(project, sourceSetName)

private fun Project.isAndroidKmpProject(): Boolean {
    return project.pluginManager.hasPlugin("kotlin-multiplatform") &&
        project.pluginManager.hasPlugin("com.android.kotlin.multiplatform.library")
}
