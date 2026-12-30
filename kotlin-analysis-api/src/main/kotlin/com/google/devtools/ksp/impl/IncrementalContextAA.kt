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

package com.google.devtools.ksp.impl

import com.google.devtools.ksp.IncrementalContextLoggingOptions
import com.google.devtools.ksp.common.IncrementalContextBase
import com.google.devtools.ksp.common.LookupStorageWrapper
import com.google.devtools.ksp.common.LookupSymbolWrapper
import com.google.devtools.ksp.common.LookupTrackerWrapper
import com.google.devtools.ksp.common.NoSourceFile
import com.google.devtools.ksp.common.ROOT_PACKAGE_SCOPE
import com.google.devtools.ksp.common.normalizeLookupScope
import com.google.devtools.ksp.common.stripSyntheticFileNameModifiers
import com.google.devtools.ksp.common.toGraphVertexName
import com.google.devtools.ksp.containingFile
import com.google.devtools.ksp.impl.symbol.kotlin.KSFileJavaImpl
import com.google.devtools.ksp.impl.symbol.kotlin.KSFunctionDeclarationImpl
import com.google.devtools.ksp.impl.symbol.kotlin.KSPropertyDeclarationImpl
import com.google.devtools.ksp.impl.symbol.kotlin.KSPropertyDeclarationJavaImpl
import com.google.devtools.ksp.impl.symbol.kotlin.analyze
import com.google.devtools.ksp.impl.symbol.kotlin.fullyExpand
import com.google.devtools.ksp.impl.symbol.kotlin.separateQualifierAndName
import com.google.devtools.ksp.impl.symbol.kotlin.typeArguments
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSNode
import com.google.devtools.ksp.symbol.Origin
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.impl.compiled.ClsFileImpl
import com.intellij.util.containers.MultiMap
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaJavaFieldSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolOrigin
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeAliasSymbol
import org.jetbrains.kotlin.analysis.api.symbols.markers.KaDeclarationContainerSymbol
import org.jetbrains.kotlin.analysis.api.symbols.typeParameters
import org.jetbrains.kotlin.analysis.api.types.KaCapturedType
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaDefinitelyNotNullType
import org.jetbrains.kotlin.analysis.api.types.KaDynamicType
import org.jetbrains.kotlin.analysis.api.types.KaErrorType
import org.jetbrains.kotlin.analysis.api.types.KaFlexibleType
import org.jetbrains.kotlin.analysis.api.types.KaIntersectionType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.analysis.api.types.symbol
import org.jetbrains.kotlin.incremental.IncrementalCompilationContext
import org.jetbrains.kotlin.incremental.LookupStorage
import org.jetbrains.kotlin.incremental.LookupSymbol
import org.jetbrains.kotlin.incremental.LookupTrackerImpl
import org.jetbrains.kotlin.incremental.components.LookupTracker
import org.jetbrains.kotlin.incremental.components.Position
import org.jetbrains.kotlin.incremental.components.ScopeKind
import org.jetbrains.kotlin.incremental.storage.FileToPathConverter
import org.jetbrains.kotlin.incremental.update
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.ClassId
import java.io.File
import java.io.Writer

class IncrementalContextAA(
    override val isIncremental: Boolean,
    lookupTracker: LookupTracker,
    anyChangesWildcard: File,
    loggingOptions: IncrementalContextLoggingOptions,
    baseDir: File,
    cachesDir: File,
    kspOutputDir: File,
    knownModified: List<File>,
    knownRemoved: List<File>,
    changedClasses: List<String>,
    trackClasspathReads: Boolean = false,
) : IncrementalContextBase(
    anyChangesWildcard,
    loggingOptions,
    baseDir,
    cachesDir,
    kspOutputDir,
    knownModified,
    knownRemoved,
    changedClasses,
    isIncremental && trackClasspathReads,
) {
    private val PATH_CONVERTER = RelativeFileToPathConverter(baseDir)
    private val icContext = IncrementalCompilationContext(PATH_CONVERTER, PATH_CONVERTER, true)

    private val symbolLookupCacheDir = File(cachesDir, "symbolLookups")

    private val symbolTrackerLogFile: Writer? =
        if (loggingOptions.incrementalLoggingEnabled) {
            mkLogFile("symbolTrackerTrace.log").bufferedWriter()
                .also { logFiles.add(it) }
        } else {
            null
        }

    private val classTrackerLogFile: Writer? =
        if (loggingOptions.incrementalLoggingEnabled) {
            mkLogFile("enumClassTrackerTrace.log").bufferedWriter()
                .also { logFiles.add(it) }
        } else {
            null
        }

    override val symbolLookupTracker =
        LookupTrackerWrapperImpl(
            (lookupTracker as? DualLookupTracker)?.symbolTracker ?: LookupTracker.DO_NOTHING,
            symbolTrackerLogFile
        )
    override val symbolLookupCache = LookupStorageWrapperImpl(LookupStorage(symbolLookupCacheDir, icContext))

    // TODO: rewrite LookupStorage to share file-to-id, etc.
    private val classLookupCacheDir = File(cachesDir, "classLookups")
    override val classLookupTracker =
        LookupTrackerWrapperImpl(
            (lookupTracker as? DualLookupTracker)?.classTracker ?: LookupTracker.DO_NOTHING,
            classTrackerLogFile
        )
    override val classLookupCache = LookupStorageWrapperImpl(LookupStorage(classLookupCacheDir, icContext))

    private fun collectLookupRecordsBySymbol(): Map<LookupSymbolWrapper, List<String>> {
        val map = mutableMapOf<LookupSymbolWrapper, List<String>>()
        symbolLookupTracker.lookups.entrySet().forEach { e ->
            map[e.key] = e.value.map {
                // Safely try to relativize, since it may fail on Windows
                // where it and baseDir have different roots.
                File(it).relativeToOrNull(baseDir)?.path ?: it
            }
        }
        return map
    }

    // Debugging and testing only.
    fun dumpLookupRecords(): Map<String, List<String>> {
        val merged = mutableMapOf<String, MutableList<String>>()
        collectLookupRecordsBySymbol().forEach { (sym, paths) ->
            val key = "${sym.scope}.${sym.name}"
            val existing = merged[key]
            if (existing == null) {
                merged[key] = paths.toMutableList()
            } else {
                paths.forEach { path ->
                    if (path !in existing) {
                        existing.add(path)
                    }
                }
            }
        }
        return merged
    }

    private fun recordWithArgs(type: KaType, file: PsiJavaFile) {
        type.typeArguments().forEach {
            it.type?.let { recordWithArgs(it, file) }
        }
        when (type) {
            is KaClassType -> {
                val (scope, name) = type.classId.toLookupScopeAndName()
                recordLookup(file, scope, name)
            }

            is KaFlexibleType -> {
                recordWithArgs(type.lowerBound, file)
                recordWithArgs(type.upperBound, file)
            }

            is KaIntersectionType -> {
                type.conjuncts.forEach {
                    recordWithArgs(it, file)
                }
            }

            is KaCapturedType -> {
                type.projection.type?.let {
                    recordWithArgs(it, file)
                }
            }

            is KaDefinitelyNotNullType -> {
                recordWithArgs(type.original, file)
            }

            is KaErrorType, is KaDynamicType, is KaTypeParameterType -> {}
        }
    }

    fun recordLookup(type: KaType, context: KSNode?) {
        if (!isIncremental)
            return

        val file = (context?.containingFile as? KSFileJavaImpl)?.psi?.takeIf { it !is ClsFileImpl } ?: return

        recordWithArgs(type, file)
    }

    /**
     * Records a reference to `MyClass::class`.
     * 
     * @param type the referenced type, e.g., `MyClass`
     * @param declaration the closest enclosing declaration where the reference occurs.
     *                    Callers can use [KSNode.findParentDeclaration] to obtain the enclosing declaration.
     */
    fun recordClassReferenceLookup(type: KaType, declaration: KSDeclaration) {
        if (!isIncremental) {
            return
        }

        val classId = type.symbol?.classId
            ?: type.fullyExpand().symbol?.classId
            ?: return
        val (scope, name) = classId.toLookupScopeAndName()

        symbolLookupTracker.record(filePathFor(declaration), scope, name)
    }

    /**
     * Records a reference to `MyClass::class`.
     * 
     * @param fqn the fully qualified name of the referenced type, e.g., the fully qualified name of `MyClass`.
     * @param declaration the closest enclosing declaration where the reference occurs.
     *                    Callers can use [KSNode.findParentDeclaration] to obtain the enclosing declaration.
     */
    fun recordClassReferenceLookup(fqn: String, declaration: KSDeclaration) {
        if (!isIncremental) {
            return
        }

        val (scope, name) = separateQualifierAndName(fqn)

        symbolLookupTracker.record(filePathFor(declaration), scope, name)
    }

    /**
     * Returns a string representing a file path for [declaration].
     *
     * If the filepath is already available, it is returned. Otherwise, a synthetic filepath is generated.
     */
    private fun filePathFor(declaration: KSDeclaration): String {
        // Try directly getting the filepath
        val maybeAvailableFilePath = declaration.containingFile?.filePath
        if (maybeAvailableFilePath != null) {
            return maybeAvailableFilePath
        }

        // Construct synthetic filepath
        val parentDeclarationName = declaration.qualifiedName?.asString()
            ?: listOf(declaration.packageName.asString(), declaration.simpleName.asString())
                .filter { it.isNotEmpty() }
                .joinToString(".")

        return NoSourceFile(baseDir, parentDeclarationName).filePath
    }

    @OptIn(KaExperimentalApi::class)
    private fun recordLookupForDeclaration(symbol: KaSymbol, file: PsiJavaFile) {
        when (symbol) {
            is KaJavaFieldSymbol -> recordWithArgs(symbol.returnType, file)
            is KaPropertySymbol -> recordWithArgs(symbol.returnType, file)
            is KaFunctionSymbol -> {
                recordWithArgs(symbol.returnType, file)
                symbol.valueParameters.forEach { recordWithArgs(it.returnType, file) }
                symbol.typeParameters.forEach {
                    it.upperBounds.forEach {
                        recordWithArgs(it, file)
                    }
                }
            }
        }
    }

    fun recordLookupForPropertyOrMethod(declaration: KSDeclaration) {
        if (!isIncremental)
            return

        val file = (declaration.containingFile as? KSFileJavaImpl)?.psi?.takeIf { it !is ClsFileImpl } ?: return

        val symbol = when (declaration) {
            is KSPropertyDeclarationJavaImpl -> declaration.ktJavaFieldSymbol
            is KSPropertyDeclarationImpl -> declaration.ktPropertySymbol
            is KSFunctionDeclarationImpl -> declaration.ktFunctionSymbol
            else -> return
        }
        recordLookupForDeclaration(symbol, file)
    }

    internal fun recordLookupForGetAll(supers: List<KaType>, predicate: (KaSymbol) -> Boolean) {
        if (!isIncremental)
            return

        val visited: MutableSet<KaType> = mutableSetOf()
        analyze {
            supers.forEach {
                recordLookupWithSupertypes(it, visited) { type, file ->
                    if (type is KaClassType) {
                        (type.symbol as? KaDeclarationContainerSymbol)?.let {
                            val declared = it.declaredMemberScope.declarations +
                                it.staticDeclaredMemberScope.declarations
                            declared.forEach {
                                if (predicate(it))
                                    recordLookupForDeclaration(it, file)
                            }
                        }
                    }
                }
            }
        }
    }

    private val KaSymbol.psiJavaFile: PsiJavaFile?
        get() = (psi?.containingFile as? PsiJavaFile)?.takeIf { it !is ClsFileImpl }

    private val KaType.psiJavaFiles: List<PsiJavaFile>
        get() {
            return when (this) {
                is KaClassType -> symbol.psiJavaFile?.let { listOf(it) } ?: emptyList()
                is KaFlexibleType -> lowerBound.psiJavaFiles + upperBound.psiJavaFiles
                is KaIntersectionType -> conjuncts.flatMap { it.psiJavaFiles }
                is KaCapturedType -> projection.type?.psiJavaFiles ?: emptyList()
                is KaDefinitelyNotNullType -> original.psiJavaFiles
                is KaErrorType, is KaDynamicType, is KaTypeParameterType -> emptyList()
                else -> TODO()
            }
        }

    fun recordLookupWithSupertypes(ktType: KaType, visited: MutableSet<KaType>, extra: (KaType, PsiJavaFile) -> Unit) {
        if (!isIncremental || ktType in visited)
            return

        analyze {
            fun record(type: KaType) {
                if (type in visited)
                    return
                visited.add(type)
                for (superType in type.directSupertypes(false)) {
                    for (file in type.psiJavaFiles) {
                        recordWithArgs(superType, file)
                    }
                    record(superType)
                }
                for (file in type.psiJavaFiles) {
                    extra(type, file)
                }
            }
            record(ktType)
        }
    }

    override fun logBeforeCacheFlush(outputs: Set<File>, sourceToOutputs: Map<File, Set<File>>) {
        super.logBeforeCacheFlush(outputs, sourceToOutputs)
        if (loggingOptions.incrementalLoggingEnabled) {
            val lookupRecordsBySymbol = collectLookupRecordsBySymbol()
            logLookupGraph(lookupRecordsBySymbol)
            logDependencyGraphFrom(loggingOptions.dependencyGraphOriginName, lookupRecordsBySymbol)
        }
        logFiles.forEach { it.close() }
    }

    /**
     * Computes the dependency graph from [origin] using a normal BFS and logs it as a Graphviz `.dot` file.
     */
    private fun logDependencyGraphFrom(
        origin: String?,
        lookupRecordsBySymbol: Map<LookupSymbolWrapper, List<String>>,
    ) {
        if (!loggingOptions.incrementalLoggingEnabled) {
            return
        }

        if (origin == null) {
            return
        }

        if (origin.isBlank()) {
            return
        }

        val allDefinedSyms = mutableMapOf<File, MutableSet<LookupSymbolWrapper>>()
        symbolsMap.forEach { (file, syms) ->
            allDefinedSyms.getOrPut(file, ::mutableSetOf).addAll(syms)
        }
        updatedSymbols.keySet().forEach { file ->
            allDefinedSyms.getOrPut(file, ::mutableSetOf).addAll(updatedSymbols[file])
        }

        val normalizedOrigin = normalizeGraphVertexName(origin)

        // Prepare edges
        val edges = mutableMapOf<String, MutableSet<String>>()
        lookupRecordsBySymbol.forEach { (targetSym, paths) ->
            val targetFqn = targetSym.toGraphVertexName()
            paths.forEach { path ->
                if (NoSourceFile.isSyntheticFile(path)) {
                    val fqnSource = normalizeGraphVertexName(stripSyntheticFileNameModifiers(path))
                    edges.getOrPut(fqnSource, ::mutableSetOf).add(targetFqn)
                } else {
                    val file = File(path)
                    val syms = allDefinedSyms[file]
                    if (!syms.isNullOrEmpty()) {
                        syms.forEach { sym ->
                            val fqnSource = sym.toGraphVertexName()
                            edges.getOrPut(fqnSource, ::mutableSetOf).add(targetFqn)
                        }
                    } else {
                        // Default back to the path so we can visualize errors
                        edges.getOrPut(path, ::mutableSetOf).add(targetFqn)
                    }
                }
            }
        }

        // BFS
        val visited = mutableSetOf<String>()
        val queue = ArrayDeque<String>()
        val bfsEdges = mutableSetOf<Pair<String, String>>()
        if (edges.contains(normalizedOrigin)) {
            visited.add(normalizedOrigin)
            queue.add(normalizedOrigin)
        }
        while (queue.isNotEmpty()) {
            val curr = queue.removeFirst()
            edges[curr]?.forEach { next ->
                bfsEdges.add(curr to next)
                if (visited.add(next)) {
                    queue.add(next)
                }
            }
        }

        // Log graph
        mkFileInLogDir("kspLookupGraphOrigin.dot").bufferedWriter().use { logFile ->
            logFile.write("digraph {\n")
            // Always add origin vertex
            logFile.write("  \"$normalizedOrigin\";\n")
            bfsEdges.sortedWith(compareBy({ it.first }, { it.second })).forEach { (u, v) ->
                logFile.write("  \"$u\" -> \"$v\";\n")
            }
            logFile.write("}\n")
        }
    }

    /**
     * Resolves package-scope lookups recorded by FIR during this run and maps any library top-level callables
     * (functions, properties, const vals) to their containing JVM class names, see [libraryJvmClassName].
     *
     * Must be called on the JVM processing thread after all rounds and `finish()`, while the Analysis API session is
     * still alive, and before [updateCachesAndOutputs].
     */
    fun recordLibraryTopLevelLookups(tracker: DualLookupTracker) {
        if (!isIncremental) return
        val entries = tracker.packageLookups.entrySet().map { it.key to it.value.toList() }
        if (entries.isEmpty()) return

        analyze {
            for ((lookupSymbol, files) in entries) {
                val name = Name.identifierIfValid(lookupSymbol.name) ?: continue
                val scopeFqName = FqName(lookupSymbol.scope)
                val classNames = findTopLevelCallables(scopeFqName, name)
                    .mapNotNullTo(mutableSetOf()) { libraryJvmClassName(it) }
                if (classpathReads != null) {
                    findTypeAlias(ClassId(scopeFqName, name))?.let { alias ->
                        if (alias.isFromLibrary) {
                            classpathReads.recordPackage(lookupSymbol.scope)
                        }
                    }
                }
                for (filePath in files) {
                    for (className in classNames) {
                        recordSourceClassLookup(filePath, className)
                    }
                }
            }
        }
    }

    private fun normalizeGraphVertexName(fqn: String): String =
        fqn.removePrefix("$ROOT_PACKAGE_SCOPE.")

    private fun logLookupGraph(lookupRecordsBySymbol: Map<LookupSymbolWrapper, List<String>>) {
        if (!loggingOptions.incrementalLoggingEnabled) {
            return
        }

        mkLogFile("kspLookupGraph.log").bufferedWriter().use { logFile ->
            lookupRecordsBySymbol.forEach { (sym, paths) ->
                val fqn = "${sym.scope}.${sym.name}"
                paths.forEach {
                    logFile.write("$it -> $fqn\n")
                }
            }
        }
    }
}

internal fun recordLookup(ktType: KaType, context: KSNode?) =
    ResolverAAImpl.instance.incrementalContext.recordLookup(ktType, context)

/**
 * Records a reference to `MyClass::class`.
 * 
 * @param ktType the referenced type, e.g., `MyClass`
 * @param declaration the closest enclosing declaration where the reference occurs.
 *                    Callers can use [KSNode.findParentDeclaration] to obtain the enclosing declaration.
 */
internal fun recordClassReferenceLookup(ktType: KaType, declaration: KSDeclaration) =
    ResolverAAImpl.instance.incrementalContext.recordClassReferenceLookup(ktType, declaration)

/**
 * Records a reference to `MyClass::class`.
 * 
 * @param fqn the fully qualified name of the referenced type, e.g., the fully qualified name of `MyClass`.
 * @param declaration the closest enclosing declaration where the reference occurs.
 *                    Callers can use [KSNode.findParentDeclaration] to obtain the enclosing declaration.
 *
 */
internal fun recordClassReferenceLookup(fqn: String, declaration: KSDeclaration) =
    ResolverAAImpl.instance.incrementalContext.recordClassReferenceLookup(fqn, declaration)

private val NO_OP_SUPERTYPE_EXTRA: (KaType, PsiJavaFile) -> Unit = { _, _ -> }

internal fun recordLookupWithSupertypes(
    ktType: KaType,
    extra: (KaType, PsiJavaFile) -> Unit = NO_OP_SUPERTYPE_EXTRA,
) {
    val resolver = ResolverAAImpl.instance
    val visited = if (extra === NO_OP_SUPERTYPE_EXTRA) resolver.recordedSupertypeLookups else mutableSetOf()
    resolver.incrementalContext.recordLookupWithSupertypes(ktType, visited, extra)
}

internal fun recordLookupForPropertyOrMethod(declaration: KSDeclaration) =
    ResolverAAImpl.instance.incrementalContext.recordLookupForPropertyOrMethod(declaration)

internal fun recordLookupForGetAllProperties(supers: List<KaType>) =
    ResolverAAImpl.instance.incrementalContext.recordLookupForGetAll(supers) {
        it is KaPropertySymbol || it is KaJavaFieldSymbol
    }

internal fun recordLookupForGetAllFunctions(supers: List<KaType>) =
    ResolverAAImpl.instance.incrementalContext.recordLookupForGetAll(supers) {
        it is KaFunctionSymbol
    }

/**
 * Extracts the normalized lookup scope and simple name from this [ClassId], preserving backticked dots in
 * [ClassId.shortClassName] and normalizing root-package scopes to [ROOT_PACKAGE_SCOPE].
 */
internal fun ClassId.toLookupScopeAndName(): Pair<String, String> =
    (outerClassId?.asFqNameString() ?: packageFqName.asString()).normalizeLookupScope() to shortClassName.asString()

internal fun recordGetSealedSubclasses(classDeclaration: KSClassDeclaration) {
    val incrementalContext = ResolverAAImpl.instance.incrementalContext
    when (classDeclaration.origin) {
        Origin.KOTLIN -> incrementalContext.recordGetSealedSubclasses(classDeclaration)
        // A new subclass is a new class in the same package. The sealed class itself doesn't necessarily change.
        Origin.KOTLIN_LIB, Origin.JAVA_LIB ->
            incrementalContext.classpathReads?.recordPackage(classDeclaration.packageName.asString())
        else -> {}
    }
}

internal fun recordLibraryTypeAliasRead(symbol: KaTypeAliasSymbol) {
    if (symbol.isFromLibrary) {
        symbol.classId?.packageFqName?.let {
            ResolverAAImpl.instanceOrNull?.incrementalContext?.classpathReads?.recordPackage(it.asString())
        }
    }
}

internal val KaSymbol.isFromLibrary: Boolean
    get() = origin == KaSymbolOrigin.LIBRARY || origin == KaSymbolOrigin.JAVA_LIBRARY

/**
 * Returns the FQN of the JVM class declaring the top-level library callable [symbol], or null if [symbol] is not from
 * a library or has no JVM class.
 *
 * For `@JvmMultifileClass` this is the facade (e.g. `CollectionsKt`), not the part (`CollectionsKt__CollectionsKt`).
 * That is enough: when a part changes, the classpath snapshot reports the facade as changed too.
 */
@OptIn(KaExperimentalApi::class)
internal fun KaSession.libraryJvmClassName(symbol: KaCallableSymbol): String? =
    if (symbol.isFromLibrary) symbol.containingJvmClassName else null

class LookupTrackerWrapperImpl(val lookupTracker: LookupTracker, val trackerLogFile: Writer?) : LookupTrackerWrapper {
    override val lookups: MultiMap<LookupSymbolWrapper, String>
        get() = MultiMap<LookupSymbolWrapper, String>().also { wrapper ->
            (lookupTracker as LookupTrackerImpl).lookups.entrySet().forEach { e ->
                wrapper.putValues(LookupSymbolWrapper(e.key.name, e.key.scope), e.value)
            }
        }

    override fun record(filePath: String, scopeFqName: String, name: String) {
        val normalizedScope = scopeFqName.normalizeLookupScope()
        trackerLogFile?.write("$normalizedScope.$name $filePath\n")
        lookupTracker.record(filePath, Position.NO_POSITION, normalizedScope, ScopeKind.PACKAGE, name)
    }
}

class LookupStorageWrapperImpl(
    val impl: LookupStorage
) : LookupStorageWrapper {
    override fun get(lookupSymbol: LookupSymbolWrapper): Collection<String> =
        impl.get(LookupSymbol(lookupSymbol.name, lookupSymbol.scope))

    override fun update(
        lookupTracker: LookupTrackerWrapper,
        filesToCompile: Iterable<File>,
        removedFiles: Iterable<File>
    ) {
        impl.update((lookupTracker as LookupTrackerWrapperImpl).lookupTracker, filesToCompile, removedFiles)
    }

    override fun removeLookupsFrom(files: Sequence<File>) = impl.removeLookupsFrom(files)

    override fun close() = impl.close()

    override fun flush() = impl.flush()
}

internal class RelativeFileToPathConverter(val baseDir: File) : FileToPathConverter {
    override fun toPath(file: File): String = file.path
    override fun toFile(path: String): File = File(path).relativeTo(baseDir)
}
