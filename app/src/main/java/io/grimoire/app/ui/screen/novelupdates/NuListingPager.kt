package io.grimoire.app.ui.screen.novelupdates

import io.grimoire.app.data.novelupdates.NuListingPage
import io.grimoire.app.data.novelupdates.NuSearchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Pages through a NovelUpdates listing. A failed first page is [error]; a failed
 * later page is [loadMoreError], which keeps the loaded results and waits for
 * [retry] instead of asking again on every scroll. [errorMessage] also logs the cause.
 */
class NuListingPager(
    private val scope: CoroutineScope,
    private val errorMessage: (Throwable) -> String,
    private val fetch: suspend (page: Int) -> NuListingPage,
) {
    private val _results = MutableStateFlow<List<NuSearchResult>>(emptyList())
    val results: StateFlow<List<NuSearchResult>> = _results.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _hasMore = MutableStateFlow(true)
    val hasMore: StateFlow<Boolean> = _hasMore.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _loadMoreError = MutableStateFlow<String?>(null)
    val loadMoreError: StateFlow<String?> = _loadMoreError.asStateFlow()

    private var nextPage = 1
    private var job: Job? = null

    /** Starts over from the first page, dropping whatever is still loading. */
    fun reload() {
        job?.cancel()
        nextPage = 1
        _results.value = emptyList()
        _hasMore.value = true
        _error.value = null
        _loadMoreError.value = null
        _isLoading.value = true
        load()
    }

    fun loadMore() {
        if (job?.isActive == true || !_hasMore.value || _error.value != null || _loadMoreError.value != null) return
        load()
    }

    /** Tries again only what failed: the first page, or the next one. */
    fun retry() {
        if (_loadMoreError.value == null) return reload()
        _loadMoreError.value = null
        load()
    }

    private fun load() {
        job = scope.launch {
            val page = nextPage
            runCatching { fetch(page) }
                .onSuccess { listing ->
                    val merged = (_results.value + listing.results).distinctBy { it.url }
                    // A page that adds nothing means the site repeats its last page.
                    _hasMore.value = listing.hasNext && merged.size > _results.value.size
                    _results.value = merged
                    nextPage = page + 1
                }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    if (page == 1) _error.value = errorMessage(e) else _loadMoreError.value = errorMessage(e)
                }
            _isLoading.value = false
        }
    }
}
