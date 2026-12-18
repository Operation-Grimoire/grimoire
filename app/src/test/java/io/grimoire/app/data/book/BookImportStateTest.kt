package io.grimoire.app.data.book

import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.SyncIds
import org.junit.Assert.*
import org.junit.Test

class BookImportStateTest {
    private val parsed = ParsedBook("New title", "New author", "New synopsis", listOf("Fantasy"),
        "en", null, emptyList())

    @Test fun reimportRefreshesSourceMetadataAndKeepsUserChoices() {
        val existing = NovelEntity(id = 42, sourceId = 7, url = "book", title = "Old title",
            favorite = true, categoryId = 3, chapterSortOrder = 2, lastReadAt = 123,
            userRating = 9, readerTextAlign = 3, autoDownloadNewChapters = true,
            notifyOnNewChapters = true, notifyOnNewLockedChapters = true,
            customCoverPath = "/covers/custom", customCoverUrl = "https://cover",
            overrideTitle = "My title", overrideAuthor = "My author",
            overrideDescription = "My synopsis", overrideStatus = 1, overrideGenres = "Custom")
        val actual = mergeBookMetadata(existing, parsed, 7, "book", "new-cover", false, false, 500)
        assertEquals(42L, actual.id)
        assertEquals("New title", actual.title)
        assertEquals("New author", actual.author)
        assertEquals("new-cover", actual.thumbnailUrl)
        assertEquals("Fantasy", actual.genres)
        assertEquals(500L, actual.lastUpdated)
        assertTrue(actual.favorite)
        assertEquals(existing.categoryId, actual.categoryId)
        assertEquals(existing.chapterSortOrder, actual.chapterSortOrder)
        assertEquals(123L, actual.lastReadAt)
        assertEquals(9, actual.userRating)
        assertEquals(3, actual.readerTextAlign)
        assertTrue(actual.autoDownloadNewChapters)
        assertTrue(actual.notifyOnNewChapters)
        assertTrue(actual.notifyOnNewLockedChapters)
        assertEquals(existing.customCoverPath, actual.customCoverPath)
        assertEquals(existing.customCoverUrl, actual.customCoverUrl)
        assertEquals("My title", actual.effectiveTitle)
        assertEquals("My author", actual.effectiveAuthor)
        assertEquals(existing.overrideDescription, actual.overrideDescription)
        assertEquals(existing.overrideStatus, actual.overrideStatus)
        assertEquals(existing.overrideGenres, actual.overrideGenres)
    }

    @Test fun newLocalImportUsesImportDefaults() {
        val actual = mergeBookMetadata(null, parsed, 7, "book", null, true, true, 500)
        assertTrue(actual.favorite)
        assertEquals(500L, actual.lastReadAt)
        assertEquals(NovelStatus.COMPLETED.ordinal, actual.status)
        assertEquals("English", actual.language)
    }

    @Test fun absentCoverAndUnknownLanguageKeepEarlierMetadata() {
        val existing = NovelEntity(sourceId = 7, url = "book", title = "Old",
            thumbnailUrl = "old-cover", language = "French")
        for (language in listOf(null, "not-a-language")) {
            val actual = mergeBookMetadata(existing, parsed.copy(language = language), 7, "book", null, false, true, 500)
            assertEquals("old-cover", actual.thumbnailUrl)
            assertEquals("French", actual.language)
            assertEquals(500L, actual.lastReadAt)
        }
    }

    @Test fun shiftedChapterKeepsItsReadingAnchorAndNewDownloadIdentity() {
        val previous = ChapterEntity(id = 9, novelId = 42, url = "book/0", name = "Chapter 1",
            chapterNumber = 1f, readProgress = 0.4f, readAnchorItemIndex = 8,
            readAnchorItemOffset = 25, firstReadAt = 123)
        val prior = matchPreviousBookChapters(listOf(previous), listOf("Prologue", "Chapter 1"))
        val current = ChapterEntity(novelId = 42, url = "book/1", name = "Chapter 1",
            chapterNumber = 2f, downloadStatus = 3, wordCount = 700).withBookReadingState(prior[1])
        assertEquals(8, current.readAnchorItemIndex)
        assertEquals(25, current.readAnchorItemOffset)
        assertEquals(0.4f, current.readProgress, 0f)
        assertEquals(123L, current.firstReadAt)
        assertEquals("book/1", current.url)
        assertEquals(0L, current.id)
        assertEquals(700, current.wordCount)
        assertEquals(3, current.downloadStatus)
        assertNull(prior[0])
    }

    @Test fun addingABookAgainBringsItBackAndASourceDownloadDoesNot() {
        val left = NovelEntity(id = 1, sourceId = 0, url = "book", title = "Old", favorite = false)
        assertTrue(mergeBookMetadata(left, parsed, 0, "book", null, true, true, 500).favorite)
        assertFalse(mergeBookMetadata(left, parsed, 7, "book", null, false, false, 500).favorite)
    }

    @Test fun aBookFromBeforeKeysTakesTheNewOneAndKeepsItsRow() {
        val old = NovelEntity(id = 9, sourceId = 0, url = "epub:0f0e", title = "Old", favorite = true, userRating = 8)
        val actual = mergeBookMetadata(old, parsed, 0, "epub:sha256:$HASH", null, true, true, 500)
        assertEquals("epub:sha256:$HASH", actual.url)
        assertEquals(9L, actual.id)
        assertEquals(8, actual.userRating)
    }

    @Test fun aKeyedTextFilesChaptersAreNumberedFromOne() {
        val url = "txt:sha256:" + "a".repeat(64)
        val book = parsed.copy(chapters = (1..3).map { BookChapter("Chapter $it", emptyList(), null) })
        assertEquals(listOf("$url/1", "$url/2", "$url/3"), bookChapterUrls(url, book, keyed = true))
    }

    /** The vectors of docs/sync.md, through what the importer does with a parsed chapter. */
    @Test fun chapterUrlsAreTheOnesEveryDeviceDerives() {
        val url = SyncIds.epubNovelUrl(HASH.uppercase())
        assertEquals("epub:sha256:$HASH", url)
        val hrefs = listOf("Text/ch01.xhtml", "../Text/ch 01.xhtml#sec1", "Text/第1章.xhtml#", "Text/第1章.xhtml#節 1")
            .map { SyncIds.normalizeEpubChapterHref("OEBPS/content.opf", it) }
        val book = parsed.copy(chapters = hrefs.map { BookChapter("", emptyList(), it) })
        val urls = bookChapterUrls(url, book, keyed = true)
        assertEquals("$url/OEBPS/Text/%E7%AC%AC1%E7%AB%A0.xhtml#%E7%AF%80%201", urls[3])
        val novelId = SyncIds.novelId(-1, url)
        assertEquals("nvl_gzyozwdbposdtd37cx6mhn3hth", novelId)
        assertEquals(
            listOf("chp_ibtsis5awhpasygpy46soypboz", "chp_s7irgbatuitvr4udlq2y4jqsxz", "chp_njzj22g26gubqpcbanf6yxc3fr", "chp_xu3xie7ip5thz4hpljmwcbbver"),
            urls.map { SyncIds.chapterId(novelId, it) },
        )
        // A source's EPUB and a text file keep the URLs they had.
        assertEquals(listOf("book/0", "book/1", "book/2", "book/3"), bookChapterUrls("book", book, keyed = false))
    }

    @Test fun aChapterKeyedByItsPlaceKeepsItsStateWhateverItsTitle() {
        fun row(url: String, name: String, n: Int) = ChapterEntity(id = n.toLong(), novelId = 1, url = url, name = name, chapterNumber = n.toFloat())
        val previous = listOf(row("b/a", "Same", 1), row("b/b", "Old", 2), row("b/c", "Moved", 3))
        val prior = matchPreviousBookChapters(previous, listOf("Same", "Same", "Moved", "Old"), listOf("b/b", "b/a", "b/new", "b/d"))
        // By URL first, then by a title no other chapter took: "Old" is taken by its URL.
        assertEquals(listOf(2L, 1L, 3L, null), prior.map { it?.id })
    }

    @Test fun onlyTheSameChaptersMakeItTheSameBook() {
        fun row(n: Int, name: String, words: Int) = ChapterEntity(novelId = 1, url = "epub:x/$n", name = name, chapterNumber = n + 1f, wordCount = words)
        val book = parsed.copy(chapters = listOf("One", "Two").map { BookChapter(it, emptyList()) })
        val words = listOf(10, 20)
        assertTrue(isSameBook(listOf(row(1, "Two", 20), row(0, "One", 10)), book, words))
        assertTrue("From before words were counted", isSameBook(listOf(row(0, "One", 0), row(1, "Two", 0)), book, words))
        assertFalse(isSameBook(listOf(row(0, "One", 10)), book, words))
        assertFalse(isSameBook(listOf(row(0, "One", 10), row(1, "Three", 20)), book, words))
        assertFalse(isSameBook(listOf(row(0, "One", 10), row(1, "Two", 21)), book, words))
    }

    @Test fun aBookThatListsADocumentTwiceHadARowForEach() {
        fun row(n: Int, name: String, words: Int, read: Boolean = false) =
            ChapterEntity(id = n.toLong(), novelId = 1, url = "epub:x/$n", name = name, chapterNumber = n + 1f, wordCount = words, read = read)
        val file = parsed.copy(chapters = listOf("a" to "One", "b" to "Two", "a" to "Chapter 3").map { (href, title) -> BookChapter(title, emptyList(), href) })
        val book = file.withEachPlaceOnce()
        assertEquals(listOf("One", "Two"), book.chapters.map { it.title })
        val rows = listOf(row(0, "One", 10), row(1, "Two", 20), row(2, "Chapter 3", 10, read = true))
        assertTrue(isSameBook(rows, book, listOf(10, 20)))
        assertFalse(isSameBook(rows.take(2), book, listOf(10, 20)))
        assertEquals(listOf(listOf(2L, 0L), listOf(1L)), previousRows(rows, book).map { same -> same.map { it.id } })
        // Nothing is listed twice: the chapters are the reading order.
        assertNull(parsed.copy(chapters = file.chapters.take(2)).withEachPlaceOnce().listed)
    }

    private companion object {
        const val HASH = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    }
}
