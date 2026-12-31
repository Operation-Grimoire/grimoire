package io.grimoire.app.data.source

import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.web.ChapterListSource
import io.grimoire.api.source.web.CursorPaginatedSource
import io.grimoire.api.source.web.PaginatedSource
import io.grimoire.api.source.Source
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Hard ceiling on how many chapter-list pages [fetchAllChapters] will walk for a
 * single paginated novel.
 *
 * The page walk normally stops at the first empty page or the first page that
 * contributes no new URLs. A source whose pagination misbehaves — a site change
 * that breaks the empty/duplicate stop heuristic, or chapter URLs that carry a
 * volatile token so every page looks "new" — would otherwise loop forever,
 * accumulating [Chapter] objects until the process runs out of memory (the
 * library-sync OOM that crashed the whole app on open). No legitimate novel has
 * anywhere near this many pages, so capping the walk here bounds memory without
 * truncating real content.
 */
const val MAX_CHAPTER_PAGES = 1_000

/** Pause before retrying an empty page, giving a throttling site a beat to recover. */
const val PAGE_RETRY_DELAY_MS = 1_000L

/**
 * Thrown when a chapter-list page came back empty (or contributed nothing new)
 * in a position where the list provably continues — inside a declared page
 * count, or followed by a non-empty page in the same window. A transient source
 * failure (throttle page, hiccup) that would otherwise silently truncate the
 * list. Callers treat it like any other fetch error: the novel's existing
 * chapters are left untouched.
 */
class TruncatedChapterListException(page: Int) : Exception(
    "Chapter list page $page returned no chapters but the list continues past it — transient source failure",
)

/** Keep the original observations beside the list accepted by the existing page filters. */
internal class FetchedChapterList(
    val listed: List<Chapter>,
    val pages: List<List<Chapter>> = emptyList(),
) : AbstractList<Chapter>() {
    override val size get() = listed.size
    override fun get(index: Int) = listed[index]
}

/**
 * Fetches the full chapter list for [novel] from [src].
 *
 * For [PaginatedSource]s, pages are fetched in parallel windows of [window] so a
 * novel with many chapter-list pages no longer pays linear network latency.
 * [CursorPaginatedSource]s use the shared sequential cursor walk instead;
 * [window] does not apply because each continuation depends on the previous one.
 *
 * When the source declares its page count ([PaginatedSource.getPageCount]),
 * exactly that many pages are fetched and **any** empty page in range is a
 * failure: retried once, then [TruncatedChapterListException]. No stop
 * heuristics, no ambiguity.
 *
 * Without a declared count, collection ends at the first empty page OR the
 * first page that contributes no new URLs — but only after that page has been
 * retried once (a throttled site's error page parses as an empty list, and
 * believing it truncates the list). If the retried page is still empty while a
 * later page in the window has content, the fetch fails instead of returning a
 * silently shortened list. As a safety net the walk also stops after
 * [maxPages] pages so a source with broken pagination cannot exhaust memory.
 *
 * [onPageProgress] is invoked after each window with the highest page number
 * just fetched — plus the declared total when the source provides one — so UI
 * ("Loading page N of M…") can keep ticking.
 */
suspend fun fetchAllChapters(
    src: Source,
    novel: Novel,
    window: Int = 4,
    maxPages: Int = MAX_CHAPTER_PAGES,
    retryDelayMs: Long = PAGE_RETRY_DELAY_MS,
    onPageProgress: (page: Int, totalPages: Int?) -> Unit = { _, _ -> },
): List<Chapter> {
    if (src is CursorPaginatedSource) {
        require(maxPages > 0)
        val all = mutableListOf<Chapter>()
        val pages = mutableListOf<List<Chapter>>()
        val seen = mutableSetOf<String>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        for (page in 1..maxPages) {
            currentCoroutineContext().ensureActive()
            val result = src.getChapterList(novel, cursor)
            onPageProgress(page, null)
            val next = result.nextCursor
            check(next == null || next.isNotBlank()) { "Chapter list page $page returned a blank continuation cursor" }
            pages.add(result.chapters)
            val fresh = result.chapters.filter { seen.add(it.url) }
            check(fresh.isNotEmpty() || next == null) { "Chapter list page $page has a continuation but no new chapters" }
            all += fresh
            if (next == null) return FetchedChapterList(all, pages)
            check(cursors.add(next)) { "Chapter list page $page repeated continuation cursor $next" }
            cursor = next
        }
        error("Chapter list exceeded the $maxPages-page limit")
    }
    if (src !is PaginatedSource) {
        return FetchedChapterList((src as? ChapterListSource)?.getChapterList(novel).orEmpty())
    }
    // A broken getPageCount must not take the whole fetch down — fall back to
    // the heuristic walk, which is what pre-1.2.0 sources get anyway.
    val declaredPages = runCatching { src.getPageCount(novel) }.getOrNull()
        ?.takeIf { it > 0 }
        ?.coerceAtMost(maxPages)
    return if (declaredPages != null) {
        fetchDeclaredPages(src, novel, declaredPages, window, retryDelayMs, onPageProgress)
    } else {
        fetchHeuristically(src, novel, window, maxPages, retryDelayMs, onPageProgress)
    }
}

/** Strict walk over a declared page count: an empty in-range page is an error. */
private suspend fun fetchDeclaredPages(
    src: PaginatedSource,
    novel: Novel,
    totalPages: Int,
    window: Int,
    retryDelayMs: Long,
    onPageProgress: (page: Int, totalPages: Int?) -> Unit,
): List<Chapter> {
    val all = mutableListOf<Chapter>()
    val raw = mutableListOf<List<Chapter>>()
    val seen = mutableSetOf<String>()
    var start = 1
    while (start <= totalPages) {
        val pages = (start..minOf(start + window - 1, totalPages)).toList()
        val batches = coroutineScope {
            pages.map { p -> async { src.getChapterList(novel, p) } }.awaitAll()
        }
        onPageProgress(pages.last(), totalPages)
        for (i in batches.indices) {
            var page = batches[i]
            var fresh = page.filter { it.url !in seen }.distinctBy { it.url }
            if (fresh.isEmpty()) {
                if (retryDelayMs > 0) delay(retryDelayMs)
                page = src.getChapterList(novel, pages[i])
                fresh = page.filter { it.url !in seen }
                    .distinctBy { it.url }
            }
            raw.add(page)
            // The source itself said this page exists — empty means failure,
            // never end-of-list.
            if (fresh.isEmpty()) throw TruncatedChapterListException(pages[i])
            fresh.forEach { seen.add(it.url) }
            all += fresh
        }
        start += window
    }
    return FetchedChapterList(all, raw)
}

/** Heuristic walk for sources without a declared count: stop on empty/no-new pages. */
private suspend fun fetchHeuristically(
    src: PaginatedSource,
    novel: Novel,
    window: Int,
    maxPages: Int,
    retryDelayMs: Long,
    onPageProgress: (page: Int, totalPages: Int?) -> Unit,
): List<Chapter> {
    val all = mutableListOf<Chapter>()
    val raw = mutableListOf<List<Chapter>>()
    val seen = mutableSetOf<String>()
    var start = 1
    while (start <= maxPages) {
        // Clamp the window so we never fetch past the safety ceiling.
        val pages = (start..minOf(start + window - 1, maxPages)).toList()
        val batches = coroutineScope {
            pages.map { p -> async { src.getChapterList(novel, p) } }.awaitAll()
        }
        onPageProgress(pages.last(), null)
        var stop = false
        for (i in batches.indices) {
            var page = batches[i]
            var fresh = page.filter { it.url !in seen }.distinctBy { it.url }
            if (fresh.isEmpty()) {
                if (retryDelayMs > 0) delay(retryDelayMs)
                page = src.getChapterList(novel, pages[i])
                fresh = page.filter { it.url !in seen }
                    .distinctBy { it.url }
            }
            raw.add(page)
            if (fresh.isEmpty()) {
                val laterHasContent = (i + 1 until batches.size).any { j ->
                    batches[j].any { it.url !in seen }
                }
                if (laterHasContent) throw TruncatedChapterListException(pages[i])
                stop = true
                break
            }
            fresh.forEach { seen.add(it.url) }
            all += fresh
        }
        if (stop) break
        start += window
    }
    return FetchedChapterList(all, raw)
}
