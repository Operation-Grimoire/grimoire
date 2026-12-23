package io.grimoire.app.ui.screen.browse

import io.grimoire.api.model.novel.Novel
import io.grimoire.api.network.CloudflareException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What the next load of a [SourceBrowsePager] asks for. */
internal sealed interface SourcePageRequest {
    /** The source cannot be used; [message] says why. */
    data class Unavailable(val message: String) : SourcePageRequest
    /** Nothing to browse yet, such as a search before anything is typed. */
    data object Nothing : SourcePageRequest
    class Fetch(val fetch: suspend (page: Int) -> List<Novel>) : SourcePageRequest
}

/**
 * Pages through a source's novels. A failed first page is [error]; a failed later page is
 * [loadMoreError], which keeps the listed novels and waits for [retry] instead of asking again
 * on every scroll. [errorMessage] also logs the cause.
 */
internal class SourceBrowsePager(
    private val scope: CoroutineScope,
    private val errorMessage: (failure: Throwable, page: Int) -> String,
    private val request: () -> SourcePageRequest,
) {
    private val _novels = MutableStateFlow<List<Novel>>(emptyList())
    val novels: StateFlow<List<Novel>> = _novels.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _isLoadingMore = MutableStateFlow(false)
    val isLoadingMore: StateFlow<Boolean> = _isLoadingMore.asStateFlow()

    private val _hasMore = MutableStateFlow(true)
    val hasMore: StateFlow<Boolean> = _hasMore.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /**
     * True when the most recent load hit a Cloudflare challenge that the
     * silent interceptor couldn't solve. Surfaced separately from [error]
     * because the UI shows a dedicated "Open website" CTA rather than the
     * generic error message + retry.
     */
    private val _cloudflareBlocked = MutableStateFlow(false)
    val cloudflareBlocked: StateFlow<Boolean> = _cloudflareBlocked.asStateFlow()

    /** Why the next page failed, when the pages before it are still listed. */
    private val _loadMoreError = MutableStateFlow<String?>(null)
    val loadMoreError: StateFlow<String?> = _loadMoreError.asStateFlow()

    /** True once at least one non-blank fetch has completed with results (even if empty). */
    private val _hasLoaded = MutableStateFlow(false)
    val hasLoaded: StateFlow<Boolean> = _hasLoaded.asStateFlow()

    /** The last page that was listed. */
    private var page = 0
    private var job: Job? = null
    private var generation = 0L

    /** Starts over from the first page, dropping whatever is still loading. */
    fun reload() = load(reset = true)

    /** Reloads from the first page, or only the page that failed when earlier ones are listed. */
    fun retry() = load(reset = _novels.value.isEmpty() || _loadMoreError.value == null)

    /** Loads the next page as the list scrolls. A failed page waits for [retry]. */
    fun loadMore() {
        if (_isLoadingMore.value || !_hasMore.value || _isLoading.value || _loadMoreError.value != null) return
        load(reset = false)
    }

    private fun load(reset: Boolean) {
        job?.cancel()
        val current = ++generation
        when (val next = request()) {
            is SourcePageRequest.Unavailable -> {
                _isLoading.value = false
                _isLoadingMore.value = false
                _error.value = next.message
            }
            SourcePageRequest.Nothing -> {
                clear()
                _hasMore.value = false
                _isLoading.value = false
                _isLoadingMore.value = false
                clearErrors()
            }
            is SourcePageRequest.Fetch -> {
                if (reset) {
                    clear()
                    _hasMore.value = true
                }
                _isLoading.value = reset
                _isLoadingMore.value = !reset
                clearErrors()
                job = scope.launch { fetch(next, page + 1, current) }
            }
        }
    }

    private fun clear() {
        page = 0
        _novels.value = emptyList()
        _hasLoaded.value = false
    }

    private fun clearErrors() {
        _error.value = null
        _loadMoreError.value = null
        _cloudflareBlocked.value = false
    }

    /** [started] is this load's generation: a source that ignores cancellation may still answer. */
    private suspend fun fetch(request: SourcePageRequest.Fetch, wanted: Int, started: Long) {
        runCatching { request.fetch(wanted) }
            .onSuccess { result ->
                if (started != generation) return
                // Always de-duplicate by URL: a source can legitimately return
                // the same item twice (on one page or across pages), and the
                // keyed list would crash on duplicate keys. Stop paginating
                // when a page adds nothing new (empty, or all duplicates).
                val merged = (_novels.value + result).distinctBy { it.url }
                _hasMore.value = merged.size > _novels.value.size
                _novels.value = merged
                _hasLoaded.value = true
                page = wanted
            }
            .onFailure { e ->
                if (e is CancellationException) throw e
                if (started != generation) return
                val blocked = e is CloudflareException
                val message = errorMessage(e, wanted)
                _cloudflareBlocked.value = blocked
                if (wanted > 1) _loadMoreError.value = message
                else if (!blocked) _error.value = message
            }
        _isLoading.value = false
        _isLoadingMore.value = false
    }
}
