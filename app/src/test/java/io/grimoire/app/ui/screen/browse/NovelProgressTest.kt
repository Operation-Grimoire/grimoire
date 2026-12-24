package io.grimoire.app.ui.screen.browse

import org.junit.Assert.assertEquals
import org.junit.Test
import io.grimoire.app.R
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.ChapterEntity

class NovelProgressTest {
    private fun chapter(number: Float = -1f, name: String = "", status: ChapterDownloadStatus = ChapterDownloadStatus.entries[0], locked: Boolean = false) =
        ChapterEntity(novelId = 1, url = "/c", name = name, chapterNumber = number, downloadStatus = status.ordinal, locked = locked)

    @Test
    fun `the main button names the chapter by number, then by name, then not at all`() {
        assertEquals(ReadButtonLabel(R.string.novel_continue_chapter, "31"), readButtonLabel(chapter(31f, "The gate"), continuing = true, fromBook = false))
        assertEquals(ReadButtonLabel(R.string.novel_start_chapter, "1.5"), readButtonLabel(chapter(1.5f), continuing = false, fromBook = false))
        assertEquals(ReadButtonLabel(R.string.novel_continue_named, "Prologue"), readButtonLabel(chapter(name = " Prologue "), continuing = true, fromBook = false))
        // Sources number a chapter they can't place 0 or below.
        assertEquals(ReadButtonLabel(R.string.novel_start_named, "Prologue"), readButtonLabel(chapter(0f, "Prologue"), continuing = false, fromBook = false))
        assertEquals(ReadButtonLabel(R.string.novel_continue), readButtonLabel(chapter(name = " "), continuing = true, fromBook = false))
        assertEquals(ReadButtonLabel(R.string.novel_start), readButtonLabel(chapter(), continuing = false, fromBook = false))
    }

    @Test
    fun `the main button names a chapter of a book by name, because its number is only its place`() {
        assertEquals(ReadButtonLabel(R.string.novel_continue_named, "Chapter 3"), readButtonLabel(chapter(5f, "Chapter 3"), continuing = true, fromBook = true))
        assertEquals(ReadButtonLabel(R.string.novel_start), readButtonLabel(chapter(1f), continuing = false, fromBook = true))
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
