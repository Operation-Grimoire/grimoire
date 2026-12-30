package io.grimoire.app.extension.repo

import android.util.Log
import io.grimoire.app.data.local.dao.RepoDao
import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.data.preferences.AppPreferences
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.extension.LoadedExtension
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ExtensionRepository"

@Singleton
class ExtensionRepository @Inject constructor(
    private val repoDao: RepoDao,
    internal val access: RepositoryAccess,
    private val fetcher: ExtensionIndexFetcher,
    private val extensionManager: ExtensionManager,
    private val appPreferences: AppPreferences,
) {
    // Process-lifetime scope: this @Singleton lives for the whole app session.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val reposFlow: Flow<List<RepoEntity>> = repoDao.getAllFlow()

    private val _items = MutableStateFlow<List<ExtensionItem>>(emptyList())
    val items: StateFlow<List<ExtensionItem>> = _items.asStateFlow()

    // Tracks which repository supplied each RemoteExtension in the latest merge.
    @Volatile
    private var lastRemoteByPkg: Map<String, Pair<RemoteExtension, RepoEntity>> = emptyMap()

    private val _isFetching = MutableStateFlow(false)
    val isFetching: StateFlow<Boolean> = _isFetching.asStateFlow()

    /** False until the first local scan has published [items], so an empty list is not mistaken for "none". */
    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    /**
     * Enabled repos whose index failed to load on the last refresh, excluding
     * [authRequiredRepos], which have their own prompt.
     */
    private val _failedRepos = MutableStateFlow<List<RepoEntity>>(emptyList())
    val failedRepos: StateFlow<List<RepoEntity>> = _failedRepos.asStateFlow()

    /**
     * Set when at least one enabled repo's index returned 401/404 from a
     * github.com host — the user almost certainly needs to connect their
     * GitHub account before that repo will load. UI consumes this to surface
     * a connect prompt. Cleared on the next refresh that doesn't see one.
     */
    private val _authRequiredRepos = MutableStateFlow<List<RepoEntity>>(emptyList())
    val authRequiredRepos: StateFlow<List<RepoEntity>> = _authRequiredRepos.asStateFlow()

    /**
     * True after the last refresh hit a GitHub 403 rate limit. The UI uses this
     * to prompt the user to connect their GitHub account (5,000/hr) instead of
     * the 60/hr anonymous bucket. Only emits a fresh value when it changes, so
     * a dismissed prompt won't keep re-firing on identical refreshes.
     */
    private val _rateLimited = MutableStateFlow(false)
    val rateLimited: StateFlow<Boolean> = _rateLimited.asStateFlow()

    /** Count of installed extensions that have a newer version in an enabled repo. */
    val updateCount: StateFlow<Int> = items
        .map { list -> list.count { it is ExtensionItem.Installed && it.hasUpdate } }
        .stateIn(scope, SharingStarted.Eagerly, 0)

    /** Planner input before merging sources by package. Never initiate a refresh for an offer. */
    internal suspend fun cachedOfficialPackages(): Set<String>? = withContext(Dispatchers.IO) {
        fetcher.cachedOfficialPackages(repoDao.getEnabled())
    }

    /** Returns the [RepoEntity] that supplied [pkg] in the most recent index load, if known. */
    fun repoFor(pkg: String): RepoEntity? = lastRemoteByPkg[pkg]?.second

    /**
     * Resolves the [RepoEntity] owning [entry], falling back to scanning cached
     * indexes from enabled repos if [refresh] hasn't populated [lastRemoteByPkg] yet.
     */
    suspend fun resolveRepoFor(entry: RemoteExtension): RepoEntity? {
        lastRemoteByPkg[entry.pkg]?.takeIf { it.first == entry }?.let { return it.second }
        var resolved: RepoEntity? = null
        for (repo in repoDao.getEnabled()) {
            val entries = fetcher.loadCached(repo.indexUrl) ?: continue
            if (entry in entries) {
                resolved = repo
            }
        }
        return resolved
    }

    // Serialize publication (including the disk cache), never network requests.
    private val publication = Mutex()
    private var generation = 0L

    private fun publish(entries: Map<String, Pair<RemoteExtension, RepoEntity>>) {
        lastRemoteByPkg = entries
        val installed = extensionManager.installedExtensions.value.associateBy { it.info.packageName }
        _items.value = merge(installed, entries.mapValues { it.value.first })
        _loaded.value = true
    }

    private fun cachedEntries(repos: List<RepoEntity>) = buildMap<String, Pair<RemoteExtension, RepoEntity>> {
        for (repo in repos) {
            fetcher.loadCached(repo.indexUrl)?.forEach { put(it.pkg, it to repo) }
        }
    }

    /** An install changes the merge, not the outstanding request for fresher indexes. */
    suspend fun remerge(reloadCatalogs: Boolean = false) = withContext(Dispatchers.IO) {
        publication.withLock {
            if (reloadCatalogs) {
                generation++
                _isFetching.value = false
            }
            publish(if (reloadCatalogs || !_loaded.value) cachedEntries(repoDao.getEnabled()) else lastRemoteByPkg)
        }
    }

    suspend fun refresh() {
        val request = publication.withLock {
            _isFetching.value = true
            ++generation
        }
        try {
            extensionManager.refresh()
            val enabledRepos = repoDao.getEnabled()

            // Fast path: emit installed extensions and any cached index immediately,
            // so what is on the device never waits for the network.
            val cached = withContext(Dispatchers.IO) { cachedEntries(enabledRepos) }
            publication.withLock {
                if (generation != request) return
                publish(cached)
            }

            // Slow path: fetch fresh index, then re-emit.
            val fresh = mutableMapOf<String, Pair<RemoteExtension, RepoEntity>>()
            val failed = mutableListOf<RepoEntity>()
            val authRequired = mutableListOf<RepoEntity>()
            var rateLimited = false
            for (repo in enabledRepos) {
                val response = fetcher.fetch(repo.indexUrl, cache = false) {}
                val result = withContext(Dispatchers.IO) {
                    publication.withLock {
                        if (generation != request) return@withContext null
                        response.mapCatching { list -> list.also { fetcher.remember(repo.indexUrl, it) } }
                    }
                } ?: return
                result
                    .onSuccess { list -> list.forEach { fresh[it.pkg] = it to repo } }
                    .onFailure { e ->
                        Log.w(TAG, "Loading extension repository failed (${e.javaClass.simpleName})")
                        if (e is IndexAuthRequiredException) authRequired.add(repo) else failed.add(repo)
                        if (e is GitHubRateLimitException) rateLimited = true
                        // A transient fetch failure shouldn't blank a repo that
                        // loaded fine moments ago — keep its cached entries so
                        // the list doesn't collapse to installed-only. A
                        // successful repo's fresh data still wins (assignment
                        // above overrides putIfAbsent here).
                        fetcher.loadCached(repo.indexUrl)?.forEach {
                            fresh.putIfAbsent(it.pkg, it to repo)
                        }
                    }
            }

            publication.withLock {
                if (generation != request) return
                _failedRepos.value = failed
                _authRequiredRepos.value = authRequired
                _rateLimited.value = rateLimited
                publish(fresh)
            }
        } finally {
            withContext(NonCancellable) {
                publication.withLock {
                    if (generation == request) {
                        _loaded.value = true
                        _isFetching.value = false
                    }
                }
            }
        }
    }

    /**
     * Refreshes the index off the main thread so installed-extension updates are
     * detected on app launch, without the user opening the extension manager.
     * Seeds the bundled default repo first (one-time) so a fresh install has the
     * official extension catalogue available without any manual setup.
     */
    fun checkForUpdatesOnLaunch() {
        scope.launch {
            runCatching { seedDefaultReposIfNeeded() }
            runCatching { refresh() }
        }
    }

    /**
     * Inserts the official Grimoire extension repo on first run. Guarded by a
     * persisted flag (not by "is the table empty") so removing the default repo
     * is respected — it won't reappear on the next launch. The insert itself is
     * a no-op if a repo with the same index URL already exists (unique index +
     * IGNORE), so a user who added it manually won't get a duplicate.
     */
    private suspend fun seedDefaultReposIfNeeded() {
        if (appPreferences.defaultReposSeeded.changes().first()) return
        access.add(RepoEntity(name = DEFAULT_REPO_NAME, indexUrl = DEFAULT_REPO_INDEX_URL))
        appPreferences.defaultReposSeeded.set(true)
    }

    private fun merge(
        installed: Map<String, LoadedExtension>,
        remote: Map<String, RemoteExtension>,
    ): List<ExtensionItem> {
        val merged = mutableListOf<ExtensionItem>()
        for ((pkg, rem) in remote) {
            val load = installed[pkg]
            merged.add(if (load != null) ExtensionItem.Installed(load, rem) else ExtensionItem.Available(rem))
        }
        for ((pkg, load) in installed) {
            if (pkg !in remote) merged.add(ExtensionItem.InstalledOnly(load))
        }
        return merged.sortedBy { it.name.lowercase() }
    }

    /**
     * Index entries (with install state) whose declared NovelUpdates groups
     * intersect [groups], matched case-insensitively. Reads each enabled repo's
     * cached index, falling back to a network fetch only when no cache exists —
     * so opening a NovelUpdates series can surface a "read with this source"
     * link without forcing a full refresh. Returns [ExtensionItem.Installed]
     * when the matched extension is installed and usable, else
     * [ExtensionItem.Available].
     */
    suspend fun extensionsForNovelUpdatesGroups(groups: Collection<String>): List<ExtensionItem> {
        val wanted = groups.mapNotNull { normalizeGroupKey(it).takeIf(String::isNotEmpty) }.toSet()
        if (wanted.isEmpty()) return emptyList()

        extensionManager.refresh()
        val request = publication.withLock { generation }
        val remotes = mutableMapOf<String, Pair<RemoteExtension, RepoEntity>>()
        for (repo in repoDao.getEnabled()) {
            val list = fetcher.loadCached(repo.indexUrl) ?: run {
                val fetched = fetcher.fetch(repo.indexUrl, cache = false) {}.getOrNull() ?: return@run null
                // Install needs the supplying repository. Fill a missing cache only.
                withContext(Dispatchers.IO) {
                    publication.withLock {
                        fetcher.loadCached(repo.indexUrl) ?: if (generation == request) {
                            runCatching { fetcher.remember(repo.indexUrl, fetched) }.getOrNull()?.let { fetched }
                        } else null
                    }
                }
            }
            list?.forEach { remotes[it.pkg] = it to repo }
        }
        // A group lookup is independent of the Extensions screen and its current refresh.
        val installed = extensionManager.extensions.value.associateBy { it.info.packageName }
        return remotes.values
            .map { it.first }
            .filter { rem -> rem.novelUpdatesGroups.any { normalizeGroupKey(it) in wanted } }
            .map { rem ->
                installed[rem.pkg]?.let { ExtensionItem.Installed(it, rem) }
                    ?: ExtensionItem.Available(rem)
            }
            .sortedBy { it.name.lowercase() }
    }

    /**
     * Collapses a NovelUpdates group identifier to a comparison key: lowercase,
     * alphanumeric only. This bridges the gap between a declared display name
     * ("Cale Red Hair") and the slug/handle NU actually shows ("caleredhair"),
     * so either form a source declares matches what's scraped from a release.
     */
    private fun normalizeGroupKey(s: String): String =
        s.lowercase().filter(Char::isLetterOrDigit)

    suspend fun addRepo(name: String, indexUrl: String) =
        access.add(RepoEntity(name = name, indexUrl = indexUrl))

    suspend fun updateRepo(repo: RepoEntity) = access.update(repo)

    suspend fun deleteRepo(repo: RepoEntity) = access.delete(repo)

    companion object {
        // The official first-party extension catalogue, shipped enabled by
        // default. The index is the `index.json` asset on the repo's rolling
        // `latest` release.
        const val DEFAULT_REPO_NAME = "Grimoire Extensions"
        const val DEFAULT_REPO_INDEX_URL =
            "https://github.com/Operation-Grimoire/grimoire-extensions/" +
                "releases/download/latest/index.json"
    }
}
