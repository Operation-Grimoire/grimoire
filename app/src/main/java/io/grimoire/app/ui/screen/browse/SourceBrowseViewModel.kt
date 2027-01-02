package io.grimoire.app.ui.screen.browse

import android.content.Context
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.api.model.filter.Filter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.network.CloudflareException
import io.grimoire.api.source.feature.ConfigurableSource
import io.grimoire.api.source.feature.FilterSource
import io.grimoire.api.source.feature.LatestSource
import io.grimoire.api.source.feature.MultiHostSource
import io.grimoire.api.source.feature.MultiLanguageSource
import io.grimoire.api.source.feature.PopularSource
import io.grimoire.api.source.feature.SearchSource
import io.grimoire.api.source.SourceInfo
import io.grimoire.app.R
import io.grimoire.app.data.library.LibraryAccess
import io.grimoire.app.data.preferences.BrowseDisplayMode
import io.grimoire.app.data.preferences.BrowsePreferences
import io.grimoire.app.data.preferences.stateIn
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.util.AppLocale
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val TAG = "SourceBrowseVM"

enum class BrowseMode { POPULAR, LATEST, SEARCH }

sealed interface FilterLoadState {
    /** Source has no filters at all. */
    data object None : FilterLoadState
    /** Source has only static filters — ready to use immediately. */
    data object Ready : FilterLoadState
    /** Source has dynamic filters that haven't been fetched yet. */
    data object NeedsLoad : FilterLoadState
    data object Loading : FilterLoadState
    data object Loaded : FilterLoadState
    data class Error(val message: String) : FilterLoadState
}

@HiltViewModel
class SourceBrowseViewModel @Inject constructor(
    @ApplicationContext context: Context,
    savedStateHandle: SavedStateHandle,
    private val extensionManager: ExtensionManager,
    private val browsePreferences: BrowsePreferences,
    access: LibraryAccess,
) : ViewModel() {

    /** Resources in the in-app UI language, for error text surfaced to the screen. */
    private val localizedContext = AppLocale.wrap(context)

    val packageName: String = checkNotNull(savedStateHandle["pkg"])

    val libraryUrls: StateFlow<Set<String>> = extensionManager.extensions
        .map { list -> list.firstOrNull { it.info.packageName == packageName }?.id }
        .distinctUntilChanged()
        .flatMapLatest { sourceId ->
            if (sourceId == null) flowOf(emptySet())
            else access.catalogFavorites(sourceId).map { books -> books.mapTo(hashSetOf()) { it.url } }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    val displayMode: StateFlow<BrowseDisplayMode> = browsePreferences.displayMode.stateIn(viewModelScope)
    val gridColumns: StateFlow<Int> = browsePreferences.gridColumns.stateIn(viewModelScope)

    private val loaded get() = extensionManager.extensions.value
        .firstOrNull { it.info.packageName == packageName }

    // Per-capability views of the loaded source — a source opts into each by
    // declaring the matching interface.
    private val popularSource: PopularSource? get() = loaded?.source as? PopularSource
    private val latestSource: LatestSource? get() = loaded?.source as? LatestSource
    private val searchSource: SearchSource? get() = loaded?.source as? SearchSource
    private val filterSource: FilterSource? get() = loaded?.source as? FilterSource

    val supportsPopular: Boolean get() = loaded?.source is PopularSource
    val supportsLatest: Boolean get() = loaded?.source is LatestSource
    val supportsSearch: Boolean get() = loaded?.source is SearchSource
    val supportsFilters: Boolean get() = loaded?.source is FilterSource

    val isConfigurable: Boolean
        get() = loaded?.source is ConfigurableSource ||
            loaded?.source is MultiLanguageSource ||
            loaded?.source is MultiHostSource

    val sourceName: String get() = loaded?.info?.label?.substringAfter(": ", loaded?.info?.label.orEmpty()).orEmpty()
        .ifEmpty { packageName }

    val sourceBaseUrl: String get() = loaded?.source?.javaClass
        ?.getAnnotation(SourceInfo::class.java)?.baseUrl ?: ""

    val supportsSearchWithFilters: Boolean
        get() = runCatching { searchSource?.supportsSearchWithFilters ?: false }
            .onFailure { Log.e(TAG, "Failed to read search capabilities [pkg=$packageName]", it) }
            .getOrDefault(false)

    private val _filters = MutableStateFlow<List<Filter<*>>>(emptyList())
    val filters: StateFlow<List<Filter<*>>> = _filters.asStateFlow()

    private val _filterLoadState = MutableStateFlow<FilterLoadState>(FilterLoadState.None)
    val filterLoadState: StateFlow<FilterLoadState> = _filterLoadState.asStateFlow()

    private val pager = SourceBrowsePager(
        scope = viewModelScope,
        errorMessage = { failure, page ->
            Log.e(TAG, "Load failed [mode=${_mode.value} page=$page pkg=$packageName]", failure)
            if (failure is CloudflareException) {
                localizedContext.getString(R.string.source_browse_cloudflare_description, sourceName)
            } else {
                localizedContext.loadErrorMessage(failure)
            }
        },
        request = ::pageRequest,
    )
    val novels: StateFlow<List<Novel>> = pager.novels
    val isLoading: StateFlow<Boolean> = pager.isLoading
    val isLoadingMore: StateFlow<Boolean> = pager.isLoadingMore
    val hasMore: StateFlow<Boolean> = pager.hasMore
    val error: StateFlow<String?> = pager.error
    val cloudflareBlocked: StateFlow<Boolean> = pager.cloudflareBlocked
    val loadMoreError: StateFlow<String?> = pager.loadMoreError
    val hasLoaded: StateFlow<Boolean> = pager.hasLoaded

    private val _mode = MutableStateFlow(BrowseMode.POPULAR)
    val mode: StateFlow<BrowseMode> = _mode.asStateFlow()

    /**
     * Held in the VM so the grid scroll position survives navigating to a novel
     * and back (the VM outlives the screen on the source-browse back-stack entry).
     * Resetting to the top happens on real mode changes only — see the collector
     * in [init] — so returning from a novel doesn't jump to the top.
     */
    val gridState = LazyGridState()

    private val searchText = SourceSearchText()
    private val _query = searchText.draft
    val query: StateFlow<String> = _query.asStateFlow()

    /** The query currently submitted to [pager], or null before a search has been sent. */
    private val _submittedQuery = searchText.submitted
    val submittedQuery: StateFlow<String?> = _submittedQuery.asStateFlow()

    /**
     * True when the screen was opened with a preset search query (e.g. a deep
     * link from the NovelUpdates browser's "Read with"). The screen uses this to
     * start in active-search mode so the query bar is visible instead of the
     * Popular tab.
     */
    val openedWithSearch: Boolean = !savedStateHandle.get<String>("q").isNullOrBlank()

    private val _activeFilters = MutableStateFlow<List<Filter<*>>>(emptyList())
    val activeFilters: StateFlow<List<Filter<*>>> = _activeFilters.asStateFlow()

    init {
        val initialQuery: String? = savedStateHandle["q"]
        if (!initialQuery.isNullOrBlank()) {
            _query.value = initialQuery
            _submittedQuery.value = initialQuery.trim()
            _mode.value = BrowseMode.SEARCH
        }
        // Jump to the top only when the user actually switches Popular/Latest/
        // Search — drop(1) skips the initial value so it never fires on screen
        // re-entry (e.g. returning from a novel).
        viewModelScope.launch {
            _mode.drop(1).collect { gridState.scrollToItem(0) }
        }
        // Wait for ExtensionManager scan to finish before loading.
        // StateFlow emits current value immediately, so if scan already completed this is instant.
        viewModelScope.launch {
            extensionManager.extensions
                .filter { list -> list.any { it.info.packageName == packageName } }
                .take(1)
                .collect {
                    // Default to the first capability the source actually offers
                    // (a search-only source opens on Search, not an empty Popular).
                    if (savedStateHandle.get<String>("q").isNullOrBlank()) {
                        _mode.value = defaultMode()
                    }
                    initFilters()
                    pager.reload()
                }
        }
    }

    private fun initFilters() {
        val src = filterSource ?: return
        val list = runCatching { src.getFilterList() }
            .onFailure { Log.e(TAG, "Failed to initialize filters [pkg=$packageName]", it) }
            .getOrDefault(emptyList())
        _filters.value = list
        _filterLoadState.value = when {
            list.isEmpty() -> FilterLoadState.None
            hasDynamicFilters(src) -> FilterLoadState.NeedsLoad
            else -> FilterLoadState.Ready
        }
    }

    private fun hasDynamicFilters(src: FilterSource): Boolean =
        runCatching { src.hasDynamicFilters }
            .onFailure { Log.e(TAG, "Failed to read filter capabilities [pkg=$packageName]", it) }
            .getOrDefault(false)

    fun loadFilterOptions() {
        val src = filterSource ?: return
        if (!hasDynamicFilters(src)) return
        if (_filterLoadState.value is FilterLoadState.Loading) return
        viewModelScope.launch {
            _filterLoadState.value = FilterLoadState.Loading
            runCatching { src.fetchFilterOptions() }
                .onSuccess {
                    _filters.value = it
                    _filterLoadState.value = FilterLoadState.Loaded
                }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    Log.e(TAG, "Failed to load filter options [pkg=$packageName]", e)
                    _filterLoadState.value = FilterLoadState.Error(localizedContext.loadErrorMessage(e))
                }
        }
    }

    fun canApplyFilters(): Boolean = when (_filterLoadState.value) {
        FilterLoadState.None, FilterLoadState.Loading, FilterLoadState.NeedsLoad -> false
        FilterLoadState.Ready, FilterLoadState.Loaded -> true
        is FilterLoadState.Error -> false
    }

    fun setMode(newMode: BrowseMode) {
        if (_mode.value == newMode) return
        _mode.value = newMode
        // Popular/Latest are unfiltered browses — drop any applied filters so the
        // Filters chip doesn't stay highlighted alongside the active mode.
        if (newMode != BrowseMode.SEARCH) {
            _query.value = ""
            _submittedQuery.value = null
            _activeFilters.value = emptyList()
        }
        pager.reload()
    }

    fun setQuery(q: String) {
        _query.value = q
    }

    fun submitSearch() {
        val trimmed = _query.value.trim()
        if (trimmed.isEmpty()) return
        // Plain top-bar search: filters are reset to source defaults so search
        // and filter remain conceptually separate operations.
        _activeFilters.value = emptyList()
        _submittedQuery.value = trimmed
        _mode.value = BrowseMode.SEARCH
        pager.reload()
    }

    /**
     * @param sheetQuery filter sheet's own query field, only honoured when the
     *   source declares [CatalogueSource.supportsSearchWithFilters]. For other
     *   sources the top-bar query is cleared so filter results aren't polluted
     *   by a stale search keyword.
     */
    fun applyFilters(applied: List<Filter<*>>, sheetQuery: String = "") {
        if (!canApplyFilters()) return
        _activeFilters.value = applied
        val nextQuery = if (supportsSearchWithFilters) sheetQuery else ""
        _query.value = nextQuery
        _submittedQuery.value = nextQuery.trim()
        _mode.value = BrowseMode.SEARCH
        pager.reload()
    }

    fun setGridColumns(count: Int) = viewModelScope.launch {
        browsePreferences.gridColumns.set(count.coerceIn(2, 5))
    }

    /** Hides the search: drops the query and goes back to what was browsed before it. */
    fun closeSearch() {
        val hadQuery = _query.value.isNotBlank() || !_submittedQuery.value.isNullOrEmpty()
        _query.value = ""
        when {
            _mode.value != BrowseMode.SEARCH -> _submittedQuery.value = null
            _activeFilters.value.isEmpty() -> setMode(defaultMode())
            hadQuery -> {
                _submittedQuery.value = ""
                pager.reload()
            }
        }
    }

    fun retry() = pager.retry()

    fun loadMore() = pager.loadMore()

    private fun defaultMode(): BrowseMode = when {
        supportsPopular -> BrowseMode.POPULAR
        supportsLatest -> BrowseMode.LATEST
        else -> BrowseMode.SEARCH
    }

    /** Source offers only Search — the screen opens straight into the input. */
    val defaultsToSearch: Boolean
        get() = supportsSearch && !supportsPopular && !supportsLatest

    private fun pageRequest(): SourcePageRequest {
        if (loaded?.source == null) {
            return SourcePageRequest.Unavailable(localizedContext.getString(R.string.error_source_not_available))
        }
        val filters = _activeFilters.value
        return when (_mode.value) {
            BrowseMode.POPULAR -> SourcePageRequest.Fetch { popularSource?.getPopularNovels(it).orEmpty() }
            BrowseMode.LATEST -> SourcePageRequest.Fetch { latestSource?.getLatestUpdates(it).orEmpty() }
            // A blank, unfiltered search has nothing to browse: wait for the user to
            // type instead of auto-firing an empty query (which some sources answer
            // with a seeded browse).
            BrowseMode.SEARCH -> {
                val query = searchText.pageQuery(filters.isNotEmpty())
                if (query == null) SourcePageRequest.Nothing
                else SourcePageRequest.Fetch { searchSource?.searchNovels(query, it, filters).orEmpty() }
            }
        }
    }
}

/** What is typed in the search field, and what was last sent. Pages and retries go by what was sent, never by the draft. */
internal class SourceSearchText {
    val draft = MutableStateFlow("")
    val submitted = MutableStateFlow<String?>(null)

    fun pageQuery(hasActiveFilters: Boolean): String? = submittedSearchPageQuery(submitted.value, hasActiveFilters)
}

/** Query string sent by search pagination and retry, derived solely from the submitted search. */
internal fun submittedSearchPageQuery(submitted: String?, hasActiveFilters: Boolean): String? =
    submitted?.takeIf { it.isNotBlank() || hasActiveFilters }
