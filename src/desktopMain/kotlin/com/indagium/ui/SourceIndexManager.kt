package com.indagium.ui

import androidx.compose.runtime.*
import com.indagium.model.*
import com.indagium.source.FileMeta
import com.indagium.source.LogCallSite
import com.indagium.source.LogSourceResolver
import com.indagium.source.SOURCE_INDEX_VERSION
import com.indagium.source.SourceFileSnapshot
import com.indagium.source.SourceIndex
import com.indagium.source.SourceIndexBuildOptions
import com.indagium.source.SourceIndexCancelledException
import com.indagium.source.SourceIndexStatus
import com.indagium.source.SourceIndexStore
import com.indagium.source.SourceIndexer
import com.indagium.source.SourceMatch
import com.indagium.source.SourceStructureParser
import com.indagium.source.sourceConfigurationFingerprint
import com.indagium.utils.AppLogger
import kotlinx.coroutines.*
import java.io.File
import java.util.UUID

// Upper bound on SourceIndexManager.canonicalPathCache. One entry per distinct source path ever resolved;
// a large indexed tree is tens of thousands of files, so this holds a couple of full projects and
// then simply stops growing (later paths still resolve, just uncached).
private const val CANONICAL_PATH_CACHE_MAX = 200_000

// Owns the source index: the registered source folders and their logging configurations, loading, reindexing, pruning and
// saving the index, per-folder status, and log line -> source resolution. sourceIndex, sourceResolver and the set of folders
// being indexed are guarded by appState.stateLock.
internal class SourceIndexManager(
    private val appState: AppState,
    private val sourceIndexFile: File,
) {
    // ── Source index (Task 2) ──────────────────────────────────────────
    // sourceIndex/sourceIndexStatus (and AppState.sourceCodeView) are the only pieces observed by Compose;
    // sourceResolver is a plain cache rebuilt alongside sourceIndex (see publishSourceIndex) so a
    // per-row lookup (resolveLogSource) never recompiles every site's matcher regex on the hot path.
    var sourceIndex by mutableStateOf<SourceIndex?>(null)
        private set

    // Reindexing is per source folder (see reindexSources) — this tracks which folder paths
    // (absolute) currently have a scan in flight, purely so the Settings UI can disable that
    // folder's own "Reindex" button and no other's while a build runs.
    var indexingFolders by mutableStateOf<Set<String>>(emptySet())
        private set

    // Folders whose in-flight scan has been asked to stop early via the Settings "Cancel" button
    // (cancelReindexSources). Read by the cancellationCheck lambda passed into SourceIndexer.build,
    // which polls it between phases and per file; cleared alongside indexingFolders once the build
    // actually finishes (cancelled or not) so a later Reindex click always starts clean.
    var cancelledIndexingFolders by mutableStateOf<Set<String>>(emptySet())
        private set

    private var sourceResolver: LogSourceResolver? = null

    internal fun sourceLookupConfigured(): Boolean = sourceResolver != null && registeredSourceRoots().isNotEmpty()

    fun pickSourceFolder() {
        val chosen = appState.pickDirectory("Choose Source Folder") ?: return
        val canonical = canonicalSourcePath(chosen.path)
        appState.updateSettings { it.copy(sourceFolders = (it.sourceFolders + canonical).distinct()) }
    }

    /** Register a source root for authenticated automation clients without requiring the native
     * Settings dialog. The MCP control server calls this only after authentication; indexing stays
     * a separate explicit operation so a caller can register several roots before doing one scan. */
    fun registerSourceFolder(path: String): Map<String, Any?> {
        val raw = path.trim()
        if (raw.isBlank()) return mapOf("ok" to false, "error" to "source folder path is blank")
        val canonical = runCatching { File(raw).canonicalFile }.getOrElse {
            return mapOf("ok" to false, "error" to (it.message ?: "source folder path is invalid"))
        }
        if (!canonical.isDirectory) {
            return mapOf("ok" to false, "error" to "source folder is not a directory: ${canonical.path}")
        }
        val canonicalPath = canonical.path
        var next = emptyList<String>()
        appState.updateSettings {
            next = (it.sourceFolders + canonicalPath).distinct()
            it.copy(sourceFolders = next)
        }
        return mapOf("ok" to true, "folder" to canonicalPath, "folders" to next)
    }

    fun removeSourceFolder(path: String) {
        val rootAbs = canonicalSourcePath(path)
        appState.updateSettings {
            it.copy(
                sourceFolders = it.sourceFolders.filterNot { folder -> canonicalSourcePath(folder) == rootAbs },
                sourceFolderInfo = it.sourceFolderInfo.filterKeys { folder -> canonicalSourcePath(folder) != rootAbs },
                sourceFolderConfigurationIds = it.sourceFolderConfigurationIds.filterKeys { folder -> canonicalSourcePath(folder) != rootAbs },
            )
        }
        pruneSourceIndexForRegisteredFolders()
    }

    fun updateSourceFolderInfo(path: String, info: SourceFolderInfo) {
        appState.updateSettings { it.copy(sourceFolderInfo = it.sourceFolderInfo + (path to info)) }
    }

    fun sourceConfigurationsForFolder(folder: String): List<SourceLogConfiguration> {
        val canonical = canonicalSourcePath(folder)
        val ids = appState.settings.sourceFolderConfigurationIds.entries
            .firstOrNull { canonicalSourcePath(it.key) == canonical }?.value.orEmpty().toSet()
        return appState.settings.sourceLogConfigurations.filter { it.id in ids }
    }

    fun saveSourceLogConfiguration(configuration: SourceLogConfiguration) {
        val normalized = configuration.copy(
            id = configuration.id.ifBlank { UUID.randomUUID().toString() },
            name = configuration.name.trim().ifBlank { "Logging configuration" },
            wrapperRules = configuration.wrapperRules.filter { it.ownerType.isNotBlank() && it.methodName.isNotBlank() },
        )
        appState.updateSettings { current ->
            current.copy(sourceLogConfigurations = current.sourceLogConfigurations.upsertedById(normalized) { it.id })
        }
    }

    fun deleteSourceLogConfiguration(id: String) {
        appState.updateSettings { current ->
            current.copy(
                sourceLogConfigurations = current.sourceLogConfigurations.filterNot { it.id == id },
                sourceFolderConfigurationIds = current.sourceFolderConfigurationIds.mapValues { (_, ids) ->
                    ids.filterNot { it == id }
                }.filterValues { it.isNotEmpty() },
            )
        }
    }

    fun assignSourceLogConfigurations(folder: String, ids: List<String>) {
        val path = canonicalSourcePath(folder)
        appState.updateSettings { current ->
            val valid = ids.distinct().filter { id -> current.sourceLogConfigurations.any { it.id == id } }
            current.copy(sourceFolderConfigurationIds = current.sourceFolderConfigurationIds + (path to valid))
        }
    }

    // ── Source index (Task 2) ───────────────────────────────────────
    // Restores whatever was persisted from a prior run, if any — a missing/stale/corrupt file is
    // "no usable index" (see SourceIndexStore.load), simply leaving sourceIndex null so the
    // Settings UI (Task 4) can prompt for a first index build. Runs on ioScope: computing
    // changedFileCount below stats every indexed file, which shouldn't block the UI thread for a
    // large source tree.
    internal fun loadPersistedSourceIndex() {
        appState.ioScope.launch {
            val index = SourceIndexStore.load(sourceIndexFile) ?: return@launch
            publishSourceIndex(index)
        }
    }

    private fun publishSourceIndex(index: SourceIndex) {
        synchronized(appState.stateLock) {
            sourceIndex = index
            sourceResolver = LogSourceResolver(index)
        }
        // Stat every indexed file for the "N files changed" hint off-thread, once per published
        // index, instead of once per Settings recomposition on the UI thread.
        refreshChangedFileCounts()
    }

    // `File.canonicalFile` is a filesystem round-trip, and since JDK 12 the JDK's own canonical
    // path cache is off by default, so every call really does hit the disk. That is a rounding
    // error on a local SSD and a disaster on a Windows VDI / SMB-redirected source folder, where
    // one resolution can cost milliseconds: sourceRootForPath below is invoked once per index
    // record (tens of thousands of times per reindex merge and per Settings status render), and
    // each invocation used to canonicalize the path plus every registered root. Memoizing the
    // path -> canonical mapping for the process turns that back into a handful of real syscalls.
    // Canonicalization of a given path is stable for a session in every way that matters here
    // (source trees don't get re-symlinked underneath a running scan), and the cache is bounded
    // so a long-lived session indexing many trees can't grow it without limit.
    private val canonicalPathCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun canonicalSourcePath(path: String): String =
        canonicalPathCache[path] ?: computeCanonicalSourcePath(path).also {
            if (canonicalPathCache.size < CANONICAL_PATH_CACHE_MAX) canonicalPathCache[path] = it
        }

    private fun computeCanonicalSourcePath(path: String): String = runCatching {
        File(path).canonicalFile.absolutePath
    }.getOrElse {
        File(path).absoluteFile.toPath().normalize().toString()
    }

    private fun registeredSourceRoots(): List<String> = appState.settings.sourceFolders
        .map(::canonicalSourcePath)
        .distinct()

    /** Path-aware containment avoids both sibling-prefix matches (`/src` vs `/src2`) and symlink
     * escapes. SourceIndexer/Store persist the same canonical representation.
     *
     * Takes two already-canonical paths: every caller is a loop over thousands of index records,
     * and canonicalizing the root once outside the loop rather than once per record is the whole
     * point — `File.canonicalFile` is a filesystem round-trip. */
    private fun isUnderCanonicalRoot(canonicalPath: String, canonicalRoot: String): Boolean {
        val candidate = File(canonicalPath).toPath()
        val root = File(canonicalRoot).toPath()
        return candidate == root || candidate.startsWith(root)
    }

    // Registered folders may intentionally overlap (for example, a project root plus a module
    // source root with a different logging configuration). A source file belongs to the most
    // specific matching root; using the first configured folder would validate nested-module
    // sites against the wrong configuration fingerprint and make source actions appear disabled.
    private fun sourceRootForPath(path: String): String? =
        sourceRootForPath(path, registeredSourceRoots())

    // Overload taking a pre-resolved root list. Every bulk caller (the reindex merge, the prune,
    // the per-folder status) resolves the roots once up front and passes them in; re-deriving
    // them per record is what made those loops scale with filesystem latency rather than with
    // the number of records.
    private fun sourceRootForPath(path: String, roots: List<String>): String? {
        if (roots.isEmpty()) return null
        val canonical = canonicalSourcePath(path)
        return roots.asSequence()
            .filter { root -> isUnderCanonicalRoot(canonical, root) }
            .maxByOrNull { File(it).toPath().nameCount }
    }

    private fun belongsToSourceFolder(path: String, canonicalRoot: String, roots: List<String>): Boolean =
        if (canonicalRoot in roots) {
            sourceRootForPath(path, roots) == canonicalRoot
        } else {
            // Persisted-index inspection can happen before autosaved settings finish restoring;
            // preserve the status API's historical folder-scoped behavior in that case.
            isUnderCanonicalRoot(canonicalSourcePath(path), canonicalRoot)
        }

    private fun fileChangedSince(path: String, meta: FileMeta): Boolean {
        val file = File(path)
        return !file.exists() || file.lastModified() != meta.mtime || file.length() != meta.size
    }

    /** Removes index records that no longer belong to a registered source root. */
    private fun pruneSourceIndexForRegisteredFolders() {
        val pruned = synchronized(appState.stateLock) {
            val current = sourceIndex ?: return
            val rootList = registeredSourceRoots()
            val registeredRoots = rootList.toSet()
            val methods = current.methods.filter { sourceRootForPath(it.filePath, rootList) != null }
            val methodIds = methods.mapTo(HashSet()) { it.id }
            SourceIndex(
                version = SOURCE_INDEX_VERSION,
                roots = rootList,
                sites = current.sites.filter { sourceRootForPath(it.filePath, rootList) != null },
                fileMeta = current.fileMeta.filterKeys { sourceRootForPath(it, rootList) != null },
                builtAt = current.builtAt,
                rootBuiltAt = current.rootBuiltAt.filterKeys { it in registeredRoots },
                rootConfigFingerprints = current.rootConfigFingerprints.filterKeys { it in registeredRoots },
                methods = methods,
                calls = current.calls.filter { call ->
                    call.callerMethodId in methodIds && call.candidateCalleeMethodIds.any { it in methodIds }
                },
                operations = current.operations.filter { it.methodId in methodIds },
                revision = current.revision,
            )
        }
        runCatching { SourceIndexStore.save(pruned, sourceIndexFile) }
            .onFailure { error -> AppLogger.error("source-index", "Failed to save pruned source index", error) }
        publishSourceIndex(pruned)
    }

    // Derived from the current combined sourceIndex rather than stored separately — every site/
    // fileMeta entry already carries its absolute file path, so a folder's own slice is just a
    // filter. Never indexed yet (no rootBuiltAt entry) reads as the zero-value status.
    fun sourceIndexStatusForFolder(folder: String): SourceIndexStatus {
        val index = sourceIndex ?: return SourceIndexStatus()
        val rootAbs = canonicalSourcePath(folder)
        val builtAt = index.rootBuiltAt[rootAbs] ?: return SourceIndexStatus()
        val roots = registeredSourceRoots()
        val metaEntries = index.fileMeta.filterKeys { belongsToSourceFolder(it, rootAbs, roots) }
        val configurationChanged = index.rootConfigFingerprints[rootAbs] !=
            sourceConfigurationFingerprint(
                sourceConfigurationsForFolder(rootAbs),
                appState.settings.sourceAutoDiscoveryEnabled,
            )
        return SourceIndexStatus(
            fileCount = metaEntries.size,
            siteCount = if (configurationChanged) {
                0
            } else {
                index.sites.count { belongsToSourceFolder(it.filePath, rootAbs, roots) }
            },
            builtAt = builtAt,
            // Deliberately NOT recomputed here: see changedFileCount's own doc. Stat-ing every
            // indexed file is filesystem work proportional to the tree, and this function runs
            // in a Compose composable body (SettingsDialog's SourceFolderRow) on the UI thread,
            // once per recomposition. On a network-mounted source folder that alone froze the
            // Settings dialog for minutes. The count is refreshed off-thread by
            // refreshChangedFileCounts() instead.
            changedFileCount = cachedChangedFileCount(rootAbs),
            configurationChanged = configurationChanged,
        )
    }

    // Per-root "how many indexed files have drifted on disk" counts, refreshed off the UI thread
    // (refreshChangedFileCounts) rather than recomputed inside sourceIndexStatusForFolder.
    private var changedFileCounts by mutableStateOf<Map<String, Int>>(emptyMap())

    // A root with no cached count yet reads as 0 for this frame and schedules the real count.
    // That happens on the first status read after startup, where the index can be published
    // before the autosaved sourceFolders list has finished restoring.
    private fun cachedChangedFileCount(rootAbs: String): Int {
        changedFileCounts[rootAbs]?.let { return it }
        refreshChangedFileCounts()
        return 0
    }

    // Collapses the refreshes that a burst of status reads (one per registered folder, per
    // recomposition) would otherwise each launch — the work is identical for all of them.
    private val changedFileCountRefreshInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Recomputes [changedFileCounts] on [ioScope]. Cheap on a local disk, three stat calls per
     *  indexed file on a network share — which is exactly why it must never run on the UI thread.
     *  Called after a publish, when the Settings source section opens, and on the first status
     *  read for a root with no cached count. */
    fun refreshChangedFileCounts() {
        if (!changedFileCountRefreshInFlight.compareAndSet(false, true)) return
        appState.ioScope.launch {
            try {
                val index = sourceIndex ?: return@launch
                val roots = registeredSourceRoots()
                // Folders the status API can be asked about are the registered ones plus whatever
                // the persisted index still records — the two differ while autosaved settings are
                // still restoring, and belongsToSourceFolder handles that case explicitly.
                val subjects = (roots + index.rootBuiltAt.keys).distinct()
                changedFileCounts = subjects.associateWith { root ->
                    index.fileMeta.count { (path, meta) ->
                        belongsToSourceFolder(path, root, roots) && fileChangedSince(path, meta)
                    }
                }
            } finally {
                changedFileCountRefreshInFlight.set(false)
            }
        }
    }

    // Single-flight per folder: a second call for the same folder while its scan is already
    // running is a no-op rather than queued — a folder's own "Reindex" button can't be
    // double-clicked into two concurrent scans racing to publish/save. Only files under [folder]
    // are rescanned; sites/fileMeta from every other registered folder are carried over unchanged.
    fun reindexSources(folder: String) {
        val rootAbs = canonicalSourcePath(folder)
        val started = synchronized(appState.stateLock) {
            if (rootAbs !in registeredSourceRoots() || rootAbs in indexingFolders) {
                false
            } else {
                indexingFolders = indexingFolders + rootAbs
                cancelledIndexingFolders = cancelledIndexingFolders - rootAbs
                true
            }
        }
        if (!started) return
        AppLogger.info("source-index", "Source reindex started")
        appState.beginLoading("Indexing source…")
        appState.ioScope.launch {
            try {
                val partial = runCatching {
                    val configs = sourceConfigurationsForFolder(rootAbs)
                    SourceIndexer.build(
                        roots = listOf(File(rootAbs)),
                        progress = { scanned, total ->
                            if (rootAbs !in cancelledIndexingFolders) {
                                appState.loadingStatus = "Indexing source… ($scanned/$total)"
                            }
                        },
                        options = SourceIndexBuildOptions(
                            wrapperRules = configs.flatMap { it.wrapperRules },
                            autoDiscover = appState.settings.sourceAutoDiscoveryEnabled,
                            configurationFingerprint = sourceConfigurationFingerprint(
                                configs,
                                appState.settings.sourceAutoDiscoveryEnabled,
                            ),
                        ),
                        // Cancellation bails out of build() via SourceIndexCancelledException,
                        // caught below like any other build failure — partial stays null, so the
                        // merge/save block is skipped and nothing partial is ever persisted.
                        cancellationCheck = { rootAbs in cancelledIndexingFolders },
                        // Enumerating a network-mounted root can take longer than the indexing
                        // that follows it; without this the overlay showed a bare
                        // "Indexing source…" with no numbers for that whole stretch, which is
                        // indistinguishable from a hang.
                        discoveryProgress = { found ->
                            if (rootAbs !in cancelledIndexingFolders) {
                                appState.loadingStatus = "Scanning source folder… ($found files)"
                            }
                        },
                    )
                }.onFailure { error ->
                    if (error is SourceIndexCancelledException) {
                        AppLogger.info("source-index", "Source reindex cancelled")
                    } else {
                        AppLogger.error("source-index", "Source reindex failed", error)
                    }
                }.getOrNull()
                if (partial != null) {
                    val mergedAt = System.currentTimeMillis()
                    // The merge itself runs OUTSIDE stateLock. It walks every record of both the
                    // old and the new index (tens of thousands for a real project) and classifies
                    // each by owning root, so holding the lock across it froze every UI-thread
                    // state read for the whole duration — which on a network-mounted source
                    // folder was minutes, and looked exactly like a hung app. Only the snapshot
                    // read and the final publish take the lock; publishSourceIndex re-checks that
                    // the root is still registered, so a folder removed mid-merge is still
                    // dropped rather than resurrected.
                    val snapshot = synchronized(appState.stateLock) {
                        val roots = registeredSourceRoots()
                        if (rootAbs !in roots) null else roots to sourceIndex
                    }
                    val merged = snapshot?.let { (rootList, current) ->
                        appState.loadingStatus = "Indexing source… merging"
                        mergeReindexedRoot(rootAbs, rootList, current, partial, mergedAt)
                    }
                    // Re-check registration after the unlocked merge: the folder may have been
                    // removed from Settings while it ran, and a removed folder must not have its
                    // records written back. The same check also covers cancellation, which is
                    // polled inside build() but can also arrive during the merge.
                    val stillWanted = synchronized(appState.stateLock) {
                        rootAbs in registeredSourceRoots() && rootAbs !in cancelledIndexingFolders
                    }
                    if (merged != null && stillWanted) {
                        runCatching { SourceIndexStore.save(merged, sourceIndexFile) }
                            .onFailure { error -> AppLogger.error("source-index", "Failed to save source index", error) }
                        publishSourceIndex(merged)
                        AppLogger.info("source-index", "Source reindex completed (${partial.sites.size} call sites)")
                    }
                }
            } finally {
                synchronized(appState.stateLock) {
                    indexingFolders = indexingFolders - rootAbs
                    cancelledIndexingFolders = cancelledIndexingFolders - rootAbs
                }
                appState.finishLoading()
            }
        }
    }

    /** Folds a single root's freshly built [partial] index into [current], the whole-app index.
     *
     *  Pure over its arguments (it takes the registered-root list and the current index as
     *  snapshots) so [reindexSources] can run it without holding `stateLock` — see the note at
     *  its call site.
     *
     *  Every classification here is done with an id->root map built once, rather than by
     *  re-deriving a record's owning root inside a `partial.methods.any { … }` scan per record.
     *  Those scans were O(calls x methods) and O(operations x methods); on a 13k-operation index
     *  that is ~50M iterations, and each surviving match paid a `File.canonicalFile` filesystem
     *  round-trip. Same result, one linear pass. */
    @Suppress("LongParameterList")
    private fun mergeReindexedRoot(
        rootAbs: String,
        rootList: List<String>,
        current: SourceIndex?,
        partial: SourceIndex,
        mergedAt: Long,
    ): SourceIndex {
        val registeredRoots = rootList.toSet()
        // Preserve sites from another still-registered root, including a nested root with its own
        // configuration, while dropping stale removed folders.
        val keptSites = current?.sites.orEmpty().filter {
            sourceRootForPath(it.filePath, rootList)?.let { owner -> owner != rootAbs } == true
        }
        val keptMeta = current?.fileMeta.orEmpty().filterKeys {
            sourceRootForPath(it, rootList)?.let { owner -> owner != rootAbs } == true
        }
        val rebuiltSites = partial.sites.filter { sourceRootForPath(it.filePath, rootList) == rootAbs }
        val rebuiltMeta = partial.fileMeta.filterKeys { sourceRootForPath(it, rootList) == rootAbs }
        val keptMethods = current?.methods.orEmpty().filter {
            sourceRootForPath(it.filePath, rootList)?.let { owner -> owner != rootAbs } == true
        }
        val rebuiltMethods = partial.methods.filter { sourceRootForPath(it.filePath, rootList) == rootAbs }
        val allMethods = (keptMethods + rebuiltMethods).distinctBy { it.id }
        val methodIds = allMethods.mapTo(HashSet()) { it.id }
        // A partial scan owns every call/operation whose *caller* method is in this root. Keeping
        // the old records and then distincting by id leaves deleted/rewritten call sites alive
        // after a per-root reindex. Calls from another root into this one are retained: that other
        // root remains their source of truth and will be reindexed independently.
        val currentMethodRoot = current?.methods.orEmpty().associate { method ->
            method.id to sourceRootForPath(method.filePath, rootList)
        }
        val rebuiltRootMethodIds = rebuiltMethods.mapTo(HashSet()) { it.id }
        val keptCalls = current?.calls.orEmpty().filter { call ->
            currentMethodRoot[call.callerMethodId] != rootAbs
        }
        val rebuiltCalls = partial.calls.filter { it.callerMethodId in rebuiltRootMethodIds }
        val allCalls = (keptCalls + rebuiltCalls)
            .filter { call ->
                call.callerMethodId in methodIds && call.candidateCalleeMethodIds.any { it in methodIds }
            }
            .distinctBy { it.id }
        val keptOperations = current?.operations.orEmpty().filter { operation ->
            currentMethodRoot[operation.methodId] != rootAbs
        }
        val rebuiltOperations = partial.operations.filter { it.methodId in rebuiltRootMethodIds }
        val allOperations = (keptOperations + rebuiltOperations)
            .filter { it.methodId in methodIds }
            .distinctBy { it.id }
        return SourceIndex(
            version = SOURCE_INDEX_VERSION,
            roots = rootList,
            sites = keptSites + rebuiltSites,
            fileMeta = keptMeta + rebuiltMeta,
            builtAt = mergedAt,
            rootBuiltAt = current?.rootBuiltAt.orEmpty().filterKeys { it in registeredRoots } + (rootAbs to mergedAt),
            rootConfigFingerprints = current?.rootConfigFingerprints.orEmpty().filterKeys { it in registeredRoots } +
                (rootAbs to sourceConfigurationFingerprint(
                    sourceConfigurationsForFolder(rootAbs),
                    appState.settings.sourceAutoDiscoveryEnabled,
                )),
            methods = allMethods,
            calls = allCalls,
            operations = allOperations,
            revision = partial.revision,
        )
    }

    // Settings "Cancel" button beside a folder's "Reindex" — a no-op unless that folder's scan is
    // actually in flight. The scan itself notices via cancellationCheck (polled between phases and
    // per file inside SourceIndexer.build) and unwinds without writing a partial store.
    fun cancelReindexSources(folder: String) {
        val rootAbs = canonicalSourcePath(folder)
        synchronized(appState.stateLock) {
            if (rootAbs in indexingFolders) cancelledIndexingFolders = cancelledIndexingFolders + rootAbs
        }
    }

    /** Asks every scan in flight to stop; see [cancelReindexSources] for one folder. */
    internal fun cancelAllReindexing() {
        synchronized(appState.stateLock) {
            cancelledIndexingFolders = cancelledIndexingFolders + indexingFolders
        }
    }

    // Delegates to the cached resolver (rebuilt only when sourceIndex changes, see
    // publishSourceIndex) so a per-row lookup never recompiles every site's matcher regex. Matches
    // whose source file has drifted from the FileMeta recorded at index-build time are flagged
    // stale rather than dropped — still useful as an approximate pointer, just not to be trusted
    // at face value.
    //
    // sourceResolver is a plain field (not mutableStateOf, see its declaration) rebuilt alongside
    // sourceIndex in publishSourceIndex — reading the two together here under the same stateLock
    // used by that write is what actually gives a cross-thread caller (a future MCP/Ktor request
    // thread, not just Compose recomposition) a guaranteed-consistent (resolver, index) pair rather
    // than a race where sourceIndex has already published but sourceResolver hasn't yet become
    // visible on this thread.
    fun resolveLogSource(tag: String?, msg: String, limit: Int = 10): List<SourceMatch> {
        val (resolver, index) = synchronized(appState.stateLock) {
            val resolver = sourceResolver ?: return emptyList()
            val index = sourceIndex ?: return emptyList()
            resolver to index
        }
        return resolver.resolve(tag, msg, limit).filter { match ->
            if (!match.site.configurationDependent) return@filter true
            val root = sourceRootForPath(match.site.filePath)
                ?: return@filter false
            index.rootConfigFingerprints[root] ==
                sourceConfigurationFingerprint(
                    sourceConfigurationsForFolder(root),
                    appState.settings.sourceAutoDiscoveryEnabled,
                )
        }.map { match ->
            val meta = index.fileMeta[match.site.filePath]
            val stale = meta == null || fileChangedSince(match.site.filePath, meta)
            if (stale) match.copy(stale = true) else match
        }
    }

    fun resolveForLine(tabId: String, lineId: Int, limit: Int = 10): List<SourceMatch> {
        val entry = appState.tab(tabId)?.rmap?.get(lineId) ?: return emptyList()
        return resolveLogSource(entry.tag, entry.msg, limit)
    }

    // Reads exactly the enclosing method's source lines (methodStartLine..methodEndLine, 1-based
    // inclusive) rather than the whole file — used by both the source popup (Task 4) and the MCP
    // tool (Task 5) that will display/return a call site's code.
    fun readMethodSource(site: LogCallSite): String? {
        val file = File(site.filePath)
        if (!file.isFile) return null
        return runCatching {
            val lines = file.readLines()
            val startIdx = site.methodStartLine - 1
            val endIdx = site.methodEndLine
            if (startIdx < 0 || endIdx > lines.size || startIdx >= endIdx) return@runCatching null
            lines.subList(startIdx, endIdx).joinToString("\n")
        }.getOrNull()
    }

    /**
     * Reads a live Kotlin/Java source file only when it remains inside one of the source folders
     * the user explicitly registered in Settings. Canonical paths close both `..` traversal and
     * symlinks that point outside that consented boundary.
     */
    fun readRegisteredSourceFile(filePath: String): SourceFileSnapshot? {
        val target = runCatching { File(filePath).canonicalFile }.getOrNull() ?: return null
        if (!target.isFile || target.extension.lowercase() !in setOf("kt", "java")) return null
        val targetPath = target.toPath()
        val allowed = appState.settings.sourceFolders.any { rootPath ->
            runCatching { targetPath.startsWith(File(rootPath).canonicalFile.toPath()) }.getOrDefault(false)
        }
        if (!allowed) return null
        val text = runCatching { target.readText() }.getOrNull() ?: return null
        return SourceFileSnapshot(
            canonicalPath = target.absolutePath,
            text = text,
            revision = SourceStructureParser.revision(text),
            lineCount = if (text.isEmpty()) 0 else text.count { it == '\n' } + 1,
            isJavaFile = target.extension.equals("java", ignoreCase = true),
        )
    }
}
