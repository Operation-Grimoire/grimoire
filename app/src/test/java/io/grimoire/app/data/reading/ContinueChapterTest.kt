package io.grimoire.app.data.reading

import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContinueChapterTest {
    private val sourceId = 17L
    private val novelUrl = "/n/1"
    private val novelId = SyncIds.novelId(sourceId, novelUrl)

    private fun chapter(
        n: Int,
        read: Boolean = false,
        progress: Float = 0f,
        locked: Boolean = false,
        number: Float = n.toFloat(),
    ) = ChapterEntity(
        id = n.toLong(),
        novelId = 1L,
        url = "/c/$n",
        name = "Chapter $n",
        chapterNumber = number,
        read = read,
        readProgress = progress,
        locked = locked,
    )

    private fun resume(chapterUrl: String, at: Long, nId: String = novelId) = SyncRecord.Resume(
        novelId = nId,
        chapterId = SyncIds.chapterId(nId, chapterUrl),
        seq = 1L,
        hlc = Hlc(at, 0, "dev_desktop"),
    )

    @Test
    fun selectsUnreadSyncedResumeChapterEvenWhenEarlierChapterIsUnread() {
        val chapters = listOf(
            chapter(1, read = false), // skipped prologue
            chapter(2, read = true),
            chapter(3, read = false, progress = 0.65f),
            chapter(4, read = false),
        )
        val url = resolveResumeChapterUrl(sourceId, novelUrl, chapters, null, null, resume("/c/3", 2_000L))
        assertEquals("/c/3", url)
        assertEquals("/c/3", selectContinueChapter(chapters, url)?.url)
    }

    @Test
    fun selectsMidChapterRereadWhenAlreadyMarkedRead() {
        val chapters = listOf(
            chapter(1, read = true, progress = 1f),
            chapter(2, read = true, progress = 0.45f),
            chapter(3, read = true, progress = 1f),
        )
        assertEquals("/c/2", selectContinueChapter(chapters, "/c/2")?.url)
    }

    @Test
    fun advancesPastFinishedResumeChapterToNextUnreadAfterIt() {
        val chapters = listOf(
            chapter(1, read = false), // skipped prologue
            chapter(2, read = true, progress = 1f),
            chapter(3, read = true, progress = 1f),
            chapter(4, read = false, progress = 0f),
        )
        assertEquals("/c/4", selectContinueChapter(chapters, "/c/3")?.url)
    }

    @Test
    fun fallsBackWhenResumeChapterIsLockedOrMissing() {
        val chapters = listOf(
            chapter(1, read = true),
            chapter(2, read = false),
            chapter(3, read = false, locked = true),
        )
        assertEquals("/c/2", selectContinueChapter(chapters, "/c/3")?.url)
        assertEquals("/c/2", selectContinueChapter(chapters, "/c/999")?.url)
        assertEquals("/c/2", selectContinueChapter(chapters, null)?.url)
    }

    @Test
    fun prefersNewerTimestampBetweenLocalHistoryAndSyncedResume() {
        val chapters = listOf(chapter(1), chapter(2), chapter(3))
        // Synced resume is newer than local history
        assertEquals(
            "/c/3",
            resolveResumeChapterUrl(sourceId, novelUrl, chapters, "/c/1", 1_000L, resume("/c/3", 2_000L)),
        )
        // Local history is newer than synced resume
        assertEquals(
            "/c/1",
            resolveResumeChapterUrl(sourceId, novelUrl, chapters, "/c/1", 3_000L, resume("/c/3", 2_000L)),
        )
    }

    @Test
    fun resolvesSyncedResumeForCanonicalLocalBooks() {
        val bookUrl = "epub:sha256:" + "a".repeat(64)
        val bookNovelId = SyncIds.novelId(LocalBooks.SOURCE_ID, bookUrl)
        val chUrl = "$bookUrl/OEBPS/ch02.xhtml"
        val chapters = listOf(
            ChapterEntity(id = 1, novelId = 1, url = "$bookUrl/OEBPS/ch01.xhtml", name = "Ch 1", chapterNumber = 1f),
            ChapterEntity(id = 2, novelId = 1, url = chUrl, name = "Ch 2", chapterNumber = 2f, readProgress = 0.5f),
        )
        val resolved = resolveResumeChapterUrl(LOCAL_SOURCE_ID, bookUrl, chapters, null, null, resume(chUrl, 5_000L, bookNovelId))
        assertEquals(chUrl, resolved)
        assertEquals(chUrl, selectContinueChapter(chapters, resolved)?.url)
    }

    @Test
    fun activeReaderTrackerHandlesReentrantEnterAndLeave() {
        val tracker = ActiveReaderTracker()
        assertFalse(tracker.isActive(42L))
        tracker.enter(42L)
        tracker.enter(42L)
        assertTrue(tracker.isActive(42L))
        tracker.leave(42L)
        assertTrue(tracker.isActive(42L))
        tracker.leave(42L)
        assertFalse(tracker.isActive(42L))
        tracker.leave(42L)
        assertFalse(tracker.isActive(42L))
    }

    @Test
    fun returnsNullForEmptyChapterList() {
        assertNull(selectContinueChapter(emptyList(), "/c/1"))
    }
}
