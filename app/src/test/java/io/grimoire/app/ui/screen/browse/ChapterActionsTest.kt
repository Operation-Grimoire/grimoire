package io.grimoire.app.ui.screen.browse

import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterActionsTest {

    private fun chapter(
        read: Boolean = false,
        status: ChapterDownloadStatus = ChapterDownloadStatus.NONE,
        locked: Boolean = false,
    ) = ChapterEntity(
        novelId = 1L,
        url = "https://example.test/chapter",
        name = "Chapter",
        read = read,
        locked = locked,
        downloadStatus = status.ordinal,
    )

    @Test
    fun `one unread chapter can be marked, downloaded or extended to a range`() {
        assertEquals(
            ChapterActions(
                bar = listOf(ChapterAction.MARK_READ, ChapterAction.DOWNLOAD),
                more = listOf(ChapterAction.SELECT_ABOVE, ChapterAction.SELECT_BELOW),
            ),
            chapterActions(listOf(chapter()), canDownload = true),
        )
    }

    @Test
    fun `a mixed selection keeps three actions in the bar`() {
        val actions = chapterActions(
            listOf(
                chapter(),
                chapter(read = true, status = ChapterDownloadStatus.DOWNLOADED),
                chapter(status = ChapterDownloadStatus.QUEUED),
            ),
            canDownload = true,
        )
        assertEquals(listOf(ChapterAction.MARK_READ, ChapterAction.DOWNLOAD, ChapterAction.DELETE), actions.bar)
        assertEquals(
            listOf(ChapterAction.MARK_UNREAD, ChapterAction.DOWNLOAD_AGAIN, ChapterAction.CANCEL_DOWNLOAD),
            actions.more,
        )
    }

    @Test
    fun `read chapters offer only mark unread`() {
        val actions = chapterActions(listOf(chapter(read = true), chapter(read = true)), canDownload = false)
        assertEquals(ChapterActions(listOf(ChapterAction.MARK_UNREAD), emptyList()), actions)
    }

    @Test
    fun `locked chapters cannot be downloaded`() {
        val actions = chapterActions(listOf(chapter(locked = true), chapter(locked = true)), canDownload = true)
        assertEquals(listOf(ChapterAction.MARK_READ), actions.bar)
        assertTrue(actions.more.isEmpty())
    }
}
