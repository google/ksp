/*
 * Copyright 2022 Google LLC
 * Copyright 2010-2022 JetBrains s.r.o. and Kotlin Programming Language contributors.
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

@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package com.google.devtools.ksp.impl

import com.google.devtools.ksp.ApiFeatures
import com.google.devtools.ksp.common.AnyChanges
import com.google.devtools.ksp.common.ClasspathReads
import com.google.devtools.ksp.common.IntelliJManager
import com.google.devtools.ksp.common.KSObjectCacheManager
import com.google.devtools.ksp.common.KotlinCoreProjectEnvironmentManager
import com.google.devtools.ksp.common.ReadTrackingJvmDependenciesIndex
import com.google.devtools.ksp.common.ReadTrackingPackagePartProvider
import com.google.devtools.ksp.common.impl.AAResolutionStrategy
import com.google.devtools.ksp.common.impl.CodeGeneratorImpl
import com.google.devtools.ksp.common.impl.JsPlatformInfoImpl
import com.google.devtools.ksp.common.impl.JvmPlatformInfoImpl
import com.google.devtools.ksp.common.impl.NativePlatformInfoImpl
import com.google.devtools.ksp.common.impl.PsiResolutionStrategy
import com.google.devtools.ksp.common.impl.UnknownPlatformInfoImpl
import com.google.devtools.ksp.impl.symbol.kotlin.Deferrable
import com.google.devtools.ksp.impl.symbol.kotlin.KSFileImpl
import com.google.devtools.ksp.impl.symbol.kotlin.KSFileJavaImpl
import com.google.devtools.ksp.impl.symbol.kotlin.Restorable
import com.google.devtools.ksp.impl.symbol.kotlin.analyze
import com.google.devtools.ksp.processing.*
import com.google.devtools.ksp.standalone.IncrementalGlobalSearchScope
import com.google.devtools.ksp.standalone.IncrementalJavaFileManager
import com.google.devtools.ksp.standalone.IncrementalKotlinDeclarationProviderFactory
import com.google.devtools.ksp.standalone.IncrementalKotlinPackageProviderFactory
import com.google.devtools.ksp.standalone.JvmDependenciesPackageIndex
import com.google.devtools.ksp.standalone.KspStandaloneDirectInheritorsProvider
import com.google.devtools.ksp.standalone.buildKspLibraryModule
import com.google.devtools.ksp.standalone.buildKspSdkModule
import com.google.devtools.ksp.standalone.buildKspSourceModule
import com.google.devtools.ksp.symbol.KSFile
import com.google.devtools.ksp.symbol.KSNode
import com.google.devtools.ksp.symbol.Origin
import com.intellij.core.CoreApplicationEnvironment
import com.intellij.diagnostic.PluginException
import com.intellij.diagnostic.PluginProblemReporter
import com.intellij.mock.MockProject
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.PackageIndex
import com.intellij.openapi.vfs.StandardFileSystems
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFileSystemItem
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiTreeChangeAdapter
import com.intellij.psi.PsiTreeChangeListener
import com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaIdeApi
import org.jetbrains.kotlin.analysis.api.KaImplementationDetail
import org.jetbrains.kotlin.analysis.api.KaPlatformInterface
import org.jetbrains.kotlin.analysis.api.fir.utils.KaFirCacheCleaner
import org.jetbrains.kotlin.analysis.api.platform.KotlinMessageBusProvider
import org.jetbrains.kotlin.analysis.api.platform.KotlinPlatformSettings
import org.jetbrains.kotlin.analysis.api.platform.KotlinProjectMessageBusProvider
import org.jetbrains.kotlin.analysis.api.platform.declarations.*
import org.jetbrains.kotlin.analysis.api.platform.lifetime.KotlinAlwaysAccessibleLifetimeTokenFactory
import org.jetbrains.kotlin.analysis.api.platform.lifetime.KotlinLifetimeTokenFactory
import org.jetbrains.kotlin.analysis.api.platform.modification.KotlinModificationTrackerFactory
import org.jetbrains.kotlin.analysis.api.platform.modification.publishGlobalSourceModuleStateModificationEvent
import org.jetbrains.kotlin.analysis.api.platform.packages.KotlinPackagePartProviderFactory
import org.jetbrains.kotlin.analysis.api.platform.packages.KotlinPackageProviderFactory
import org.jetbrains.kotlin.analysis.api.platform.permissions.KotlinAnalysisPermissionOptions
import org.jetbrains.kotlin.analysis.api.platform.resolution.KaResolutionActivityTracker
import org.jetbrains.kotlin.analysis.api.projectStructure.KaModule
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.resolve.extensions.KaResolveExtensionProvider
import org.jetbrains.kotlin.analysis.api.standalone.KotlinStaticPackagePartProviderFactory
import org.jetbrains.kotlin.analysis.api.standalone.base.KotlinStandalonePlatformSettings
import org.jetbrains.kotlin.analysis.api.standalone.base.declarations.KotlinStandaloneAnnotationsResolverFactory
import org.jetbrains.kotlin.analysis.api.standalone.base.declarations.KotlinStandaloneDeclarationProviderMerger
import org.jetbrains.kotlin.analysis.api.standalone.base.modification.KotlinStandaloneModificationTrackerFactory
import org.jetbrains.kotlin.analysis.api.standalone.base.permissions.KotlinStandaloneAnalysisPermissionOptions
import org.jetbrains.kotlin.analysis.api.standalone.base.projectStructure.FirStandaloneServiceRegistrar
import org.jetbrains.kotlin.analysis.api.standalone.base.projectStructure.StandaloneProjectFactory
import org.jetbrains.kotlin.analysis.low.level.api.fir.api.getResolutionFacade
import org.jetbrains.kotlin.analysis.low.level.api.fir.lazy.resolve.LLFirResolutionActivityTracker
import org.jetbrains.kotlin.analysis.project.structure.builder.KtModuleBuilder
import org.jetbrains.kotlin.analysis.project.structure.builder.KtModuleProviderBuilder
import org.jetbrains.kotlin.cli.jvm.compiler.CliMetadataFinderFactory
import org.jetbrains.kotlin.cli.jvm.compiler.CliVirtualFileFinderFactory
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreProjectEnvironment
import org.jetbrains.kotlin.cli.jvm.compiler.setupIdeaStandaloneExecution
import org.jetbrains.kotlin.cli.jvm.index.JvmDependenciesDynamicCompoundIndex
import org.jetbrains.kotlin.cli.jvm.index.JvmDependenciesIndex
import org.jetbrains.kotlin.config.ApiVersion
import org.jetbrains.kotlin.config.JvmTarget
import org.jetbrains.kotlin.config.KotlinCompilerVersion
import org.jetbrains.kotlin.config.LanguageFeature
import org.jetbrains.kotlin.config.LanguageVersion
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.jetbrains.kotlin.diagnostics.KtRegisteredDiagnosticFactoriesStorage
import org.jetbrains.kotlin.fir.session.registerResolveComponents
import org.jetbrains.kotlin.load.kotlin.MetadataFinderFactory
import org.jetbrains.kotlin.load.kotlin.PackagePartProvider
import org.jetbrains.kotlin.load.kotlin.VirtualFileFinderFactory
import org.jetbrains.kotlin.platform.CommonPlatforms
import org.jetbrains.kotlin.platform.JsPlatform
import org.jetbrains.kotlin.platform.TargetPlatform
import org.jetbrains.kotlin.platform.js.JsPlatforms
import org.jetbrains.kotlin.platform.jvm.JdkPlatform
import org.jetbrains.kotlin.platform.jvm.JvmPlatforms
import org.jetbrains.kotlin.platform.konan.NativePlatform
import org.jetbrains.kotlin.platform.konan.NativePlatforms
import org.jetbrains.kotlin.platform.wasm.WasmPlatforms
import org.jetbrains.kotlin.psi.KtFile
import java.io.File
import java.nio.file.Path
import java.util.function.Supplier

/**
 * Runs symbol processors over the sources described by [kspConfig].
 *
 * [processorProviders] is called when processing starts, or when [symbolProcessorProviders] is first read, and not
 * again once it has returned. Unless [symbolProcessorProviders] is read, it isn't called at all when an incremental run
 * has nothing to process, so callers can defer loading processors and any work that only processing needs.
 */
@OptIn(KaPlatformInterface::class)
@Suppress("UnstableApiUsage")
class KotlinSymbolProcessing(
    val kspConfig: KSPConfig,
    processorProviders: Supplier<List<SymbolProcessorProvider>>,
    val logger: KSPLogger
) {
    constructor(
        kspConfig: KSPConfig,
        symbolProcessorProviders: List<SymbolProcessorProvider>,
        logger: KSPLogger,
    ) : this(kspConfig, Supplier { symbolProcessorProviders }, logger)

    val symbolProcessorProviders: List<SymbolProcessorProvider> by lazy { processorProviders.get() }

    enum class ExitCode(
        val code: Int
    ) {
        OK(0),

        // Whenever there are some error messages.
        PROCESSING_ERROR(1),

        // Let exceptions pop through to the caller. Don't catch and convert them to, e.g., INTERNAL_ERROR.
    }

    init {
        // We depend on swing (indirectly through PSI or something), so we want to declare headless mode,
        // to avoid accidentally starting the UI thread. But, don't set it if it was set externally.
        if (System.getProperty("java.awt.headless") == null) {
            System.setProperty("java.awt.headless", "true")
        }
    }

    @OptIn(KaExperimentalApi::class, KaImplementationDetail::class, KaIdeApi::class)
    private fun createAASession(
        kotlinCoreProjectEnvironment: KotlinCoreProjectEnvironment,
        classpathReads: ClasspathReads?,
    ): Pair<MockProject, List<KaModule>> {
        val project: MockProject = kotlinCoreProjectEnvironment.project

        @Suppress("UnstableApiUsage")
        CoreApplicationEnvironment.registerExtensionPoint(
            project.extensionArea,
            KaResolveExtensionProvider.EP_NAME.name,
            KaResolveExtensionProvider::class.java
        )

        // replaces buildKtModuleProviderByCompilerConfiguration(compilerConfiguration)
        val projectStructureProvider = KtModuleProviderBuilder(
            kotlinCoreProjectEnvironment.environment, project
        ).apply {
            val platform = when (kspConfig) {
                is KSPJvmConfig -> {
                    val jvmTarget = JvmTarget.fromString(kspConfig.jvmTarget) ?: JvmTarget.DEFAULT
                    JvmPlatforms.jvmPlatformByTargetVersion(jvmTarget)
                }

                is KSPJsConfig -> when (kspConfig.backend) {
                    "WASM" -> WasmPlatforms.wasmJs
                    "JS" -> JsPlatforms.defaultJsPlatform
                    else -> throw IllegalArgumentException("Unknown JS backend: ${kspConfig.backend}")
                }

                is KSPNativeConfig -> NativePlatforms.nativePlatformByTargetNames(listOf(kspConfig.targetName))
                is KSPCommonConfig -> CommonPlatforms.defaultCommonPlatform
                else -> throw IllegalArgumentException("Unknown platform for config: $kspConfig")
            }

            fun KtModuleBuilder.addModuleDependencies(moduleName: String) {
                val libraryRoots = kspConfig.libraries.map { it.toPath() }
                addRegularDependency(buildKspLibraryModule("Libraries for $moduleName", platform, libraryRoots))

                val friendRoots = kspConfig.friends.map { it.toPath() }
                addFriendDependency(buildKspLibraryModule("Friends of $moduleName", platform, friendRoots))

                if (kspConfig is KSPJvmConfig && kspConfig.jdkHome != null) {
                    val jdkHome = kspConfig.jdkHome!!.toPath()
                    addRegularDependency(buildKspSdkModule("JDK for $moduleName", platform, jdkHome))
                }
            }

            // Single file java source roots are added in reinitJavaFileManager() later.
            buildKspSourceModule(allSourceRoots().map { it.toPath() }) {
                val languageVersion = LanguageVersion.fromFullVersionString(kspConfig.languageVersion)!!
                val apiVersion = LanguageVersion.fromFullVersionString(kspConfig.apiVersion)!!
                languageVersionSettings = LanguageVersionSettingsImpl(
                    languageVersion,
                    ApiVersion.createByLanguageVersion(apiVersion),
                    specificFeatures = mapOf(
                        LanguageFeature.AnnotationDefaultTargetMigrationWarning to LanguageFeature.State.ENABLED,
                        LanguageFeature.PropertyParamAnnotationDefaultTargetMode to LanguageFeature.State.ENABLED
                    )
                )

                this.platform = platform
                this.moduleName = kspConfig.moduleName

                addModuleDependencies(moduleName)
            }.apply(::addModule)

            this.platform = platform
        }.build()

        // register services and build session
        val ktModuleProviderImpl = projectStructureProvider
        val modules = ktModuleProviderImpl.allModules
        val allSourceFiles = ktModuleProviderImpl.allSourceFiles
        StandaloneProjectFactory.registerServicesForProjectEnvironment(
            kotlinCoreProjectEnvironment,
            projectStructureProvider,
        )
        val ktFiles = allSourceFiles.filterIsInstance<KtFile>()
        val libraryRoots = StandaloneProjectFactory.getAllBinaryRoots(modules, kotlinCoreProjectEnvironment.environment)
        val createPackagePartProvider =
            StandaloneProjectFactory.createPackagePartsProvider(
                libraryRoots,
            )

        kotlinCoreProjectEnvironment.registerApplicationServices(
            org.jetbrains.kotlin.analysis.api.permissions.KaAnalysisPermissionRegistry::class.java,
            org.jetbrains.kotlin.analysis.api.impl.base.permissions.KaBaseAnalysisPermissionRegistry::class.java
        )
        kotlinCoreProjectEnvironment.registerApplicationServices(
            KotlinAnalysisPermissionOptions::class.java,
            KotlinStandaloneAnalysisPermissionOptions::class.java
        )
        kotlinCoreProjectEnvironment.registerApplicationServices(
            KaResolutionActivityTracker::class.java,
            LLFirResolutionActivityTracker::class.java
        )

        kotlinCoreProjectEnvironment.registerApplicationServices(
            PluginProblemReporter::class.java,
            PluginProblemReporter { message, cause, _ ->
                PluginException(message, cause, null)
            }::class.java
        )

        registerProjectServices(
            kotlinCoreProjectEnvironment,
            ktFiles,
            createPackagePartProvider,
            libraryRoots.map { it.file }.distinct(),
            classpathReads,
        )

        CoreApplicationEnvironment.registerExtensionPoint(
            project.extensionArea, PsiTreeChangeListener.EP.name, PsiTreeChangeAdapter::class.java
        )
        return Pair(
            kotlinCoreProjectEnvironment.project,
            modules
        )
    }

    private fun <T> KotlinCoreProjectEnvironment.registerApplicationServices(
        serviceInterface: Class<T>,
        serviceImplementation: Class<out T>
    ) {
        val application = environment.application
        if (application.getServiceIfCreated(serviceInterface) == null) {
            KotlinCoreEnvironment.underApplicationLock {
                if (application.getServiceIfCreated(serviceInterface) == null) {
                    application.registerService(serviceInterface, serviceImplementation)
                }
            }
        }
    }

    // TODO: org.jetbrains.kotlin.analysis.providers.impl.KotlinStatic*
    private fun registerProjectServices(
        kotlinCoreProjectEnvironment: KotlinCoreProjectEnvironment,
        ktFiles: List<KtFile>,
        packagePartProvider: (GlobalSearchScope) -> PackagePartProvider,
        libraryRoots: List<VirtualFile>,
        classpathReads: ClasspathReads?,
    ) {
        val project = kotlinCoreProjectEnvironment.project
        project.apply {
            registerService(
                KotlinMessageBusProvider::class.java,
                KotlinProjectMessageBusProvider::class.java
            )
            FirStandaloneServiceRegistrar.registerProjectServices(project)
            FirStandaloneServiceRegistrar.registerProjectExtensionPoints(project)
            FirStandaloneServiceRegistrar.registerProjectModelServices(
                project,
                kotlinCoreProjectEnvironment.parentDisposable
            )

            registerService(
                KotlinModificationTrackerFactory::class.java,
                KotlinStandaloneModificationTrackerFactory::class.java
            )
            registerService(
                KotlinLifetimeTokenFactory::class.java,
                KotlinAlwaysAccessibleLifetimeTokenFactory::class.java
            )

            // Despite being a static implementation, this is only used by IDE tests
            registerService(
                KotlinAnnotationsResolverFactory::class.java,
                KotlinStandaloneAnnotationsResolverFactory(project, ktFiles)
            )
            registerService(
                KotlinDeclarationProviderFactory::class.java,
                IncrementalKotlinDeclarationProviderFactory(this, kotlinCoreProjectEnvironment.environment)
            )
            registerService(
                KotlinDirectInheritorsProvider::class.java,
                KspStandaloneDirectInheritorsProvider::class.java
            )
            registerService(
                KotlinDeclarationProviderMerger::class.java,
                KotlinStandaloneDeclarationProviderMerger(this)
            )
            // Package provider factory requires binary library roots to discover packages
            // declared in precompiled KLIBs (e.g. for Kotlin/Native and JS/Wasm targets).
            registerService(
                KotlinPackageProviderFactory::class.java,
                IncrementalKotlinPackageProviderFactory(project, libraryRoots)
            )

            registerService(
                KotlinPackagePartProviderFactory::class.java,
                KotlinStaticPackagePartProviderFactory(
                    if (classpathReads != null) {
                        { scope -> ReadTrackingPackagePartProvider(packagePartProvider(scope), classpathReads) }
                    } else {
                        packagePartProvider
                    }
                )
            )

            registerService(
                KotlinPlatformSettings::class.java,
                KotlinStandalonePlatformSettings()
            )
            // replace KaFirStopWorldCacheCleaner with no op implementation
            @OptIn(KaImplementationDetail::class)
            registerService(KaFirCacheCleaner::class.java, NoOpCacheCleaner::class.java)

            if (kspConfig is KSPJvmConfig) {
                val rootsIndex = JvmDependenciesDynamicCompoundIndex(true)
                val kotlinClassIndex: JvmDependenciesIndex = classpathReads?.let {
                    ReadTrackingJvmDependenciesIndex(rootsIndex, it, ignorePackageParts = true)
                } ?: rootsIndex
                val javaClassIndex: JvmDependenciesIndex = classpathReads?.let {
                    ReadTrackingJvmDependenciesIndex(rootsIndex, it, ignorePackageParts = false)
                } ?: rootsIndex
                val fileFinderFactory = CliVirtualFileFinderFactory(kotlinClassIndex, false, null)
                // VirtualFileFinderFactory, MetadataFinderFactory, and PackageIndex are already
                // registered during project environment creation with separate indices, so we use
                // replaceService to point them at our own custom rootsIndex. Replacing them here is
                // safe because consumers look up these services lazily when analysis begins in
                // execute(), and all classpath/source roots are indexed in rootsIndex.
                replaceService(VirtualFileFinderFactory::class.java, fileFinderFactory)
                replaceService(
                    MetadataFinderFactory::class.java,
                    CliMetadataFinderFactory(fileFinderFactory)
                )
                replaceService(PackageIndex::class.java, JvmDependenciesPackageIndex(rootsIndex))
                registerService(
                    IncrementalJavaFileManager::class.java,
                    IncrementalJavaFileManager(
                        kotlinCoreProjectEnvironment,
                        rootsIndex,
                        javaClassIndex
                    )
                )
            }
        }
    }

    @OptIn(KaExperimentalApi::class)
    private fun prepareAllKSFiles(
        kotlinCoreProjectEnvironment: KotlinCoreProjectEnvironment,
        modules: List<KaModule>,
        javaFileManager: IncrementalJavaFileManager?,
    ): List<KSFile> {
        val project = kotlinCoreProjectEnvironment.project
        val ktFiles = mutableSetOf<KtFile>()
        val javaFiles = mutableSetOf<PsiJavaFile>()
        modules.filterIsInstance<KaSourceModule>().forEach { kaSourceModule ->
            kaSourceModule.psiRoots.forEach { psiRoot ->
                when (psiRoot) {
                    is KtFile -> ktFiles.add(psiRoot)
                    is PsiJavaFile -> if (javaFileManager != null) javaFiles.add(psiRoot)
                }
            }
        }

        // Update Kotlin providers for newly generated source files.
        (
            project.getService(
                KotlinDeclarationProviderFactory::class.java
            ) as IncrementalKotlinDeclarationProviderFactory
            ).update(ktFiles)
        (
            project.getService(
                KotlinPackageProviderFactory::class.java
            ) as IncrementalKotlinPackageProviderFactory
            ).update(ktFiles)

        javaFileManager?.initialize(modules, javaFiles)

        return ktFiles.map { analyze { KSFileImpl.getCached(it.symbol) } } +
            javaFiles.map { KSFileJavaImpl.getCached(it) }
    }

    private fun prepareNewKSFiles(
        kotlinCoreProjectEnvironment: KotlinCoreProjectEnvironment,
        javaFileManager: IncrementalJavaFileManager?,
        newKotlinFiles: List<File>,
        newJavaFiles: List<File>,
    ): List<KSFile> {
        val project = kotlinCoreProjectEnvironment.project
        val ktFiles = getPsiFilesFromPaths<KtFile>(
            project,
            newKotlinFiles.map { it.toPath() }.toSet()
        ).toSet()
        val javaFiles = if (javaFileManager != null) {
            getPsiFilesFromPaths<PsiJavaFile>(
                project,
                newJavaFiles.map { it.toPath() }.toSet()
            ).toSet()
        } else emptySet()

        // Add new files to content scope.
        val contentScope = ResolverAAImpl.ktModule.contentScope as IncrementalGlobalSearchScope
        contentScope.addAll(ktFiles.map { it.virtualFile })
        contentScope.addAll(javaFiles.map { it.virtualFile })

        // Update Kotlin providers for newly generated source files.
        (
            project.getService(
                KotlinDeclarationProviderFactory::class.java
            ) as IncrementalKotlinDeclarationProviderFactory
            ).update(ktFiles)
        (
            project.getService(
                KotlinPackageProviderFactory::class.java
            ) as IncrementalKotlinPackageProviderFactory
            ).update(ktFiles)

        // Update Java providers for newly generated source files.
        javaFileManager?.add(javaFiles)

        return ktFiles.map { analyze { KSFileImpl.getCached(it.symbol) } } +
            javaFiles.map { KSFileJavaImpl.getCached(it) }
    }

    private fun allSourceRoots(): List<File> = buildList {
        addAll(kspConfig.sourceRoots)
        addAll(kspConfig.commonSourceRoots)
        if (kspConfig is KSPJvmConfig) {
            addAll(kspConfig.javaSourceRoots)
        }
    }

    // The files that prepareAllKSFiles would see, without creating a session. Only used for logging.
    private fun listAllSourceFiles(): List<File> {
        val isJvm = kspConfig is KSPJvmConfig
        return allSourceRoots().flatMap { root ->
            root.walkTopDown().filter {
                val ext = it.extension.lowercase()
                it.isFile && (ext == "kt" || ext == "kts" || (isJvm && ext == "java"))
            }
        }.distinct()
    }

    // TODO: performance
    @OptIn(KaImplementationDetail::class)
    fun execute(): ExitCode {
        val logger = object : KSPLogger by logger {
            var hasError: Boolean = false

            override fun error(message: String, symbol: KSNode?) {
                hasError = true
                logger.error(message, symbol)
            }

            override fun warn(message: String, symbol: KSNode?) {
                if (kspConfig.allWarningsAsErrors)
                    hasError = true
                logger.warn(message, symbol)
            }
        }

        val anyChangesWildcard = AnyChanges(kspConfig.projectBaseDir)
        val dualLookupTracker = DualLookupTracker()
        val incrementalContext = IncrementalContextAA(
            kspConfig.incremental,
            dualLookupTracker,
            File(anyChangesWildcard.filePath).relativeTo(kspConfig.projectBaseDir),
            kspConfig.incrementalContextLoggingOptions,
            kspConfig.projectBaseDir,
            kspConfig.cachesDir,
            kspConfig.outputBaseDir,
            kspConfig.modifiedSources,
            kspConfig.removedSources,
            kspConfig.changedClasses,
            trackClasspathReads = kspConfig.incremental && kspConfig is KSPJvmConfig,
        )
        if (incrementalContext.tryEarlyExitIfClean(::listAllSourceFiles)) {
            return ExitCode.OK
        }
        // Only after the early exit: a run with nothing to process needs neither the IDEA setup nor the processors.
        setupIdeaStandaloneExecution()
        val providers = incrementalContext.closeFilesOnException { symbolProcessorProviders }

        KotlinCoreProjectEnvironmentManager.withKotlinCoreProjectEnvironment { kotlinCoreProjectEnvironment ->
            try {
                val (project, modules) = createAASession(
                    kotlinCoreProjectEnvironment,
                    incrementalContext.classpathReads,
                )

                // Initializes it
                KSPCoreEnvironment(project)

                val psiManager = PsiManager.getInstance(project)
                // buildKspSourceModule ensures this is always a KaSourceModule
                ResolverAAImpl.ktModule = modules.single() as KaSourceModule
                ResolverAAImpl.kspConfig = kspConfig

                // Initializing environments
                val javaFileManager = if (kspConfig is KSPJvmConfig) {
                    project.getService(IncrementalJavaFileManager::class.java)
                } else {
                    null
                }

                val allKSFiles =
                    prepareAllKSFiles(kotlinCoreProjectEnvironment, modules, javaFileManager)
                val codeGenerator = CodeGeneratorImpl(
                    kspConfig.classOutputDir,
                    { if (kspConfig is KSPJvmConfig) kspConfig.javaOutputDir else kspConfig.kotlinOutputDir },
                    kspConfig.kotlinOutputDir,
                    kspConfig.resourceOutputDir,
                    kspConfig.projectBaseDir,
                    anyChangesWildcard,
                    allKSFiles,
                    kspConfig.incremental,
                    logger
                )

                var allDirtyKSFiles = incrementalContext.calcDirtyFiles(allKSFiles).toList()
                var newKSFiles = allDirtyKSFiles

                val targetPlatform = ResolverAAImpl.ktModule.targetPlatform
                val processorsRegisteredForUpcomingFeatures = mutableSetOf<SymbolProcessor>()
                val symbolProcessorEnvironment = SymbolProcessorEnvironment(
                    kspConfig.processorOptions,
                    kspConfig.languageVersion.toKotlinVersion(),
                    codeGenerator,
                    logger,
                    kspConfig.apiVersion.toKotlinVersion(),
                    KotlinCompilerVersion.getVersion().toKotlinVersion(),
                    targetPlatform.getPlatformInfo(kspConfig),
                    KotlinVersion(2, 0),
                    registerProcessorForNewFeatures = processorsRegisteredForUpcomingFeatures::add
                )

                // Load and instantiate processors
                val deferredSymbols = mutableMapOf<SymbolProcessor, List<Restorable>>()
                val processors = providers.map { provider ->
                    provider.create(symbolProcessorEnvironment).also { deferredSymbols[it] = mutableListOf() }
                }

                // Emit warning for processors not opted in to new features
                computeFeatureOptInWarnings(processors, processorsRegisteredForUpcomingFeatures)
                    .forEach { warning -> logger.info(warning, null) }

                fun dropCaches() {
                    IntelliJManager.maybeRunInWriteAction {
                        project.publishGlobalSourceModuleStateModificationEvent()
                        psiManager.dropPsiCaches()
                    }
                    KSObjectCacheManager.clear()
                }

                // Run processors until either
                // 1) there is an error
                // 2) there is no more new files.
                while (!logger.hasError) {
                    // FirSession in AA is created lazily. Getting it instantiates module providers, which requires source roots
                    // to be resolved. Therefore, due to the implementation, it has to be registered repeatedly after the files
                    // are created.
                    val firSession = ResolverAAImpl.ktModule.getResolutionFacade(project)
                    firSession.useSiteFirSession.registerResolveComponents(
                        KtRegisteredDiagnosticFactoriesStorage(),
                        dualLookupTracker
                    )

                    val resolutionStrategy =
                        if (kspConfig.experimentalPsiResolution)
                            PsiResolutionStrategy(newKSFiles, deferredSymbols)
                        else
                            AAResolutionStrategy(newKSFiles, deferredSymbols)

                    val resolver = ResolverAAImpl(
                        allDirtyKSFiles,
                        project,
                        incrementalContext,
                        resolutionStrategy,
                        processorsRegisteredForUpcomingFeatures
                    )
                    ResolverAAImpl.instance = resolver
                    ResolverAAImpl.instance.functionAsMemberOfCache = mutableMapOf()
                    ResolverAAImpl.instance.propertyAsMemberOfCache = mutableMapOf()

                    processors.forEach { processor ->
                        resolver.currentProcessor = processor
                        incrementalContext.closeFilesOnException {
                            deferredSymbols[processor] =
                                processor.process(resolver)
                                    .filter { it.origin == Origin.KOTLIN || it.origin == Origin.JAVA }
                                    .filterIsInstance<Deferrable>()
                                    .mapNotNull(Deferrable::defer)
                        }
                        if (!deferredSymbols.containsKey(processor) || deferredSymbols[processor]!!.isEmpty()) {
                            deferredSymbols.remove(processor)
                        }
                    }

                    val allKSFilesPointers = allDirtyKSFiles.filterIsInstance<Deferrable>().map { it.defer() }

                    if (logger.hasError || codeGenerator.generatedFile.isEmpty()) {
                        break
                    }

                    dropCaches()

                    newKSFiles = prepareNewKSFiles(
                        kotlinCoreProjectEnvironment,
                        javaFileManager,
                        codeGenerator.generatedFile.filter { it.extension.lowercase() == "kt" },
                        codeGenerator.generatedFile.filter { it.extension.lowercase() == "java" },
                    )
                    // Now that caches are dropped, KtSymbols and KS* are invalid. They need to be restored from deferred.
                    // Do not replace `!!` with `?.`. Implementations of KSFile in KSP2 must implement Deferrable and
                    // return non-null.
                    allDirtyKSFiles = allKSFilesPointers.map { it!!.restore() as KSFile } + newKSFiles
                    incrementalContext.registerGeneratedFiles(newKSFiles)
                    codeGenerator.closeFiles()
                }

                // Call onError() or finish()
                if (logger.hasError) {
                    runTypeCheck(newKSFiles, project, logger)
                    processors.forEach(SymbolProcessor::onError)
                } else {
                    processors.forEach(SymbolProcessor::finish)
                }

                if (!logger.hasError) {
                    if (kspConfig is KSPJvmConfig) {
                        incrementalContext.closeFilesOnException {
                            incrementalContext.recordLibraryTopLevelLookups(dualLookupTracker)
                        }
                    }
                    incrementalContext.updateCachesAndOutputs(
                        allDirtyKSFiles,
                        codeGenerator.outputs,
                        codeGenerator.sourceToOutputs
                    )
                } else {
                    incrementalContext.closeFiles()
                }

                dropCaches()
                codeGenerator.closeFiles()
            } finally {
                incrementalContext.closeFiles()
                KSObjectCacheManager.clear()
                ResolverAAImpl.tearDown()
                KSPCoreEnvironment.tearDown()
            }
        }

        return if (logger.hasError) ExitCode.PROCESSING_ERROR else ExitCode.OK
    }

    private fun computeDisabledApiFeatures(apiFeatures: ApiFeatures): List<String> = buildList {
        if (!apiFeatures.enableBackingFields) {
            add(ApiFeatures::enableBackingFields.name)
        }
        if (!apiFeatures.enableContextParameters) {
            add(ApiFeatures::enableContextParameters.name)
        }
    }

    private fun computeFeatureOptInWarnings(
        processors: List<SymbolProcessor>,
        processorsRegisteredForUpcomingFeatures: Set<SymbolProcessor>
    ): List<String> = buildList {
        for (processor in processors) {
            val processorName = processor::class.qualifiedName ?: processor::class.simpleName
            val disabledFeatures = computeDisabledApiFeatures(processor.apiFeatures)
            if (processor in processorsRegisteredForUpcomingFeatures) {
                add(
                    "Processor '$processorName' " +
                        "opted in for upcoming features via 'SymbolProcessorEnvironment.registerProcessorForNewFeatures'. " +
                        "Note that 'SymbolProcessorEnvironment.registerProcessorForNewFeatures' is deprecated; " +
                        "processors should instead migrate to configuring 'SymbolProcessor.apiFeatures'."
                )
            } else if (!processor.apiFeatures.enableBackingFields && !processor.apiFeatures.enableContextParameters) {
                add(
                    "Processor '$processorName' " +
                        "has not opted in for upcoming features yet. " +
                        "It might break in a future version of KSP. " +
                        "To fix this, please update the processor to a version that is " +
                        "compatible with upcoming features."
                )
                add(
                    "Note that 'SymbolProcessorEnvironment.registerProcessorForNewFeatures' is deprecated; " +
                        "processors should instead migrate to configuring 'SymbolProcessor.apiFeatures'."
                )
            }
            if (disabledFeatures.isNotEmpty()) {
                add(
                    "Processor '$processorName' " +
                        "has not enabled the following API features: ${disabledFeatures.joinToString(", ")}. " +
                        "It might break in a future version of KSP. " +
                        "To fix this, please configure the set of 'apiFeatures' in 'SymbolProcessorProvider' " +
                        "when creating the 'SymbolProcessor' (e.g., using 'buildApiFeatures'). " +
                        "Processors should eventually enable all features in 'ApiFeatures'."
                )
            }
        }
    }

    companion object {
        private fun List<KSFile>.toKtFiles(project: Project): List<KtFile> =
            getPsiFilesFromPaths<KtFile>(project, this.toPathSet())

        private fun List<KSFile>.toPsiJavaFiles(project: Project): List<PsiJavaFile> =
            getPsiFilesFromPaths<PsiJavaFile>(project, this.toPathSet())

        private fun List<KSFile>.toPathSet(): Set<Path> = this.map { File(it.filePath).toPath() }.toSet()

        private fun runTypeCheck(newKSFiles: List<KSFile>, project: Project, logger: KSPLogger) {
            val (kotlinKSFiles, javaKSFiles) = newKSFiles
                .partition { it.origin == Origin.KOTLIN }
            KspDiagnostics.runTypeCheck(javaKSFiles.toPsiJavaFiles(project), kotlinKSFiles.toKtFiles(project), logger)
        }

        private inline fun <reified T : PsiFileSystemItem> getPsiFilesFromPaths(
            project: Project,
            paths: Set<Path>,
        ): List<T> {
            val fs = StandardFileSystems.local()
            val psiManager = PsiManager.getInstance(project)
            return buildList {
                for (path in paths) {
                    val vFile = fs.findFileByPath(path.toString()) ?: continue
                    val psiFileSystemItem =
                        if (vFile.isDirectory)
                            psiManager.findDirectory(vFile) as? T
                        else
                            psiManager.findFile(vFile) as? T
                    psiFileSystemItem?.let { add(it) }
                }
            }
        }

        private fun String?.toKotlinVersion(): KotlinVersion {
            if (this == null)
                return KotlinVersion.CURRENT

            return split('-').first().split('.').map { it.toInt() }.let {
                when (it.size) {
                    1 -> KotlinVersion(it[0], 0, 0)
                    2 -> KotlinVersion(it[0], it[1], 0)
                    3 -> KotlinVersion(it[0], it[1], it[2])
                    else -> KotlinVersion.CURRENT
                }
            }
        }

        private fun TargetPlatform.getPlatformInfo(kspConfig: KSPConfig): List<PlatformInfo> =
            componentPlatforms.map { platform ->
                when (platform) {
                    is JdkPlatform -> JvmPlatformInfoImpl(
                        platformName = platform.platformName,
                        jvmTarget = platform.targetVersion.toString(),
                        jvmDefaultMode = (kspConfig as? KSPJvmConfig)?.jvmDefaultMode ?: "disable"
                    )

                    is JsPlatform -> JsPlatformInfoImpl(
                        platformName = platform.platformName
                    )

                    is NativePlatform -> NativePlatformInfoImpl(
                        platformName = platform.platformName,
                        targetName = platform.targetName
                    )
                    // Unknown platform; toString() may be more informative than platformName
                    else -> UnknownPlatformInfoImpl(platform.toString())
                }
            }

        /*
        * NoOp implementation of the KaFirCacheCleaner
        *
        * The stop world cache cleaner that is registered by default [KaFirStopWorldCacheCleaner] can
        * get analysis session into an invalid state which leads to build failures.
        */
        @OptIn(KaImplementationDetail::class)
        private class NoOpCacheCleaner : KaFirCacheCleaner {
            override fun enterAnalysis() {}
            override fun exitAnalysis() {}
            override fun scheduleCleanup() {}
        }

        private fun <T : Any> MockProject.replaceService(
            serviceInterface: Class<T>,
            serviceImplementation: T,
        ) {
            picoContainer.unregisterComponent(serviceInterface.name)
            registerService(serviceInterface, serviceImplementation)
        }
    }
}
