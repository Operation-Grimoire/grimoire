package io.grimoire.app.ui.screen.browse

import android.content.Context
import androidx.compose.foundation.lazy.LazyListState
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.api.model.novel.Novel
import io.grimoire.app.data.library.LibraryAccess
import io.grimoire.app.data.preferences.BrowsePreferences
import io.grimoire.app.data.preferences.IncognitoManager
import io.grimoire.app.data.preferences.Preference
import io.grimoire.app.data.preferences.stateIn
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.extension.UninstallPlan
import io.grimoire.app.extension.repo.ExtensionItem
import io.grimoire.app.extension.repo.ExtensionRepository
import io.grimoire.app.util.AppLocale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class GlobalSearchResult(
    val sourceName: String,
    val packageName: String,
    val sourceId: Long,
    val novels: List<Novel> = emptyList(),
    val isLoading: Boolean = true,
    val error: String? = null,
)

/**
 * Projected source list for the Browse home: the pinned sources, the remaining
 * sources grouped by language (both already name/language-filtered), and the full
 * set of available language codes for the filter chips (independent of the active
 * language filter so the chips stay stable).
 */
data class BrowseSourcesUi(
    val pinned: List<ExtensionItem> = emptyList(),
    val byLanguage: Map<String, List<ExtensionItem>> = emptyMap(),
    val languages: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = pinned.isEmpty() && byLanguage.isEmpty()
}

data class BrowseInstalledSources(
    val usable: List<ExtensionItem> = emptyList(),
    val hasUnavailable: Boolean = false,
)

/** Keep unavailable APKs out of navigation without claiming they aren't installed. */
internal fun projectInstalledBrowseSources(items: List<ExtensionItem>): BrowseInstalledSources {
    val installed = items.filter { it is ExtensionItem.Installed || it is ExtensionItem.InstalledOnly }
    return BrowseInstalledSources(
        usable = installed.filter { it.isCompatible },
        hasUnavailable = installed.any { !it.isCompatible },
    )
}

@HiltViewModel
class BrowseViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val repository: ExtensionRepository,
    private val extensionManager: ExtensionManager,
    access: LibraryAccess,
    private val browsePreferences: BrowsePreferences,
    private val privacy: IncognitoManager,
    private val hiddenAuth: HiddenCategoriesAuthManager,
) : ViewModel() {

    /** True whenever searches should stay out of saved state (Incognito or unlocked hidden session). */
    val isPrivateSearch: StateFlow<Boolean> = combine(
        privacy.enabled,
        hiddenAuth.isUnlocked,
    ) { incognito, unlocked -> incognito || unlocked }
        .stateIn(viewModelScope, SharingStarted.Eagerly, privacy.enabled.value || hiddenAuth.isUnlocked.value)

    /** Resources in the in-app UI language, for error text surfaced to the screen. */
    private val localizedContext = AppLocale.wrap(context)

    val libraryKeys: StateFlow<Set<Pair<Long, String>>> = access.catalogFavorites()
        .map { keys -> keys.mapTo(HashSet(keys.size)) { it.sourceId to it.url } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** Null until the first scan of installed extensions ends. */
    val installed: StateFlow<BrowseInstalledSources?> =
        combine(repository.items, repository.loaded) { items, loaded ->
            if (loaded) projectInstalledBrowseSources(items) else null
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Installed extensions with an update available — badges the manage-extensions button. */
    val extensionUpdateCount: StateFlow<Int> = repository.updateCount

    internal val search = GlobalSearch(
        viewModelScope,
        browsePreferences.pinnedSources,
        extensionManager::awaitReady,
        { searchTargets(extensionManager.extensions.value) },
        localizedContext::loadErrorMessage,
    )
    val pinnedPackages = search.pinnedPackages

    /**
     * Held in the VM (not remembered in the screen) so the Browse scroll
     * position survives navigating to a novel and back. rememberLazyListState's
     * saver would clamp the restored index to the top while the source list is
     * momentarily short on return; a persistent state object avoids that.
     */
    val listState = LazyListState()

    val showNovelUpdates: StateFlow<Boolean> = browsePreferences.showNovelUpdates.stateIn(viewModelScope)

    private val duplicatePinned: StateFlow<Boolean> =
        browsePreferences.duplicatePinnedInLanguages.stateIn(viewModelScope)

    private val _nameFilter = MutableStateFlow("")
    val nameFilter: StateFlow<String> = _nameFilter.asStateFlow()

    private val _languageFilter = MutableStateFlow<String?>(null)
    val languageFilter: StateFlow<String?> = _languageFilter.asStateFlow()

    /** FIFO queue of package names awaiting sequential Android system uninstall dialogs. */
    private val _pendingSystemUninstalls = MutableStateFlow<List<String>>(emptyList())
    val pendingSystemUninstalls: StateFlow<List<String>> = _pendingSystemUninstalls.asStateFlow()

    fun setNameFilter(query: String) { _nameFilter.value = query }
    fun setLanguageFilter(lang: String?) { _languageFilter.value = lang }

    fun clearFilters() {
        _nameFilter.value = ""
        _languageFilter.value = null
    }

    /** Uninstalls [packages] via [ExtensionManager.uninstall]; private copies remove immediately, shared copies queue sequentially. */
    fun uninstall(packages: Set<String>) {
        if (packages.isEmpty()) return
        viewModelScope.launch {
            val systemQueue = mutableListOf<String>()
            var changed = false
            for (pkg in packages) {
                when (val plan = extensionManager.uninstall(pkg)) {
                    UninstallPlan.RemovedPrivately -> changed = true
                    is UninstallPlan.LaunchSystemUninstall -> {
                        if (plan.removedPrivateCopyFirst) changed = true
                        systemQueue.add(plan.packageName)
                    }
                    UninstallPlan.NotFound -> {}
                }
            }
            if (changed) repository.remerge()
            if (systemQueue.isNotEmpty()) {
                _pendingSystemUninstalls.update { current ->
                    val existing = current.toSet()
                    current + systemQueue.filter { it !in existing }
                }
            }
        }
    }

    fun onSystemUninstallResult(pkg: String) {
        _pendingSystemUninstalls.update { list ->
            if (list.firstOrNull() == pkg) list.drop(1) else list.filterNot { it == pkg }
        }
        viewModelScope.launch {
            extensionManager.finishRemoval(pkg)
            extensionManager.refresh()
            repository.remerge()
        }
    }

    /** Pin or unpin a batch of sources at once (used by the selection action bar). */
    fun setPinned(packages: Set<String>, pinned: Boolean) {
        if (packages.isEmpty()) return
        viewModelScope.launch {
            val current = pinnedPackages.filterNotNull().first()
            val next = if (pinned) current + packages else current - packages
            browsePreferences.pinnedSources.set(next)
        }
    }

    @OptIn(FlowPreview::class)
    val sourcesUi: StateFlow<BrowseSourcesUi?> = combine(
        installed,
        pinnedPackages.filterNotNull(),
        _nameFilter.debounce(120L),
        _languageFilter,
        duplicatePinned,
    ) { installed, pinned, query, langFilter, duplicate ->
        val sources = installed?.usable ?: return@combine null
        val q = query.trim()
        val languages = sources.map { it.lang.uppercase() }.distinct().sorted()
        val nameMatched =
            if (q.isBlank()) sources else sources.filter { it.name.contains(q, ignoreCase = true) }
        val langMatched =
            if (langFilter == null) nameMatched else nameMatched.filter { it.lang.uppercase() == langFilter }
        // Pinned honours the active language filter too — derive it from the
        // language-matched set, not just the name-matched one.
        val pinnedList = langMatched
            .filter { it.packageName in pinned }
            .sortedBy { it.name.lowercase() }
        // Pinned sources show in the Pinned section; only repeat them under their
        // language group when the user opts into duplicates.
        val langPool = if (duplicate) langMatched else langMatched.filter { it.packageName !in pinned }
        val byLanguage = langPool
            .sortedBy { it.name.lowercase() }
            .groupBy { it.lang.uppercase() }
            .toSortedMap()
        BrowseSourcesUi(pinned = pinnedList, byLanguage = byLanguage, languages = languages)
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    init {
        viewModelScope.launch { repository.refresh() }
    }
}

internal const val KEY_GLOBAL_SEARCH_SEEDED = "global_search_seeded"
internal const val KEY_GLOBAL_SEARCH_DRAFT = "global_search_draft"

/** Views over one global search. Pinned is offered only when something is pinned. */
internal enum class SearchTab { PINNED, WITH_RESULTS, ALL }

internal class GlobalSearch(
    private val viewModelScope: CoroutineScope,
    pins: Preference<Set<String>>,
    private val awaitReady: suspend () -> Unit,
    private val availableTargets: () -> List<SearchTarget>,
    private val errorMessage: (Throwable) -> String,
) {
    // An empty set permits sending the title to every source. Null means we don't know yet.
    val pinnedPackages = pins.changes().stateIn<Set<String>?>(viewModelScope, SharingStarted.Eagerly, null)

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _searchResults = MutableStateFlow<List<GlobalSearchResult>>(emptyList())
    val searchResults: StateFlow<List<GlobalSearchResult>> = _searchResults.asStateFlow()

    /** The query behind [searchResults]; null before the first search. */
    private val _submittedQuery = MutableStateFlow<String?>(null)
    val submittedQuery: StateFlow<String?> = _submittedQuery.asStateFlow()

    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

    private var searchJob: Job? = null
    private var extendJob: Job? = null
    private val retryJobs = mutableMapOf<String, Job>()
    private var searchGeneration = 0L

    /**
     * True once the current query has been sent to every source, not just the
     * pinned ones. A search submitted from the Pinned tab stays pinned-only
     * until the user visits a wider tab (the screen then calls
     * [extendSearchToAllSources]) — no background traffic for tabs never seen.
     */
    private val _searchedAllSources = MutableStateFlow(false)
    val searchedAllSources: StateFlow<Boolean> = _searchedAllSources.asStateFlow()

    private val _selectedTab = MutableStateFlow(SearchTab.PINNED)
    val selectedTab: StateFlow<SearchTab> = _selectedTab.asStateFlow()

    /** One scroll state per tab so switching between a long list and a short list keeps each position. */
    val listStates: Map<SearchTab, LazyListState> = SearchTab.entries.associateWith { LazyListState() }

    private val attachedEntries = HashSet<String>()

    /**
     * Consumes a route seed at most once per navigation entry, including across Android process
     * restoration. After process loss, an ordinary edited draft is restored into the field without
     * auto-submitting; a private search starts blank.
     */
    fun attachEntry(
        entryId: String,
        savedStateHandle: SavedStateHandle,
        seedQuery: String?,
        allowDraftSave: Boolean,
    ) {
        if (!attachedEntries.add(entryId)) return
        val alreadySeeded = savedStateHandle.get<Boolean>(KEY_GLOBAL_SEARCH_SEEDED) == true
        if (!alreadySeeded && !seedQuery.isNullOrBlank()) {
            savedStateHandle[KEY_GLOBAL_SEARCH_SEEDED] = true
            if (allowDraftSave) savedStateHandle[KEY_GLOBAL_SEARCH_DRAFT] = seedQuery
            else savedStateHandle.remove<String>(KEY_GLOBAL_SEARCH_DRAFT)
            setQuery(seedQuery)
            submitSearch(pinnedOnly = true)
            return
        }
        if (allowDraftSave) {
            val draft = savedStateHandle.get<String>(KEY_GLOBAL_SEARCH_DRAFT).orEmpty()
            if (draft.isNotEmpty() && _searchQuery.value.isEmpty() && _submittedQuery.value == null) {
                setQuery(draft)
            }
        } else {
            savedStateHandle.remove<String>(KEY_GLOBAL_SEARCH_DRAFT)
        }
    }

    /** Updates the live query and persists ordinary drafts in [savedStateHandle] when allowed. */
    fun updateDraft(
        query: String,
        savedStateHandle: SavedStateHandle?,
        allowDraftSave: Boolean,
    ) {
        setQuery(query)
        if (savedStateHandle == null) return
        if (allowDraftSave) savedStateHandle[KEY_GLOBAL_SEARCH_DRAFT] = query
        else savedStateHandle.remove<String>(KEY_GLOBAL_SEARCH_DRAFT)
    }

    /** Selects a tab and, if a wider tab was chosen on a pinned-only search, widens once. */
    fun selectTab(tab: SearchTab) {
        _selectedTab.value = tab
        if (tab != SearchTab.PINNED && _submittedQuery.value != null && !_searchedAllSources.value) {
            extendSearchToAllSources()
        }
    }

    fun setQuery(q: String) {
        _searchQuery.value = q
        if (q.isBlank()) {
            cancelSearches()
            _searchResults.value = emptyList()
            _submittedQuery.value = null
            _isSearching.value = false
            _searchedAllSources.value = false
        }
    }

    /**
     * Runs the query against the current tab's scope: only pinned sources when
     * submitted from the Pinned tab, every source otherwise.
     */
    fun submitSearch(pinnedOnly: Boolean) {
        val q = _searchQuery.value.trim()
        if (q.isBlank()) return
        cancelSearches()
        if (pinnedOnly) _selectedTab.value = SearchTab.PINNED
        _submittedQuery.value = q
        _searchResults.value = emptyList()
        _isSearching.value = true
        _searchedAllSources.value = false
        val generation = searchGeneration
        // A wider tab is an explicit choice only after the saved tabs are known.
        val preferPins = pinnedOnly || pinnedPackages.value == null
        searchJob = viewModelScope.launch {
            awaitReady()
            val pinned = pinnedPackages.filterNotNull().first()
            if (searchGeneration != generation) return@launch
            val scopePinned = preferPins && pinned.isNotEmpty()
            val all = availableTargets()
            val targets = if (scopePinned) all.filter { it.packageName in pinned } else all
            _searchedAllSources.value = !scopePinned
            _searchResults.value = targets.map { it.pending() }
            if (targets.isEmpty()) {
                _isSearching.value = false
                return@launch
            }
            runQueries(q, targets, generation)
        }
    }

    /**
     * Extends a pinned-only search to the remaining sources — fired when the
     * user first visits the With results / All tab. Loaded results are kept;
     * only the not-yet-queried sources go out.
     */
    fun extendSearchToAllSources() {
        // Wait until the initial targets have been chosen before widening.
        if (_searchedAllSources.value || (_isSearching.value && _searchResults.value.isEmpty())) return
        val q = _submittedQuery.value ?: return
        _searchedAllSources.value = true

        val queriedPkgs = _searchResults.value.mapTo(HashSet()) { it.packageName }
        val targets = availableTargets().filter { it.packageName !in queriedPkgs }
        if (targets.isEmpty()) return

        val generation = searchGeneration
        _searchResults.update { it + targets.map { target -> target.pending() } }
        _isSearching.value = true
        extendJob = viewModelScope.launch { runQueries(q, targets, generation) }
    }

    /**
     * Retries one failed source for the current submitted query. Loaded sources
     * stay as they are, other still-running searches keep going, and double taps
     * while this source is already retrying do nothing.
     */
    fun retrySource(packageName: String) {
        val q = _submittedQuery.value ?: return
        val current = _searchResults.value.firstOrNull { it.packageName == packageName } ?: return
        if (current.isLoading || current.error == null) return
        if (retryJobs[packageName]?.isActive == true) return
        val target = availableTargets().firstOrNull { it.packageName == packageName } ?: return

        val generation = searchGeneration
        _searchResults.update { list ->
            list.map { if (it.packageName == packageName) target.pending() else it }
        }
        _isSearching.value = true
        val job = viewModelScope.launch { runQueries(q, listOf(target), generation) }
        retryJobs[packageName] = job
        job.invokeOnCompletion { if (retryJobs[packageName] === job) retryJobs.remove(packageName) }
    }

    private fun cancelSearches() {
        searchGeneration++
        searchJob?.cancel()
        extendJob?.cancel()
        // A retry that ends at once takes itself out of the map.
        retryJobs.values.toList().forEach { it.cancel() }
        retryJobs.clear()
    }

    /**
     * Searches [targets] and lists each answer below the ones already shown.
     * Only once nothing is pending are the sources ranked by relevance.
     */
    private suspend fun runQueries(query: String, targets: List<SearchTarget>, generation: Long) {
        searchSources(query, targets, errorMessage) { finished ->
            if (searchGeneration != generation) return@searchSources
            _searchResults.update { withFinishedSource(it, finished) }
        }
        if (searchGeneration != generation) return
        // The pinned, wider, and retried searches can overlap; the last one to end finishes up.
        if (_searchResults.value.any { it.isLoading }) return
        _searchResults.update { sortGlobalSearchResults(it, query) }
        _isSearching.value = false
    }

    fun clearSearch() {
        cancelSearches()
        _searchQuery.value = ""
        _searchResults.value = emptyList()
        _submittedQuery.value = null
        _isSearching.value = false
        _searchedAllSources.value = false
        _selectedTab.value = SearchTab.PINNED
    }
}
