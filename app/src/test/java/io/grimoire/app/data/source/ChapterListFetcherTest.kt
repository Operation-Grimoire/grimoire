package io.grimoire.app.data.source

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.ChapterPage
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.web.ChapterListSource
import io.grimoire.api.source.web.CursorPaginatedSource
import io.grimoire.api.source.web.PaginatedSource
import io.grimoire.api.source.web.getAllChapters
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ChapterListFetcherTest {

    @Test
    fun fetchAllChapters_paginatedSource_returnsAllPagesInOrder() = runBlocking {
        val src = FakePaginatedSource(totalNonEmptyPages = 7, perPageDelayMs = 0)
        val novel = Novel(url = "n", title = "", language = Language.UNKNOWN)

        val result = fetchAllChapters(src, novel, window = 4, retryDelayMs = 0)

        assertEquals(7 * 3, result.size)
        // Verify ordering: page 1 chapters come before page 2 chapters, etc.
        result.forEachIndexed { idx, ch ->
            val expectedPage = idx / 3 + 1
            assertTrue(ch.url.startsWith("p$expectedPage-"))
        }
    }

    @Test
    fun fetchAllChapters_paginatedSource_dedupesByUrl() = runBlocking {
        val src = FakePaginatedSource(totalNonEmptyPages = 3, perPageDelayMs = 0, duplicateAcross = true)
        val novel = Novel(url = "n", title = "", language = Language.UNKNOWN)

        val result = fetchAllChapters(src, novel, window = 4, retryDelayMs = 0)

        // duplicateAcross means each page returns the same 3 URLs.
        // Page 1 contributes 3; pages 2+ contribute 0 (all dupes) → stop at page 2.
        assertEquals(3, result.size)
    }

    @Test
    fun fetchAllChapters_paginatedSource_runsPagesInParallel() = runTest {
        val src = FakePaginatedSource(totalNonEmptyPages = 8, perPageDelayMs = 100)
        val novel = Novel(url = "n", title = "", language = Language.UNKNOWN)

        val start = testScheduler.currentTime
        val result = fetchAllChapters(src, novel, window = 4, retryDelayMs = 0)
        val elapsed = testScheduler.currentTime - start

        assertEquals(8 * 3, result.size)
        // Sequential would be 8 * 100ms = 800ms. With window=4 we run two windows of 4
        // plus one window that detects the empty page, so 300ms. The time is
        // the scheduler's, so a slow machine changes nothing.
        assertTrue("expected parallel speedup, took ${elapsed}ms", elapsed in 1 until 600)
    }

    @Test
    fun fetchAllChapters_paginatedSource_stopsAtMaxPages() = runBlocking {
        // A source that never returns an empty page and never repeats a URL (e.g.
        // pagination broken by a site change) would loop forever and OOM. The
        // maxPages safety net must bound the walk.
        val src = FakePaginatedSource(totalNonEmptyPages = Int.MAX_VALUE, perPageDelayMs = 0)
        val novel = Novel(url = "n", title = "", language = Language.UNKNOWN)

        val result = fetchAllChapters(src, novel, window = 4, maxPages = 10, retryDelayMs = 0)

        // 10 pages walked, 3 chapters each, then the cap stops the walk.
        assertEquals(10 * 3, result.size)
        assertTrue("walk should stop near the cap", src.calls.get() <= 12)
    }

    @Test
    fun fetchAllChapters_nonPaginatedSource_callsSimpleApi() = runBlocking {
        val chapters = listOf(chapter("a"), chapter("b"))
        val src = FakeSimpleSource(chapters)

        val result = fetchAllChapters(src, Novel(url = "n", title = "", language = Language.UNKNOWN))

        assertEquals(chapters, result)
    }

    @Test
    fun fetchAllChapters_paginatedSource_reportsPageProgress() = runBlocking {
        val src = FakePaginatedSource(totalNonEmptyPages = 5, perPageDelayMs = 0)
        val seen = mutableListOf<Int>()

        fetchAllChapters(src, Novel(url = "n", title = "", language = Language.UNKNOWN), window = 4, retryDelayMs = 0) { page, _ -> seen += page }

        // First window reports page 4 (highest in [1,4]); second window reports page 8.
        assertEquals(listOf(4, 8), seen)
    }

    @Test
    fun fetchAllChapters_transientEmptyPage_recoversViaRetry() = runBlocking {
        // Page 2 fails (empty) exactly once; the in-place retry must heal it and
        // the final list must be complete and in order.
        val src = FakePaginatedSource(totalNonEmptyPages = 7, perPageDelayMs = 0, failOncePages = setOf(2))
        val novel = Novel(url = "n", title = "", language = Language.UNKNOWN)

        val result = fetchAllChapters(src, novel, window = 4, retryDelayMs = 0)

        assertEquals(7 * 3, result.size)
        result.forEachIndexed { idx, ch ->
            val expectedPage = idx / 3 + 1
            assertTrue(ch.url.startsWith("p$expectedPage-"))
        }
    }

    @Test
    fun fetchAllChapters_persistentEmptyMidList_throwsInsteadOfTruncating() = runBlocking {
        // Page 2 is empty on every attempt while page 3 still has chapters — the
        // old behavior silently returned pages 1..1; now it must fail loudly so
        // the caller keeps the existing chapter list.
        val src = FakePaginatedSource(totalNonEmptyPages = 7, perPageDelayMs = 0, alwaysEmptyPages = setOf(2))
        val novel = Novel(url = "n", title = "", language = Language.UNKNOWN)

        val thrown = runCatching { fetchAllChapters(src, novel, window = 4, retryDelayMs = 0) }
        assertTrue(thrown.exceptionOrNull() is TruncatedChapterListException)
    }

    @Test
    fun fetchAllChapters_trailingEmptyPage_stillStopsNormally() = runBlocking {
        // The empty page after the real end of the list is retried once and then
        // accepted as the end — no exception, complete list.
        val src = FakePaginatedSource(totalNonEmptyPages = 4, perPageDelayMs = 0)
        val novel = Novel(url = "n", title = "", language = Language.UNKNOWN)

        val result = fetchAllChapters(src, novel, window = 4, retryDelayMs = 0)

        assertEquals(4 * 3, result.size)
    }

    @Test
    fun fetchAllChapters_declaredPageCount_fetchesExactlyThatRange() = runBlocking {
        val src = FakePaginatedSource(totalNonEmptyPages = 7, perPageDelayMs = 0, pageCount = 7)
        val novel = Novel(url = "n", title = "", language = Language.UNKNOWN)

        val result = fetchAllChapters(src, novel, window = 4, retryDelayMs = 0)

        assertEquals(7 * 3, result.size)
        // No trailing empty-page probe: exactly the declared pages are fetched.
        assertEquals(7, src.calls.get())
    }

    @Test
    fun fetchAllChapters_declaredPageCount_emptyFinalPageThrows() = runBlocking {
        // The heuristic walk would read an empty last page as a normal stop; a
        // declared count makes it a provable failure.
        val src = FakePaginatedSource(totalNonEmptyPages = 6, perPageDelayMs = 0, pageCount = 7)
        val novel = Novel(url = "n", title = "", language = Language.UNKNOWN)

        val thrown = runCatching { fetchAllChapters(src, novel, window = 4, retryDelayMs = 0) }
        assertTrue(thrown.exceptionOrNull() is TruncatedChapterListException)
    }

    @Test
    fun fetchAllChapters_declaredPageCount_transientEmptyRecovers() = runBlocking {
        val src = FakePaginatedSource(
            totalNonEmptyPages = 7, perPageDelayMs = 0, pageCount = 7, failOncePages = setOf(3),
        )
        val novel = Novel(url = "n", title = "", language = Language.UNKNOWN)

        val result = fetchAllChapters(src, novel, window = 4, retryDelayMs = 0)

        assertEquals(7 * 3, result.size)
    }

    @Test
    fun fetchAllChapters_brokenGetPageCount_fallsBackToHeuristic() = runBlocking {
        val src = FakePaginatedSource(totalNonEmptyPages = 5, perPageDelayMs = 0, pageCountThrows = true)
        val novel = Novel(url = "n", title = "", language = Language.UNKNOWN)

        val result = fetchAllChapters(src, novel, window = 4, retryDelayMs = 0)

        assertEquals(5 * 3, result.size)
    }

    @Test
    fun fetchAllChapters_declaredPageCount_progressCarriesTotal() = runBlocking {
        val src = FakePaginatedSource(totalNonEmptyPages = 7, perPageDelayMs = 0, pageCount = 7)
        val seen = mutableListOf<Pair<Int, Int?>>()

        fetchAllChapters(
            src, Novel(url = "n", title = "", language = Language.UNKNOWN),
            window = 4, retryDelayMs = 0,
        ) { page, total -> seen += page to total }

        // Windows [1..4] and [5..7]; both report the declared total.
        assertEquals(listOf(4 to 7, 7 to 7), seen)
    }

    @Test
    fun fetchAllChapters_cursorSource_usesSequentialTokensAndReportsProgress() = runBlocking {
        val src = FakeCursorSource()
        val progress = mutableListOf<Pair<Int, Int?>>()

        val result = fetchAllChapters(
            src, Novel(url = "n", title = "", language = Language.UNKNOWN),
            window = 16, retryDelayMs = 0,
        ) { page, total -> progress += page to total }

        assertEquals(listOf(null, "cursor-1", "cursor-2"), src.cursors)
        assertEquals(listOf(1f, 2f, 3f), result.map { it.chapterNumber })
        assertEquals(listOf(1 to null, 2 to null, 3 to null), progress)
    }

    @Test fun cursorWalkMatchesTheApiAndRetainsRawPagesForSharedLinks() = runBlocking {
        val book = Novel(url = "n", title = "", language = Language.UNKNOWN)
        suspend fun check(vararg pages: ChapterPage, limit: Int = 10) {
            val walked = mutableListOf<String?>()
            val progress = mutableListOf<Int>()
            val source = object : CursorPaginatedSource {
                override val name = "cursor"
                override val lang = Language.EN
                override suspend fun getNovelDetails(novel: Novel) = novel
                override suspend fun getChapterList(novel: Novel, cursor: String?): ChapterPage {
                    walked += cursor
                    return pages.getOrNull(walked.lastIndex) ?: error("network failure")
                }
            }
            val expected = runCatching { source.getAllChapters(book, limit) { progress += it } }
            val cursors = walked.toList()
            val reports = progress.toList()
            walked.clear()
            progress.clear()
            val actual = runCatching {
                fetchAllChapters(source, book, maxPages = limit) { page, total ->
                    assertEquals(null, total)
                    progress += page
                }
            }
            assertEquals(cursors, walked)
            assertEquals(reports, progress)
            assertEquals(expected.exceptionOrNull()?.message, actual.exceptionOrNull()?.message)
            assertEquals(expected.getOrNull(), actual.getOrNull())
            if (actual.isSuccess) assertEquals(pages.map { it.chapters }, (actual.getOrThrow() as FetchedChapterList).pages)
        }
        fun page(token: String?, vararg urls: String) = ChapterPage(urls.map(::chapter), nextCursor = token)
        val first = page("continue", "a", "a", "b")
        check(first, page(null, "b", "c"))
        check(first, page(null))
        check(first, page(null, "a", "b"))
        check(first, page("continue", "c"))
        check(first, page(" ", "c"))
        check(first, page("more"))
        check(first, page("more", "a"))
        check(first)
        check(first, limit = 1)
    }

    private fun chapter(suffix: String) =
        Chapter(url = suffix, name = "Chapter $suffix")

    private class FakeCursorSource : CursorPaginatedSource {
        override val name = "cursor"
        override val lang = Language.EN
        val cursors = mutableListOf<String?>()

        override suspend fun getNovelDetails(novel: Novel): Novel = novel

        override suspend fun getChapterList(novel: Novel, cursor: String?): ChapterPage {
            cursors += cursor
            val page = cursors.size
            return ChapterPage(
                listOf(Chapter(url = "cursor-chapter-$page", name = "Chapter $page", chapterNumber = page.toFloat())),
                nextCursor = if (page < 3) "cursor-$page" else null,
            )
        }
    }

    private class FakePaginatedSource(
        private val totalNonEmptyPages: Int,
        private val perPageDelayMs: Long,
        private val duplicateAcross: Boolean = false,
        /** Pages that return empty on their first call only (transient failure). */
        private val failOncePages: Set<Int> = emptySet(),
        /** Pages that return empty on every call (persistent failure). */
        private val alwaysEmptyPages: Set<Int> = emptySet(),
        /** Declared page count for the strict path; null = heuristic walk. */
        private val pageCount: Int? = null,
        private val pageCountThrows: Boolean = false,
    ) : PaginatedSource {
        override val name: String = "fake"
        override val lang: Language = Language.EN
        val calls = AtomicInteger(0)
        private val failedOnce = mutableSetOf<Int>()

        override suspend fun getNovelDetails(novel: Novel): Novel = novel

        override suspend fun getPageCount(novel: Novel): Int? {
            if (pageCountThrows) error("page count unavailable")
            return pageCount
        }

        override suspend fun getChapterList(novel: Novel, page: Int): List<Chapter> {
            calls.incrementAndGet()
            if (perPageDelayMs > 0) delay(perPageDelayMs)
            if (page in alwaysEmptyPages) return emptyList()
            if (page in failOncePages && failedOnce.add(page)) return emptyList()
            if (page > totalNonEmptyPages) return emptyList()
            val prefix = if (duplicateAcross) "p1" else "p$page"
            return listOf(
                Chapter(url = "$prefix-a", name = "$prefix-a"),
                Chapter(url = "$prefix-b", name = "$prefix-b"),
                Chapter(url = "$prefix-c", name = "$prefix-c"),
            )
        }
    }

    private class FakeSimpleSource(private val chapters: List<Chapter>) : ChapterListSource {
        override val name: String = "simple"
        override val lang: Language = Language.EN
        override suspend fun getNovelDetails(novel: Novel): Novel = novel
        override suspend fun getChapterList(novel: Novel): List<Chapter> = chapters
    }
}
