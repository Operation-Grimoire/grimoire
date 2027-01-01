package io.grimoire.app.ui.screen.browse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import io.grimoire.app.R
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.sync.BookFileView

class NovelProgressTest {
    private fun chapter(
        id: Long = 1,
        number: Float = -1f,
        name: String = "",
        status: ChapterDownloadStatus = ChapterDownloadStatus.entries[0],
        locked: Boolean = false,
    ) = ChapterEntity(id = id, novelId = 1, url = "/c/$id", name = name, chapterNumber = number, downloadStatus = status.ordinal, locked = locked)

    @Test
    fun `the main button names the chapter by number, then by name, then not at all`() {
        assertEquals(ReadButtonLabel(R.string.novel_continue_chapter, "31"), readButtonLabel(chapter(number = 31f, name = "The gate"), continuing = true, fromBook = false))
        assertEquals(ReadButtonLabel(R.string.novel_start_chapter, "1.5"), readButtonLabel(chapter(number = 1.5f), continuing = false, fromBook = false))
        assertEquals(ReadButtonLabel(R.string.novel_continue_named, "Prologue"), readButtonLabel(chapter(name = " Prologue "), continuing = true, fromBook = false))
        // Sources number a chapter they can't place 0 or below.
        assertEquals(ReadButtonLabel(R.string.novel_start_named, "Prologue"), readButtonLabel(chapter(number = 0f, name = "Prologue"), continuing = false, fromBook = false))
        assertEquals(ReadButtonLabel(R.string.novel_continue), readButtonLabel(chapter(name = " "), continuing = true, fromBook = false))
        assertEquals(ReadButtonLabel(R.string.novel_start), readButtonLabel(chapter(), continuing = false, fromBook = false))
    }

    @Test
    fun `the main button names a chapter of a book by name, because its number is only its place`() {
        assertEquals(ReadButtonLabel(R.string.novel_continue_named, "CHAPTER XX"), readButtonLabel(chapter(number = 29f, name = "CHAPTER XX"), continuing = true, fromBook = true, bookTitle = "Dracula"))
        assertEquals(ReadButtonLabel(R.string.novel_continue_named, "Chapter 3"), readButtonLabel(chapter(number = 5f, name = "Chapter 3"), continuing = true, fromBook = true))
        assertEquals(ReadButtonLabel(R.string.novel_start), readButtonLabel(chapter(number = 1f), continuing = false, fromBook = true))
    }

    @Test
    fun `a chapter that only repeats the book title falls back to plain Continue or Start`() {
        assertEquals(ReadButtonLabel(R.string.novel_continue), readButtonLabel(chapter(number = 2f, name = "The Time Machine"), continuing = true, fromBook = true, bookTitle = "The Time Machine"))
        assertEquals(ReadButtonLabel(R.string.novel_start), readButtonLabel(chapter(number = 2f, name = "Dracula"), continuing = false, fromBook = true, bookTitle = "Dracula: Includes the short story"))
        assertEquals(
            ReadButtonLabel(R.string.novel_continue_named, "CHAPTER XX"),
            cloudReadLabel(BookFileView(local = false, inCloud = true, syncing = true, source = true, hasResume = true, resumeNumber = 29.0, resumeTitle = "CHAPTER XX"), "Dracula"),
        )
        assertEquals(
            ReadButtonLabel(R.string.novel_continue),
            cloudReadLabel(BookFileView(local = false, inCloud = true, syncing = true, source = true, hasResume = true, resumeNumber = 2.0, resumeTitle = "Dracula"), "Dracula: Includes the short story"),
        )
    }

    @Test
    fun `duplicate or book-title rows get a quiet part number while unique chapters stay plain`() {
        val chapters = listOf(
            chapter(id = 1, number = 1f, name = "Cover"),
            chapter(id = 2, number = 2f, name = "Dracula"),
            chapter(id = 3, number = 3f, name = "Dracula"),
            chapter(id = 4, number = 4f, name = "CONTENTS"),
            chapter(id = 5, number = 5f, name = "CHAPTER XX"),
            chapter(id = 6, number = 6f, name = "Notes"),
            chapter(id = 7, number = 7f, name = "Notes"),
        )
        assertEquals(setOf(2L, 3L, 6L, 7L), chaptersNeedingPartNumber(chapters, "Dracula: Includes the short story"))
    }

    @Test
    fun `the not-in-book-locker note appears only when uploads are supported, lookup finished, and the book is not here or in the cloud`() {
        assertTrue(showNotInBookLockerNote(canUploadSourceBook = true, lookupReady = true, inLibrary = true, hasBook = false, inCloud = false))
        assertFalse(showNotInBookLockerNote(canUploadSourceBook = false, lookupReady = true, inLibrary = true, hasBook = false, inCloud = false))
        assertFalse(showNotInBookLockerNote(canUploadSourceBook = true, lookupReady = false, inLibrary = true, hasBook = false, inCloud = false))
        assertFalse(showNotInBookLockerNote(canUploadSourceBook = true, lookupReady = true, inLibrary = false, hasBook = false, inCloud = false))
        assertFalse(showNotInBookLockerNote(canUploadSourceBook = true, lookupReady = true, inLibrary = true, hasBook = true, inCloud = false))
        assertFalse(showNotInBookLockerNote(canUploadSourceBook = true, lookupReady = true, inLibrary = true, hasBook = false, inCloud = true))
    }

    @Test
    fun `missing source recovery triggers on Continue only when the resume chapter itself has no saved content`() {
        val saved = chapter(id = 1, status = ChapterDownloadStatus.DOWNLOADED)
        val redownloading = chapter(id = 2, status = ChapterDownloadStatus.REDOWNLOADING)
        val undownloaded = chapter(id = 3, status = ChapterDownloadStatus.NONE)
        val queued = chapter(id = 4, status = ChapterDownloadStatus.QUEUED)

        assertTrue(continueNeedsMissingSource(action = null, isLocal = false, sourceMissing = true, chapter = undownloaded))
        assertTrue(continueNeedsMissingSource(action = null, isLocal = false, sourceMissing = true, chapter = queued))
        assertFalse(continueNeedsMissingSource(action = null, isLocal = false, sourceMissing = true, chapter = saved))
        assertFalse(continueNeedsMissingSource(action = null, isLocal = false, sourceMissing = true, chapter = redownloading))
        assertFalse(continueNeedsMissingSource(action = null, isLocal = false, sourceMissing = false, chapter = undownloaded))
        assertFalse(continueNeedsMissingSource(action = null, isLocal = true, sourceMissing = true, chapter = undownloaded))
        assertFalse(continueNeedsMissingSource(action = SourceBookAction.DOWNLOAD, isLocal = false, sourceMissing = true, chapter = undownloaded))
        assertFalse(continueNeedsMissingSource(action = null, isLocal = false, sourceMissing = true, chapter = null))
    }

    @Test
    fun `the download summary says what is running before what is saved`() {
        val none = chapter()
        val saved = chapter(status = ChapterDownloadStatus.DOWNLOADED)
        val queued = chapter(status = ChapterDownloadStatus.QUEUED)
        val again = chapter(status = ChapterDownloadStatus.REDOWNLOADING)
        val locked = chapter(locked = true)
        assertEquals(DownloadSummary.Nothing, downloadSummary(emptyList()))
        assertEquals(DownloadSummary.Nothing, downloadSummary(listOf(none, locked)))
        assertEquals(DownloadSummary.Downloading(2), downloadSummary(listOf(saved, queued, again)))
        assertEquals(DownloadSummary.Some(1), downloadSummary(listOf(saved, none)))
        assertEquals(DownloadSummary.All, downloadSummary(listOf(saved, saved, locked)))
    }
}
