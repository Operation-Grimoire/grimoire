package io.grimoire.app.ui.screen.library

import io.grimoire.ui.library.ChapterCounts
import io.grimoire.ui.library.ReadChapters
import io.grimoire.ui.library.ReadingMarks
import io.grimoire.ui.library.readingMarks
import org.junit.Assert.assertEquals
import org.junit.Test

class ReadingMarksTest {
    private fun marks(
        read: Int,
        total: Int,
        locked: Int = 0,
        includeLocked: Boolean = false,
        showUnread: Boolean = true,
        showProgress: Boolean = true,
    ) = readingMarks(ChapterCounts(total, read, downloadedCount = 0, lockedCount = locked), includeLocked, showUnread, showProgress)

    @Test
    fun `a novel not started shows only its count`() =
        assertEquals(ReadingMarks(unread = 42), marks(read = 0, total = 42))

    @Test
    fun `a started novel shows its count and its line together`() =
        assertEquals(ReadingMarks(unread = 12, progress = ReadChapters(30, 42)), marks(read = 30, total = 42))

    @Test
    fun `a finished novel shows a check instead of a count`() =
        assertEquals(ReadingMarks(progress = ReadChapters(42, 42), finished = true), marks(read = 42, total = 42))

    @Test
    fun `nothing shows without chapters or while counts load`() {
        assertEquals(ReadingMarks(), marks(read = 0, total = 0))
        assertEquals(ReadingMarks(), readingMarks(null, includeLockedInTotals = true, showUnread = true, showProgress = true))
    }

    @Test
    fun `locked chapters count only when the setting includes them`() {
        assertEquals(
            ReadingMarks(progress = ReadChapters(7, 7), finished = true),
            marks(read = 7, total = 10, locked = 3),
        )
        assertEquals(
            ReadingMarks(unread = 3, progress = ReadChapters(7, 10)),
            marks(read = 7, total = 10, locked = 3, includeLocked = true),
        )
    }

    @Test
    fun `a novel with only locked chapters is not finished`() {
        assertEquals(ReadingMarks(), marks(read = 0, total = 5, locked = 5))
        assertEquals(ReadingMarks(unread = 5), marks(read = 0, total = 5, locked = 5, includeLocked = true))
    }

    @Test
    fun `the count and the progress turn off on their own`() {
        assertEquals(ReadingMarks(progress = ReadChapters(30, 42)), marks(read = 30, total = 42, showUnread = false))
        assertEquals(ReadingMarks(unread = 12), marks(read = 30, total = 42, showProgress = false))
        assertEquals(ReadingMarks(), marks(read = 42, total = 42, showProgress = false))
        assertEquals(ReadingMarks(), marks(read = 30, total = 42, showUnread = false, showProgress = false))
    }
}
