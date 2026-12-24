package io.grimoire.app.ui.screen.library

import io.grimoire.ui.library.ChapterCounts
import io.grimoire.ui.library.unreadCount
import org.junit.Assert.assertEquals
import org.junit.Test

class ChapterCountsTest {
    @Test
    fun `unread leaves locked chapters out unless they are included`() {
        val counts = ChapterCounts(total = 10, readCount = 4, downloadedCount = 0, lockedCount = 3)
        assertEquals(3, counts.unreadCount(includeLocked = false))
        assertEquals(6, counts.unreadCount(includeLocked = true))
    }

    @Test
    fun `a read locked chapter does not hide an unread one`() {
        val counts = ChapterCounts(total = 10, readCount = 7, downloadedCount = 0, lockedCount = 3, lockedReadCount = 3)
        assertEquals(3, counts.unreadCount(includeLocked = false))
        assertEquals(3, counts.unreadCount(includeLocked = true))
    }

    @Test
    fun `unread is never negative`() {
        val counts = ChapterCounts(total = 5, readCount = 5, downloadedCount = 0, lockedCount = 2)
        assertEquals(0, counts.unreadCount(includeLocked = false))
    }
}
