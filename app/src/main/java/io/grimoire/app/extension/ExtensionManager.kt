package io.grimoire.app.extension

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.api.model.pref.PrefValue
import io.grimoire.api.model.pref.SourcePreference
import io.grimoire.api.source.feature.ConfigurableSource
import io.grimoire.api.source.feature.MultiHostSource
import io.grimoire.api.source.feature.MultiLanguageSource
import io.grimoire.app.data.sync.AndroidExtensionLane
import io.grimoire.app.data.sync.ExtensionMutation
import io.grimoire.app.data.analytics.Analytics
import io.grimoire.app.data.analytics.AnalyticsEvent
import io.grimoire.app.data.preferences.SourceSettingsPreferences
import io.grimoire.app.extension.privateext.PrivateExtensionReceipt
import io.grimoire.app.extension.privateext.PrivateExtensionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ExtensionManager"

/** Outcome of [ExtensionManager.uninstall]. */
sealed interface UninstallPlan {
    /** Private-only copy was removed immediately; no system uninstall UI needed. */
    data object RemovedPrivately : UninstallPlan

    /** An Android app copy exists and must be removed via `ACTION_UNINSTALL_PACKAGE`. */
    data class LaunchSystemUninstall(
        val packageName: String,
        val removedPrivateCopyFirst: Boolean,
    ) : UninstallPlan

    /** No shared or private copy was found for the package. */
    data object NotFound : UninstallPlan
}

@Singleton
class ExtensionManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val loader: ExtensionLoader,
    private val sourceSettings: SourceSettingsPreferences,
    private val analytics: Analytics,
    private val privateStore: PrivateExtensionStore,
    private val packageParser: ExtensionPackageParser,
    private val extensionTrust: ExtensionTrust,
    private val sync: javax.inject.Provider<AndroidExtensionLane>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val scanMutex = Mutex()
    private val removals = java.util.concurrent.ConcurrentHashMap<String, ExtensionMutation>()

    private suspend fun noteRemoval(pkg: String) {
        val lane = sync.get()
        val ticket = lane.capture()
        removals[pkg] = ticket
        try {
            lane.prepareRemoval(ticket, pkg)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Uninstall still works if the optional account database is unavailable.
        }
    }

    suspend fun finishRemoval(pkg: String) = withContext(Dispatchers.IO) {
        val ticket = removals.remove(pkg) ?: return@withContext
        try {
            if (!privateStore.hasPackage(pkg) && !packageParser.isInstalledOnSystem(context.packageManager, pkg)) {
                sync.get().removed(ticket, pkg)
            } else {
                sync.get().discard(ticket, pkg)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A durable pending removal can be reconciled on the next start.
        }
    }

    private data class ParseCacheKey(
        val path: String,
        val length: Long,
        val lastModified: Long,
        val receiptLastModified: Long,
    )

    private sealed interface PrivateScanCandidate {
        data class Valid(
            val info: ExtensionInfo,
            val fileLength: Long,
            val fileLastModified: Long,
        ) : PrivateScanCandidate
        data class Failed(val info: ExtensionInfo, val failure: ExtensionLoadFailure) : PrivateScanCandidate
    }

    // In-memory parse + trust-check cache for private `.ext` files, keyed by
    // (path, length, lastModified, receiptLastModified) so frequent rescans
    // avoid re-parsing archives that have not changed on disk. Guarded by scanMutex.
    private val privateParseCache = HashMap<String, Pair<ParseCacheKey, PrivateScanCandidate>>()

    // Last scanned set (pkg -> extension) used to detect install/uninstall across
    // rescans. Null until the first scan seeds a baseline so we don't report every
    // already-installed source as freshly "installed" on launch. Guarded by scanMutex.
    private var trackedSources: Map<String, LoadedExtension>? = null

    private val _extensions = MutableStateFlow<List<LoadedExtension>>(emptyList())
    val extensions: StateFlow<List<LoadedExtension>> = _extensions.asStateFlow()

    // Include incompatible and non-loadable (untrusted/invalid) extensions here so
    // extension management can update/remove them. Runtime consumers use extensions,
    // which contains usable sources only.
    private val _installedExtensions = MutableStateFlow<List<LoadedExtension>>(emptyList())
    val installedExtensions: StateFlow<List<LoadedExtension>> = _installedExtensions.asStateFlow()

    // Eagerly sweep staging/orphans and scan installed extensions so the list is
    // ready before the first refresh(). Callers that read [extensions] near process
    // start (workers, the reader resolving its source) must await this first.
    private val initialScan: Deferred<Unit> = scope.async {
        runCatching {
            privateStore.sweepOnStartup { file ->
                packageParser.parseArchive(context.packageManager, file) != null
            }
            scanPackages()
        }.onFailure { Log.e(TAG, "Initial extension scan failed", it) }
        Unit
    }

    /** Suspends until the initial package scan has populated [extensions]. */
    suspend fun awaitReady() {
        initialScan.await()
    }

    suspend fun refresh() = withContext(Dispatchers.IO) {
        initialScan.await()
        scanPackages()
    }

    /** Returns the winning [ExtensionInfo] for [packageName], if installed (shared or private). */
    fun findInstalledInfo(packageName: String): ExtensionInfo? =
        _installedExtensions.value.firstOrNull { it.info.packageName == packageName }?.info

    /**
     * Uninstalls [pkg] cleanly according to which copies exist:
     * - Private only → deletes `.ext` + `.json`, revokes TOFU trust, refreshes, returns [UninstallPlan.RemovedPrivately].
     * - Shared only → returns [UninstallPlan.LaunchSystemUninstall].
     * - Both present → deletes the private copy and refreshes, then returns [UninstallPlan.LaunchSystemUninstall]
     *   with `removedPrivateCopyFirst = true` so the caller launches the system uninstall for the Android app copy.
     */
    suspend fun uninstall(pkg: String): UninstallPlan = withContext(Dispatchers.IO) {
        val hadPrivate = privateStore.hasPackage(pkg)
        val hadShared = packageParser.isInstalledOnSystem(context.packageManager, pkg)

        if (!hadPrivate && !hadShared) return@withContext UninstallPlan.NotFound
        noteRemoval(pkg)

        if (hadPrivate) {
            privateStore.delete(pkg)
            extensionTrust.revoke(pkg)
            scanMutex.withLock { privateParseCache.remove(pkg) }
        }

        if (hadShared) {
            if (hadPrivate) refresh()
            UninstallPlan.LaunchSystemUninstall(
                packageName = pkg,
                removedPrivateCopyFirst = hadPrivate,
            )
        } else {
            finishRemoval(pkg)
            refresh()
            UninstallPlan.RemovedPrivately
        }
    }

    /** Removes only the Grimoire-private copy for [pkg] (used when resolving signer conflicts). */
    suspend fun removePrivateCopyOnly(pkg: String) = withContext(Dispatchers.IO) {
        if (privateStore.hasPackage(pkg)) {
            privateStore.delete(pkg)
            extensionTrust.revoke(pkg)
            scanMutex.withLock { privateParseCache.remove(pkg) }
        }
        refresh()
    }

    /** Re-reads persisted settings for [pkg] and pushes them into its source. */
    fun reapplyPreferences(pkg: String) {
        scope.launch {
            _extensions.value.firstOrNull { it.info.packageName == pkg }?.let { applyPreferences(it) }
        }
    }

    /**
     * Re-pushes settings into every loaded source. Used by the global content-
     * language picker so a global change applies to non-overriding sources
     * without restarting the app.
     */
    fun reapplyAllPreferences() {
        scope.launch {
            _extensions.value.forEach { applyPreferences(it) }
        }
    }

    private suspend fun applyPreferences(loaded: LoadedExtension) {
        val pkg = loaded.info.packageName
        applySetting(pkg) {
            (loaded.source as? ConfigurableSource)?.let { configurable ->
                val prefs = configurable.getPreferences()
                val stored = sourceSettings.snapshot(pkg, prefs.map { it.key })
                // Type each stored string per its declaration (absent keys → default).
                val typed = prefs.mapNotNull { pref ->
                    val raw = stored[pref.key] ?: return@mapNotNull null
                    pref.key to when (pref) {
                        is SourcePreference.Switch -> PrefValue.Bool(raw.toBooleanStrictOrNull() ?: pref.default)
                        is SourcePreference.EditText ->
                            if (pref.isPassword) PrefValue.Sensitive(raw) else PrefValue.Str(raw)
                    }
                }.toMap()
                configurable.setPreferences(typed)
            }
        }
        applySetting(pkg) {
            (loaded.source as? MultiLanguageSource)?.setEnabledLanguages(
                sourceSettings.effectiveLanguages(pkg),
            )
        }
        applySetting(pkg) {
            (loaded.source as? MultiHostSource)?.setActiveHost(sourceSettings.activeHostNow(pkg))
        }
    }

    private suspend fun applySetting(pkg: String, block: suspend () -> Unit) {
        catchExtensionFailure(block)
            .onFailure { Log.e(TAG, "Failed to apply source settings [pkg=$pkg]", it) }
    }

    private suspend fun scanPackages() = scanMutex.withLock {
        val pm = context.packageManager

        val sharedMap = packageParser.getInstalledPackagesWithMetaAndSigners(pm)
            .mapNotNull { pkg -> packageParser.toInstalledInfo(pm, pkg) }
            .associateBy { it.packageName }

        val privateFiles = privateStore.listExtFiles()
        val seenPrivatePkgs = HashSet<String>()
        val privateCandidates = LinkedHashMap<String, PrivateScanCandidate>()

        for (extFile in privateFiles) {
            val filePkg = extFile.name.removeSuffix(PrivateExtensionStore.EXT_SUFFIX)
            seenPrivatePkgs.add(filePkg)
            val candidate = scanPrivateFile(extFile, filePkg)
            val keyPkg = when (candidate) {
                is PrivateScanCandidate.Valid -> candidate.info.packageName
                is PrivateScanCandidate.Failed -> candidate.info.packageName
            }
            privateCandidates[keyPkg] = candidate
        }
        privateParseCache.keys.retainAll(seenPrivatePkgs)

        val allPackages = (sharedMap.keys + privateCandidates.keys).toSortedSet()
        val loaded = mutableListOf<LoadedExtension>()

        for (pkg in allPackages) {
            val shared = sharedMap[pkg]
            val privateCandidate = privateCandidates[pkg]

            when (privateCandidate) {
                null -> {
                    if (shared != null) {
                        loader.load(shared)?.let(loaded::add)
                    }
                }
                is PrivateScanCandidate.Failed -> {
                    if (shared != null) {
                        val sharedLoaded = loader.load(shared.copy(hasSharedCopy = true, hasPrivateCopy = true))
                        if (sharedLoaded != null) {
                            loaded.add(sharedLoaded.copy(privateCopyFailure = privateCandidate.failure))
                        }
                    } else {
                        loaded.add(
                            LoadedExtension(
                                info = privateCandidate.info,
                                source = null,
                                loadFailure = privateCandidate.failure,
                            ),
                        )
                    }
                }
                is PrivateScanCandidate.Valid -> {
                    val selection = selectExtensionCandidate(shared = shared, private = privateCandidate.info)
                    var winner = selection.winner
                    if (selection.stalePrivateToDelete) {
                        val deleted = runCatching {
                            privateStore.deleteIfVersionAtMost(
                                pkg = pkg,
                                maxVersionCode = selection.winner.versionCode,
                                expectedLength = privateCandidate.fileLength,
                                expectedLastModified = privateCandidate.fileLastModified,
                            )
                        }.onFailure {
                            Log.w(TAG, "Failed to remove stale private copy for $pkg", it)
                        }.getOrDefault(false)
                        privateParseCache.remove(pkg)
                        if (!deleted) {
                            // A newer private copy was committed concurrently; keep hasPrivateCopy accurate.
                            winner = winner.copy(hasPrivateCopy = true)
                        }
                    }
                    val loadedWinner = loader.load(winner)
                    if (loadedWinner != null) {
                        val withFailure = if (selection.conflictPrivate != null) {
                            loadedWinner.copy(privateCopyFailure = ExtensionLoadFailure.CONFLICT)
                        } else {
                            loadedWinner
                        }
                        loaded.add(withFailure)
                    }
                }
            }
        }

        // Release cached class loaders for extensions that are no longer
        // installed so they don't linger for the life of the process.
        loader.retainOnly(loaded.filter { it.source != null }.map { it.info.packageName }.toSet())
        // Ids are package-derived so a collision should be impossible; log loudly
        // if two ever hash alike rather than mis-attribute novels silently.
        loaded.groupBy { it.id }
            .filterValues { it.size > 1 }
            .forEach { (id, dupes) ->
                Log.e(TAG, "Source id collision $id: ${dupes.joinToString { it.info.packageName }}")
            }

        // Apply settings before publishing. Keep failed sources reachable so users
        // can repair their settings, and don't let one failure hide every source.
        val compatible = loaded.filter { it.isCompatible }
        compatible.forEach { applyPreferences(it) }
        _installedExtensions.value = loaded
        _extensions.value = compatible
        trackInstallChanges(loaded)
    }

    private suspend fun scanPrivateFile(extFile: File, filePkg: String): PrivateScanCandidate {
        val key = ParseCacheKey(
            path = extFile.path,
            length = extFile.length(),
            lastModified = extFile.lastModified(),
            receiptLastModified = privateStore.receiptLastModified(filePkg),
        )
        privateParseCache[filePkg]?.let { (cachedKey, cachedCandidate) ->
            if (cachedKey == key) return cachedCandidate
        }

        val receipt = privateStore.readReceipt(filePkg)
        val parsed = packageParser.parseArchive(context.packageManager, extFile)
        val candidate = buildPrivateCandidate(extFile, filePkg, receipt, parsed)
        privateParseCache[filePkg] = key to candidate
        return candidate
    }

    private suspend fun buildPrivateCandidate(
        extFile: File,
        filePkg: String,
        receipt: PrivateExtensionReceipt?,
        parsed: ParsedExtensionArchive?,
    ): PrivateScanCandidate {
        val contentKey = "${extFile.length()}:${extFile.lastModified()}:${receipt?.sha256.orEmpty()}"
        if (parsed == null) {
            return PrivateScanCandidate.Failed(
                info = stubPrivateInfo(filePkg, extFile.path, receipt, contentKey),
                failure = ExtensionLoadFailure.INVALID_FILE,
            )
        }
        if (parsed.packageName != filePkg) {
            return PrivateScanCandidate.Failed(
                info = parsed.toExtensionInfo(ExtensionOrigin.PRIVATE, extFile.path, contentKey)
                    .copy(packageName = filePkg),
                failure = ExtensionLoadFailure.UNTRUSTED,
            )
        }
        val trusted = extensionTrust.verifyLoadedPrivateArchive(parsed, receipt)
        if (!trusted) {
            return PrivateScanCandidate.Failed(
                info = parsed.toExtensionInfo(ExtensionOrigin.PRIVATE, extFile.path, contentKey),
                failure = ExtensionLoadFailure.UNTRUSTED,
            )
        }
        return PrivateScanCandidate.Valid(
            info = parsed.toExtensionInfo(ExtensionOrigin.PRIVATE, extFile.path, contentKey),
            fileLength = extFile.length(),
            fileLastModified = extFile.lastModified(),
        )
    }

    private fun stubPrivateInfo(
        pkg: String,
        apkPath: String,
        receipt: PrivateExtensionReceipt?,
        contentKey: String,
    ): ExtensionInfo = ExtensionInfo(
        packageName = pkg,
        label = pkg,
        versionName = receipt?.versionName.orEmpty(),
        versionCode = receipt?.versionCode ?: 0L,
        sourceClassName = "",
        apkPath = apkPath,
        minimumApiVersion = receipt?.minApi,
        origin = ExtensionOrigin.PRIVATE,
        signerSha256 = receipt?.signerSha256.orEmpty(),
        contentKey = contentKey,
        hasSharedCopy = false,
        hasPrivateCopy = true,
    )

    /**
     * Emits install/uninstall analytics from the diff between this scan and the
     * previous one — the one place that sees every add/remove regardless of path
     * (private install, repo install, sideload, system settings). The first scan
     * only seeds the baseline. Dropped when usage analytics is disabled.
     */
    private fun trackInstallChanges(loaded: List<LoadedExtension>) {
        val current = loaded.associateBy { it.info.packageName }
        val previous = trackedSources
        trackedSources = current
        if (previous == null) return
        (current - previous.keys).values.forEach {
            analytics.trackSource(AnalyticsEvent.EXTENSION_INSTALLED, it.id, it.info.label)
        }
        (previous - current.keys).values.forEach {
            analytics.trackSource(AnalyticsEvent.EXTENSION_UNINSTALLED, it.id, it.info.label)
        }
    }
}
