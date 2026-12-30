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

package com.google.devtools.ksp.common

import com.google.devtools.ksp.IncrementalContextLoggingOptions
import com.google.devtools.ksp.buildApiFeatures
import com.google.devtools.ksp.impl.symbol.kotlin.separateQualifierAndName
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSDeclarationContainer
import com.google.devtools.ksp.symbol.KSFile
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSNode
import com.google.devtools.ksp.visitor.KSDefaultVisitor
import com.intellij.psi.PsiImportStatement
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiPackage
import com.intellij.util.containers.MultiMap
import java.io.Closeable
import java.io.File
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.Date
import java.util.concurrent.ConcurrentHashMap

object SymbolCollector : KSDefaultVisitor<(LookupSymbolWrapper) -> Unit, Unit>(
    buildApiFeatures {
        enableBackingFields = true
        enableContextParameters = true
    }
) {
    override fun defaultHandler(node: KSNode, data: (LookupSymbolWrapper) -> Unit) = Unit

    override fun visitDeclaration(declaration: KSDeclaration, data: (LookupSymbolWrapper) -> Unit) {
        declaration.toLookupSymbolWrapper()?.let(data)
    }

    override fun visitDeclarationContainer(
        declarationContainer: KSDeclarationContainer,
        data: (LookupSymbolWrapper) -> Unit
    ) {
        // Local declarations aren't visible to other files / classes.
        if (declarationContainer is KSFunctionDeclaration)
            return

        declarationContainer.declarations.forEach {
            it.accept(this, data)
        }
    }
}

@Suppress("MemberVisibilityCanBePrivate", "CanBeParameter")
abstract class IncrementalContextBase(
    protected val anyChangesWildcard: File,
    protected val loggingOptions: IncrementalContextLoggingOptions,
    protected val baseDir: File,
    protected val cachesDir: File,
    protected val kspOutputDir: File,
    knownModified: List<File>,
    knownRemoved: List<File>,
    protected val changedClasses: List<String>,
    trackClasspathReads: Boolean = false,
) {
    // Symbols defined in changed files. This is used to update symbolsMap in the end.
    protected val updatedSymbols = MultiMap.createSet<File, LookupSymbolWrapper>()

    // Sealed classes / interfaces on which `getSealedSubclasses` is invoked.
    // This is used to update sealedMap in the end.
    private val updatedSealed = MultiMap.createSet<File, LookupSymbolWrapper>()

    // Sealed classes / interfaces on which `getSealedSubclasses` is invoked.
    // This is saved across processing.
    protected val sealedMap by lazy(LazyThreadSafetyMode.NONE) { FileToSymbolsMap(File(cachesDir, "sealed")) }

    // Symbols defined in each file. This is saved across processing.
    // Loaded lazily because tryEarlyExitIfClean never inspects defined symbols.
    protected val symbolsMap by lazy(LazyThreadSafetyMode.NONE) { FileToSymbolsMap(File(cachesDir, "symbols")) }

    private val classpathReadsFile = File(cachesDir, "classpathReads")

    // What the last run read from the classpath. Only tracked on incremental JVM runs and only stored if some outputs
    // aren't tied to sources, see hasOutputsNotTiedToSources. Null when tracking is off so reads fail closed.
    val classpathReads: ClasspathReads? = if (trackClasspathReads) ClasspathReads(classpathReadsFile) else null

    private val cachesUpToDateFile = File(cachesDir, "caches.uptodate")
    private val rebuild = !cachesUpToDateFile.exists()

    private val logsDir by lazy(LazyThreadSafetyMode.NONE) { File(cachesDir, "logs").apply { mkdirs() } }
    protected val buildTime = Date().time

    private val modified = knownModified.map { it.relativeTo(baseDir) }.toSet()
    private val removed = knownRemoved.map { it.relativeTo(baseDir) }.toSet()

    protected abstract val isIncremental: Boolean

    protected abstract val symbolLookupTracker: LookupTrackerWrapper
    protected abstract val symbolLookupCache: LookupStorageWrapper

    protected abstract val classLookupTracker: LookupTrackerWrapper
    protected abstract val classLookupCache: LookupStorageWrapper

    private val sourceToOutputsMap by lazy(LazyThreadSafetyMode.NONE) {
        FileToFilesMap(File(cachesDir, "sourceToOutputs"))
    }

    private val onDemandImportsCache = ConcurrentHashMap<PsiJavaFile, List<String>>()

    protected val logFiles: MutableList<Closeable> = mutableListOf()

    private fun String.toRelativeFile(): File {
        val file = File(this)
        val absFile = if (file.isAbsolute) file else File(baseDir, this)
        return absFile.absoluteFile.relativeTo(baseDir.absoluteFile)
    }

    private fun File.toRelativeFile(): File {
        val absFile = if (this.isAbsolute) this else File(baseDir, this.path)
        return absFile.absoluteFile.relativeTo(baseDir.absoluteFile)
    }

    private val KSFile.relativeFile
        get() = filePath.toRelativeFile()

    private fun collectDefinedSymbols(ksFiles: Collection<KSFile>) {
        ksFiles.forEach { file ->
            file.accept(SymbolCollector) {
                updatedSymbols.putValue(file.relativeFile, it)
            }
        }
    }

    private val removedOutputsKey = File("<This is a virtual key for removed outputs; DO NOT USE>")
    private val unassociatedOutputsKey = File("<This is a virtual key for unassociated outputs; DO NOT USE>")
    private val syntheticKeys = setOf(anyChangesWildcard, removedOutputsKey, unassociatedOutputsKey)

    private fun updateFromRemovedOutputs() {
        val removedOutputs = sourceToOutputsMap[removedOutputsKey] ?: return

        val removedLookupFiles = removedOutputs.map { it.lookupPath() }
        symbolLookupCache.removeLookupsFrom(removedLookupFiles.asSequence())
        classLookupCache.removeLookupsFrom(removedLookupFiles.asSequence())
        removedOutputs.forEach {
            symbolsMap.remove(it)
            sealedMap.remove(it)
        }

        sourceToOutputsMap.removeRecursively(removedOutputsKey)
    }

    private fun updateLookupCache(dirtyFiles: Collection<File>) {
        // LookupTracker stores absolute file paths and RelativeFileToPathConverter.toPath returns File.path verbatim,
        // so pass normalized absolute paths (without resolving symlinks) to purge stale entries.
        val dirtyLookupFiles = dirtyFiles.map { it.lookupPath() }
        val removedLookupFiles = removed.map { it.lookupPath() }
        symbolLookupCache.update(symbolLookupTracker, dirtyLookupFiles, removedLookupFiles)
        symbolLookupCache.flush()
        symbolLookupCache.close()

        classLookupCache.update(classLookupTracker, dirtyLookupFiles, removedLookupFiles)
        classLookupCache.flush()
        classLookupCache.close()
    }

    private fun logSourceToOutputs(outputs: Set<File>, sourceToOutputs: Map<File, Set<File>>) {
        if (!loggingOptions.incrementalLoggingEnabled)
            return

        mkLogFile("kspSourceToOutputs.log").bufferedWriter().use { logFile ->
            logFile.write("Accumulated source to outputs map\n")
            sourceToOutputsMap.keys.forEach { source ->
                logFile.write("  $source:\n")
                sourceToOutputsMap[source]!!.forEach { output ->
                    logFile.write("    $output\n")
                }
            }
            logFile.write("\n")

            logFile.write("Reprocessed sources and their outputs\n")
            sourceToOutputs.forEach { (source, outputs) ->
                logFile.write("  $source:\n")
                outputs.forEach {
                    logFile.write("    $it\n")
                }
            }
            logFile.write("\n")

            // Can be larger than the union of the above, because some outputs may have no source.
            logFile.write("All reprocessed outputs\n")
            outputs.forEach {
                logFile.write("  $it\n")
            }
            logFile.write("\n")
        }
    }

    private fun logDirtyFiles(
        files: Collection<File>,
        allFiles: Collection<File>,
        removedOutputs: Collection<File> = emptyList(),
        dirtyFilesByCP: Collection<File> = emptyList(),
        dirtyFilesByNewSyms: Collection<File> = emptyList(),
        dirtyFilesBySealed: Collection<File> = emptyList(),
    ) {
        if (!loggingOptions.incrementalLoggingEnabled) {
            return
        }

        mkLogFile("kspDirtySet.log").bufferedWriter().use { logFile ->
            logFile.write("All Files\n")
            allFiles.forEach { logFile.write("  $it\n") }
            logFile.write("Modified\n")
            modified.forEach { logFile.write("  $it\n") }
            logFile.write("Removed\n")
            removed.forEach { logFile.write("  $it\n") }
            logFile.write("Disappeared Outputs\n")
            removedOutputs.forEach { logFile.write("  $it\n") }
            logFile.write("Affected By CP\n")
            dirtyFilesByCP.forEach { logFile.write("  $it\n") }
            logFile.write("Affected By new syms\n")
            dirtyFilesByNewSyms.forEach { logFile.write("  $it\n") }
            logFile.write("Affected By sealed\n")
            dirtyFilesBySealed.forEach { logFile.write("  $it\n") }
            logFile.write("CP changes\n")
            changedClasses.forEach { logFile.write("  $it\n") }
            logFile.write("Dirty:\n")
            files.forEach {
                logFile.write("  $it\n")
            }
            val ratio = if (allFiles.isEmpty()) 0.0 else files.size.toDouble() / allFiles.size.toDouble()
            val percentage = "%.2f".format(ratio * 100)
            logFile.write("\nDirty / All: $percentage%\n\n")
        }
    }

    /**
     * Fast path for incremental runs in which nothing is dirty: no source was modified or removed, and no classpath
     * change reaches a source file or an output of this module. Outputs that aren't tied to sources (aggregating ones
     * and those without sources) are reached by changes of anything that the last run read from the classpath.
     * Processors are then not run at all, so processors that only query the classpath (e.g.
     * `getDeclarationsFromPackage`) and didn't generate anything are not given a chance to do so.
     *
     * Returns `true` if processing can be skipped. The clean outputs have then been restored from their backups, the
     * logs written and the lookup caches closed, so this context must not be used again.
     * Returns `false` if processing is needed. Nothing has been changed, and the caller continues with
     * [calcDirtyFiles] as usual.
     *
     * [allSourceFiles] is only used for logging and is only called when incremental logging is enabled.
     */
    fun tryEarlyExitIfClean(allSourceFiles: () -> Collection<File>): Boolean = closeFilesOnException {
        val toRestore = collectOutputsToRestoreIfClean() ?: return@closeFilesOnException false
        if (loggingOptions.incrementalLoggingEnabled) {
            logDirtyFiles(emptyList(), allSourceFiles().map { it.toRelativeFile() }.distinct())
            logBeforeCacheFlush(emptySet(), emptyMap())
        }
        restoreCleanOutputs(toRestore)
        closeFiles()
        true
    }

    // Returns the (backup, output) pairs that need copying when processing can be skipped, or null if KSP must run.
    // Checks each clean output and its backup with a single readAttributes pair instead of stat-ing twice.
    private fun collectOutputsToRestoreIfClean(): List<Pair<File, File>>? {
        if (!isIncremental || rebuild) return null
        // A missing key means the caches were written by an older KSP that didn't record outputs without sources
        // (Dependencies(false)). We can't prove there are none, and they'd be lost if we exited early.
        if (unassociatedOutputsKey !in sourceToOutputsMap) return null
        // No changed inputs means only outputs not tied to sources (checked below) could be dirtied. Newly defined
        // symbols can be ignored: they only come from modified files.
        if (changedInputs().isNotEmpty()) return null
        // Outputs that aren't tied to sources are regenerated whenever KSP processes, but that is pointless if nothing
        // that they can depend on changed. Fail closed when tracking is disabled (even if a stale file exists).
        if (hasOutputsNotTiedToSources()) {
            val reads = classpathReads ?: return null
            if (reads.areStoredReadsAffectedBy(changedClasses)) return null
        }
        val backupsDir = File(cachesDir, "backups")
        val toRestore = mutableListOf<Pair<File, File>>()
        val seen = HashSet<File>()
        for (outputs in sourceToOutputsMap.values) {
            for (output in outputs) {
                if (!seen.add(output)) continue
                val abs = output.abs()
                val bak = File(backupsDir, abs.toRelativeString(kspOutputDir))
                val absAttr = abs.attributesOrNull()
                val bakAttr = bak.attributesOrNull()
                // If an output can't be restored (neither it nor its backup exists), let the normal path handle it. It
                // invalidates caches.uptodate before restoring, so the next run is a full rebuild instead of the same
                // failure.
                if (absAttr == null && bakAttr == null) return null
                if (bakAttr != null && (absAttr == null || !absAttr.matches(bakAttr))) {
                    toRestore.add(bak to abs)
                }
            }
        }
        return toRestore
    }

    // Like the restore step in updateOutputs, outputs are restored from their backups. Outputs with the same size and
    // timestamp as their backup are skipped: the Gradle plugin only deletes outputs when KSP processes, so on an early
    // exit they are usually still in place. If they were changed outside of KSP, Gradle reruns the task
    // non-incrementally, which invalidates the caches, so there is no early exit.
    private fun restoreCleanOutputs(toRestore: List<Pair<File, File>>) {
        try {
            toRestore.forEach { (bak, abs) ->
                copyWithTimestamp(bak, abs, true)
            }
        } catch (e: Exception) {
            // Like updateCachesAndOutputs: make the next run a full rebuild rather than failing the same way again.
            cachesUpToDateFile.delete()
            throw e
        }
    }

    // Files in this module that looked up a class that changed on the classpath.
    private fun dirtyFilesByClasspath(): Set<File> = changedClasses.flatMap { fqn ->
        val (scope, name) = separateQualifierAndName(fqn)
        classLookupCache[LookupSymbolWrapper(name, scope)].map { it.toRelativeFile() } +
            symbolLookupCache[LookupSymbolWrapper(name, scope)].map { it.toRelativeFile() }
    }.toSet()

    private fun noSourceFilesOfChangedClasses(): Set<File> = changedClasses.map { fqn ->
        NoSourceFile(baseDir, fqn).filePath.toRelativeFile()
    }.toSet()

    private fun hasOutputsNotTiedToSources(): Boolean =
        !sourceToOutputsMap[anyChangesWildcard].isNullOrEmpty() ||
            !sourceToOutputsMap[unassociatedOutputsKey].isNullOrEmpty()
    // The files that are dirty because of what changed since the last run, apart from those that look up newly defined
    // symbols. Shared by canSkipProcessing and calcDirtyFiles so that both agree on what is dirty.
    private fun changedInputs(dirtyFilesByCP: Set<File> = dirtyFilesByClasspath()): Set<File> = buildSet {
        addAll(modified)
        addAll(removed)
        addAll(dirtyFilesByCP)
        addAll(noSourceFilesOfChangedClasses().flatMap { sourceToOutputsMap[it].orEmpty() })
        addAll(sourceToOutputsMap[removedOutputsKey].orEmpty())
    }

    // The files from which calcDirtyFiles propagates dirtiness, apart from those that look up newly defined symbols.
    // Once KSP processes, outputs that aren't tied to sources are always dirty, and so are files that called
    // getSealedSubclasses. The latter don't prevent the early exit: they are only recorded for Origin.KOTLIN sealed
    // classes, whose subclasses must live in the same module, so any new, edited, or deleted subclass appears in
    // modified or removed.
    private fun initialDirtyFiles(dirtyFilesByCP: Set<File>): Set<File> =
        changedInputs(dirtyFilesByCP) + sealedMap.keys + syntheticKeys.flatMap { sourceToOutputsMap[it].orEmpty() }

    // Beware: no side-effects here; Caches should only be touched in updateCaches.
    fun calcDirtyFiles(ksFiles: List<KSFile>): Collection<KSFile> = closeFilesOnException {
        if (!isIncremental) {
            return@closeFilesOnException ksFiles
        }

        if (rebuild) {
            collectDefinedSymbols(ksFiles)
            val allFiles = ksFiles.map { it.relativeFile }
            logDirtyFiles(allFiles, allFiles)
            return@closeFilesOnException ksFiles
        }

        val newSyms = mutableSetOf<LookupSymbolWrapper>()

        // Parse and add newly defined symbols in modified files.
        ksFiles.filter { it.relativeFile in modified }.forEach { file ->
            file.accept(SymbolCollector) {
                updatedSymbols.putValue(file.relativeFile, it)
                newSyms.add(it)
            }
        }

        val dirtyFilesByNewSyms = newSyms.flatMap { newSym ->
            symbolLookupCache[newSym].map { it.toRelativeFile() }
        }
        val dirtyFilesBySealed = sealedMap.keys

        // Calculate dirty files by dirty classes in CP.
        val dirtyFilesByCP = dirtyFilesByClasspath()

        // output files that exist in CURR~2 but not in CURR~1
        val removedOutputs = sourceToOutputsMap[removedOutputsKey] ?: emptyList()

        val initialSet = initialDirtyFiles(dirtyFilesByCP) + dirtyFilesByNewSyms

        val dirtyFiles = DirtinessPropagator(
            symbolLookupCache,
            symbolsMap,
            sourceToOutputsMap,
            syntheticKeys,
        ).propagate(initialSet)

        updateFromRemovedOutputs()

        val dirtyKSFiles = ksFiles.filter { it.relativeFile in dirtyFiles }

        logDirtyFiles(
            dirtyKSFiles.map { it.relativeFile },
            ksFiles.map { it.relativeFile },
            removedOutputs,
            dirtyFilesByCP,
            dirtyFilesByNewSyms,
            dirtyFilesBySealed
        )
        return@closeFilesOnException dirtyKSFiles
    }

    // Loop detection isn't needed because of overwritten checks in CodeGeneratorImpl
    private fun FileToFilesMap.removeRecursively(src: File) {
        get(src)?.forEach { out ->
            removeRecursively(out)
        }
        remove(src)
    }

    /** Collects all outputs transitively reachable from [roots] in sourceToOutputsMap, in breadth-first order. */
    private fun collectTransitiveOutputs(roots: Iterable<File>): Set<File> {
        val visited = LinkedHashSet<File>()
        val queue = ArrayDeque<File>()
        roots.forEach { root ->
            sourceToOutputsMap[root]?.forEach { out ->
                if (visited.add(out)) queue.add(out)
            }
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            sourceToOutputsMap[current]?.forEach { out ->
                if (visited.add(out)) queue.add(out)
            }
        }
        return visited
    }

    /**
     * Returns the outputs of the last run that this run would have regenerated but didn't. Must be called before
     * sourceToOutputsMap is updated.
     */
    private fun computeRemovedOutputs(dirtyFiles: Collection<File>, outputs: Set<File>): Set<File> {
        // dirtyFiles may contain new files, which are unknown to sourceToOutputsMap.
        val oldOutputs = collectTransitiveOutputs(
            dirtyFiles + removed + noSourceFilesOfChangedClasses() + unassociatedOutputsKey + anyChangesWildcard
        )
        return oldOutputs - outputs
    }

    private fun updateSourceToOutputs(
        dirtyFiles: Collection<File>,
        outputs: Set<File>,
        sourceToOutputs: Map<File, Set<File>>,
        removedOutputs: Set<File>,
    ) {
        // Prune deleted sources in source-to-outputs map.
        removed.forEach {
            sourceToOutputsMap.removeRecursively(it)
        }

        dirtyFiles.filterNot { sourceToOutputs.containsKey(it) }.forEach {
            sourceToOutputsMap.removeRecursively(it)
        }

        if (unassociatedOutputsKey !in sourceToOutputs) {
            sourceToOutputsMap.removeRecursively(unassociatedOutputsKey)
            // Always record the key (possibly empty), so that a missing key unambiguously means the caches were
            // written by an older KSP that didn't track unassociated outputs. See tryEarlyExitIfClean.
            sourceToOutputsMap[unassociatedOutputsKey] = emptyList()
        }
        // Every processing run regenerates all aggregating outputs, so drop stale ones when none were produced.
        if (anyChangesWildcard !in sourceToOutputs) {
            sourceToOutputsMap.removeRecursively(anyChangesWildcard)
        }

        if (removedOutputs.isNotEmpty()) {
            removedOutputs.forEach {
                sourceToOutputsMap.removeRecursively(it)
            }
            // Prune removed outputs from any remaining (e.g. clean NoSourceFile) keys so they are neither
            // restored in updateOutputs nor resurrected on a future early exit.
            val preservedKeys = setOf(unassociatedOutputsKey, removedOutputsKey)
            sourceToOutputsMap.keys.toList().forEach { src ->
                val outs = sourceToOutputsMap[src] ?: return@forEach
                val remaining = outs.filterNot { it in removedOutputs }
                if (remaining.isEmpty() && src !in preservedKeys) {
                    sourceToOutputsMap.remove(src)
                } else {
                    sourceToOutputsMap[src] = remaining
                }
            }
        }
        sourceToOutputsMap[removedOutputsKey] = removedOutputs.toList()

        // Update source-to-outputs map from those reprocessed.
        sourceToOutputs.forEach { (src, outs) ->
            sourceToOutputsMap[src] = outs.toList()
        }

        logBeforeCacheFlush(outputs, sourceToOutputs)

        sourceToOutputsMap.flush()
    }

    private fun File.abs() = if (isAbsolute) this else File(baseDir, path)
    private fun File.lookupPath() = abs().absoluteFile.normalize()
    private fun File.bak() = File(File(cachesDir, "backups"), abs().toRelativeString(kspOutputDir))

    // Backups are copied with their timestamp, so an output that was restored or backed up and left alone matches.
    private fun BasicFileAttributes.matches(backup: BasicFileAttributes): Boolean =
        isRegularFile &&
            size() == backup.size() &&
            lastModifiedTime().toMillis() == backup.lastModifiedTime().toMillis()

    private fun File.attributesOrNull(): BasicFileAttributes? = try {
        Files.readAttributes(toPath(), BasicFileAttributes::class.java)
    } catch (_: FileSystemException) {
        // Covers NoSuchFileException and e.g. ENOTDIR when a parent component was replaced by a regular file, so
        // restoreCleanOutputs still reports the failure and invalidates caches.uptodate.
        null
    }

    private fun updateOutputs(outputs: Set<File>, cleanOutputs: Collection<File>, removedOutputs: Collection<File>) {
        // Backing up outputs is necessary for two reasons:
        //
        // 1. Currently, outputs are cleaned up in the Gradle plugin when KSP processes.
        //    Untouched outputs need to be restore.
        //
        //    TODO: need a change in upstream to not clean files in gradle plugin.
        //    Not cleaning files in gradle plugin has potentially fewer copies when processing succeeds.
        //
        // 2. Even if outputs are left from last compilation / processing, processors can still
        //    fail and the outputs will need to be restored.

        // Backup
        outputs.forEach { generated ->
            copyWithTimestamp(generated.abs(), generated.bak(), true)
        }

        // Restore non-dirty outputs
        cleanOutputs.forEach { dst ->
            if (dst !in outputs) {
                copyWithTimestamp(dst.bak(), dst.abs(), true)
            }
        }

        // Delete backups of removed outputs (safe because removedOutputs were pruned from every key in
        // sourceToOutputsMap and are disjoint from both outputs and cleanOutputs).
        removedOutputs.forEach { removedOutput ->
            removedOutput.bak().delete()
        }
    }

    private fun updateCaches(
        dirtyFiles: Collection<File>,
        outputs: Set<File>,
        sourceToOutputs: Map<File, Set<File>>,
        removedOutputs: Set<File>,
    ) {
        updateSourceToOutputs(dirtyFiles, outputs, sourceToOutputs, removedOutputs)
        updateLookupCache(dirtyFiles)
        // Outputs that aren't tied to sources were all regenerated in this run, so earlier reads don't matter.
        if (classpathReads != null && hasOutputsNotTiedToSources()) {
            classpathReads.store()
        } else {
            classpathReadsFile.delete()
        }

        // Update symbolsMap
        fun <K : Comparable<K>, V> update(m: PersistentMap<K, List<V>>, u: MultiMap<K, V>) {
            // Update symbol caches from modified files.
            u.keySet().forEach {
                m[it] = u[it].toList()
            }
        }

        fun <K : Comparable<K>, V> remove(m: PersistentMap<K, List<V>>, removedKeys: Collection<K>) {
            // Remove symbol caches from removed files.
            removedKeys.forEach {
                m.remove(it)
            }
        }

        if (!rebuild) {
            update(sealedMap, updatedSealed)
            remove(sealedMap, removed)

            update(symbolsMap, updatedSymbols)
            remove(symbolsMap, removed)
        } else {
            symbolsMap.clear()
            update(symbolsMap, updatedSymbols)

            sealedMap.clear()
            update(sealedMap, updatedSealed)
        }
        symbolsMap.flush()
        sealedMap.flush()
    }

    fun registerGeneratedFiles(newFiles: Collection<KSFile>) = closeFilesOnException {
        if (!isIncremental)
            return@closeFilesOnException

        collectDefinedSymbols(newFiles)
    }

    fun <T> closeFilesOnException(f: () -> T): T {
        try {
            return f()
        } catch (e: Exception) {
            closeFiles()
            throw e
        }
    }

    // Doesn't touch or flush the lazy maps: they are only written by updateCachesAndOutputs. Called on early exit and
    // on errors, where initializing maps is unnecessary and writing half-updated caches while caches.uptodate is still
    // present would corrupt the next incremental run.
    fun closeFiles() {
        onDemandImportsCache.clear()
        symbolLookupCache.close()
        classLookupCache.close()
        logFiles.forEach { it.close() }
    }

    // TODO: add a wildcard for outputs with no source and get rid of the outputs parameter.
    fun updateCachesAndOutputs(
        dirtyFiles: Collection<KSFile>,
        outputs: Set<File>,
        sourceToOutputs: Map<File, Set<File>>,
    ) = closeFilesOnException {
        if (!isIncremental)
            return@closeFilesOnException

        cachesUpToDateFile.delete()
        assert(!cachesUpToDateFile.exists())

        val dirtySources = dirtyFiles.map { it.relativeFile }

        // Throw away results from clean inputs.
        //
        // One common misuse of incremental APIs is associating a non-root source, instead of the ones obtained from
        // root functions (e.g., getSymbolsWithAnnotation), to an output. This non-root source can be reached and
        // reprocessed even when it is clean. Because it is clean, it is not available via root functions. As a result,
        // other outputs that are solely based on it won't be re-generated and is deemed as removed.
        //
        // Assuming that the processors are deterministic, we are throwing away outputs from clean inputs, and
        // recovering them from the backup as a workaround for processors.

        val relativeOutputs = outputs.map { it.toRelativeFile() }.toSet()
        val unassociated = relativeOutputs - sourceToOutputs.values.flatten()
        val dirties = HashSet(unassociated)
        fun markDirty(file: File) {
            dirties.add(file)
            sourceToOutputs[file]?.forEach {
                markDirty(it)
            }
        }

        fun isDirty(file: File) = file in dirties

        val roots = syntheticKeys.toMutableSet()
        roots.addAll(dirtySources)
        // TODO: find a better way to identify NoSourceFile
        roots.addAll(
            sourceToOutputs.keys.filter {
                it.path.startsWith("<NoSourceFile for ") &&
                    it.path.endsWith(" is a virtual file; DO NOT USE.>")
            }
        )
        roots.forEach {
            markDirty(it)
        }

        val dirtySourceToOutputs = sourceToOutputs.filter { (src, _) ->
            isDirty(src)
        }.toMutableMap()
        if (unassociated.isNotEmpty()) {
            dirtySourceToOutputs[unassociatedOutputsKey] = unassociated
        }
        val dirtyOutputs = relativeOutputs.filter(::isDirty).toSet()

        val removedOutputs = computeRemovedOutputs(dirtySources, dirtyOutputs)
        updateCaches(dirtySources, dirtyOutputs, dirtySourceToOutputs, removedOutputs)

        val cleanOutputs = mutableSetOf<File>()
        sourceToOutputsMap.keys.forEach { source ->
            if (!isDirty(source))
                cleanOutputs.addAll(sourceToOutputsMap[source]!!)
        }
        sourceToOutputsMap.flush()
        updateOutputs(dirtyOutputs, cleanOutputs, removedOutputs)

        cachesDir.mkdirs()
        cachesUpToDateFile.createNewFile()
        assert(cachesUpToDateFile.exists())
    }

    /**
     * Insert Java file -> names lookup records.
     * In other words, it inserts the names of symbols that may invalidate the [psiFile].
     * There are several cases where that may happen:
     * - If `fqn` has been looked up in the file, then `fqn` may invalidate the file
     * (`fqn` may come from the same file or out of file).
     * - If `sym` is a named import, then `sym` may invalidate the file.
     * - If `sym` is an on-demand import, then `sym` may invalidate the file.
     * - If `sym` is an implicit import, i.e., from the same package, then `sym` may invalidate the file.
     */
    fun recordLookup(psiFile: PsiJavaFile, fqn: String) {
        if (!isIncremental)
            return

        val (scope, name) = separateQualifierAndName(fqn)
        recordLookup(psiFile, scope, name)
    }

    fun recordLookup(psiFile: PsiJavaFile, scope: String, name: String) {
        if (!isIncremental)
            return

        val path = psiFile.virtualFile.path
        val normalizedScope = scope.normalizeLookupScope()

        // Java types are classes. Therefore lookups only happen in packages.
        fun record(scope: String, name: String) =
            symbolLookupTracker.record(path, scope, name)

        record(normalizedScope, name)

        // If a resolved name is from some * import, it is overridable by some out-of-file changes.
        // Therefore, the potential providers all need to be inserted. They are
        //   1. definition of the name in the same package
        //   2. other * imports
        val onDemandImports = onDemandImportsCache.getOrPut(psiFile) {
            psiFile.getOnDemandImports().mapNotNull { (it.importReference?.resolve() as? PsiPackage)?.qualifiedName }
        }
        if (normalizedScope in onDemandImports) {
            record(psiFile.packageName, name)
            onDemandImports.forEach {
                record(it, name)
            }
        }
    }

    /**
     * Returns all on-demand imports for `this`, i.e., `import X.*`.
     */
    private fun PsiJavaFile.getOnDemandImports(): List<PsiImportStatement> =
        this.importList?.importStatements
            ?.filter { it.isOnDemand }
            ?: emptyList()

    fun recordGetSealedSubclasses(classDeclaration: KSClassDeclaration) {
        if (!isIncremental)
            return

        val symbol = classDeclaration.toLookupSymbolWrapper() ?: return
        updatedSealed.putValue(classDeclaration.containingFile!!.relativeFile, symbol)
    }

    /**
     * Records that the source file at [filePath] depends on the library JVM class [fqn] (e.g. the file facade
     * declaring a top-level callable looked up by that file).
     */
    fun recordSourceClassLookup(filePath: String, fqn: String) {
        if (!isIncremental) return
        val (scope, name) = separateQualifierAndName(fqn.replace('$', '.'))
        symbolLookupTracker.record(filePath, scope, name)
    }

    protected open fun logBeforeCacheFlush(outputs: Set<File>, sourceToOutputs: Map<File, Set<File>>) {
        logSourceToOutputs(outputs, sourceToOutputs)
    }

    protected fun mkFileInLogDir(fileName: String): File =
        File(logsDir, fileName)
            .also {
                if (it.delete()) {
                    it.createNewFile()
                }
            }

    protected fun mkLogFile(fileName: String): File = mkFileInLogDir(fileName)
        .also { it.appendText("=== Build $buildTime ===\n") }
}

internal class DirtinessPropagator(
    private val lookupCache: LookupStorageWrapper,
    private val symbolsMap: FileToSymbolsMap,
    private val sourceToOutputs: FileToFilesMap,
    private val syntheticKeys: Set<File>,
) {
    private val visitedFiles = mutableSetOf<File>()
    private val visitedSyms = mutableSetOf<LookupSymbolWrapper>()

    private fun File.isSyntheticKey() = this in syntheticKeys

    private val outputToSources = mutableMapOf<File, MutableSet<File>>().apply {
        sourceToOutputs.keys.forEach { source ->
            if (!source.isSyntheticKey()) {
                sourceToOutputs[source]!!.forEach { output ->
                    getOrPut(output) { mutableSetOf() }.add(source)
                }
            }
        }
    }

    private fun visit(sym: LookupSymbolWrapper) {
        if (sym in visitedSyms)
            return
        visitedSyms.add(sym)

        lookupCache[sym].forEach {
            visit(File(it))
        }
    }

    private fun visit(file: File) {
        if (file in visitedFiles)
            return
        visitedFiles.add(file)

        // Propagate by dependencies
        if (NoSourceFile.isSyntheticFile(file.name)) {
            val fqn = stripSyntheticFileNameModifiers(file.name)
            val (scope, name) = separateQualifierAndName(fqn)
            visit(LookupSymbolWrapper(name, scope))
        } else {
            symbolsMap[file]?.forEach {
                visit(it)
            }
        }

        // Propagate by input-output relations
        // Given (..., I, ...) -> O:
        // 1) if I is dirty, then O is dirty.
        // 2) if O is dirty, then O must be regenerated, which requires all of its inputs to be reprocessed.
        sourceToOutputs[file]?.forEach {
            visit(it)
        }
        outputToSources[file]?.forEach {
            visit(it)
        }
    }

    fun propagate(initialSet: Collection<File>): Set<File> {
        initialSet.forEach { visit(it) }
        return visitedFiles
    }
}
