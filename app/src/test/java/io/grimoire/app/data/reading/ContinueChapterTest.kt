package io.grimoire.app.data.reading

import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ContinueChapterTest {
    private val sourceId = 17L
    private val novelUrl = "/n/1"
    private val novelId = SyncIds.novelId(sourceId, novelUrl)

    private fun chapter(
        n: Int,
        read: Boolean = false,
        progress: Float = 0f,
        firstReadAt: Long? = null,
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
        firstReadAt = firstReadAt,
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
            chapter(2, read = true, firstReadAt = 1_000L),
            chapter(3, read = false, progress = 0.65f),
            chapter(4, read = false),
        )
        val resolved = resolveResume(sourceId, novelUrl, chapters, null, null, resume("/c/3", 2_000L))
        assertEquals(ResolvedResume("/c/3", 2_000L), resolved)
        assertEquals("/c/3", selectContinueChapter(chapters, resolved)?.url)
    }

    @Test
    fun explicitMarkReadWithPartialProgressAdvancesToNextUnreadChapter() {
        // User opened chapter 3 at 10_500, read to 60%, explicitly marked read (completionTime floors to 10_000),
        // and exited while chapter 4 is unread -> Continue must advance to chapter 4.
        val chapters = listOf(
            chapter(1, read = true, progress = 1f, firstReadAt = 5_000L),
            chapter(2, read = true, progress = 1f, firstReadAt = 8_000L),
            chapter(3, read = true, progress = 0.6f, firstReadAt = 10_000L),
            chapter(4, read = false, progress = 0f),
        )
        assertEquals("/c/4", selectContinueChapter(chapters, ResolvedResume("/c/3", 10_500L))?.url)
        // Also when marked read after opening (openedAt < firstReadAt).
        assertEquals("/c/4", selectContinueChapter(chapters, ResolvedResume("/c/3", 9_000L))?.url)
    }

    @Test
    fun genuineRereadOpenedAfterCompletionResumesMidChapter() {
        // Chapter 2 was completed at 10_000 and genuinely reopened later at 50_000 to reread at 45%.
        val chapters = listOf(
            chapter(1, read = true, progress = 1f, firstReadAt = 5_000L),
            chapter(2, read = true, progress = 0.45f, firstReadAt = 10_000L),
            chapter(3, read = false, progress = 0f),
        )
        assertEquals("/c/2", selectContinueChapter(chapters, ResolvedResume("/c/2", 50_000L))?.url)
    }

    @Test
    fun advancesPastFinishedResumeChapterToNextUnreadAfterIt() {
        val chapters = listOf(
            chapter(1, read = false), // skipped prologue
            chapter(2, read = true, progress = 1f, firstReadAt = 1_000L),
            chapter(3, read = true, progress = 1f, firstReadAt = 2_000L),
            chapter(4, read = false, progress = 0f),
        )
        assertEquals("/c/4", selectContinueChapter(chapters, ResolvedResume("/c/3", 2_000L))?.url)
    }

    @Test
    fun fallsBackWhenResumeChapterIsLockedOrMissing() {
        val chapters = listOf(
            chapter(1, read = true, firstReadAt = 1_000L),
            chapter(2, read = false),
            chapter(3, read = false, locked = true),
        )
        assertEquals("/c/2", selectContinueChapter(chapters, ResolvedResume("/c/3", 2_000L))?.url)
        assertEquals("/c/2", selectContinueChapter(chapters, ResolvedResume("/c/999", 2_000L))?.url)
        assertEquals("/c/2", selectContinueChapter(chapters, null)?.url)
    }

    @Test
    fun prefersNewerTimestampAndBreaksTiesInFavorOfSyncedResume() {
        val chapters = listOf(chapter(1), chapter(2), chapter(3))
        // Synced resume is newer than local history
        assertEquals(
            ResolvedResume("/c/3", 2_000L),
            resolveResume(sourceId, novelUrl, chapters, "/c/1", 1_000L, resume("/c/3", 2_000L)),
        )
        // Local history is newer than synced resume
        assertEquals(
            ResolvedResume("/c/1", 3_000L),
            resolveResume(sourceId, novelUrl, chapters, "/c/1", 3_000L, resume("/c/3", 2_000L)),
        )
        // Exact timestamp tie between different local and synced chapters selects the synced chapter
        val tied = resolveResume(sourceId, novelUrl, chapters, "/c/1", 2_000L, resume("/c/3", 2_000L))
        assertEquals(ResolvedResume("/c/3", 2_000L), tied)
        assertEquals("/c/3", selectContinueChapter(chapters, tied)?.url)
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
        val resolved = resolveResume(LOCAL_SOURCE_ID, bookUrl, chapters, null, null, resume(chUrl, 5_000L, bookNovelId))
        assertEquals(ResolvedResume(chUrl, 5_000L), resolved)
        assertEquals(chUrl, selectContinueChapter(chapters, resolved)?.url)
    }

    @Test
    fun continueLabelShowsContinueForUnfinishedSyncedProgressOrResume() {
        val untouched = listOf(chapter(1), chapter(2))
        assertFalse(shouldShowContinueLabel(untouched, null))
        assertTrue(shouldShowContinueLabel(untouched, ResolvedResume("/c/1", 2_000L)))
        assertTrue(shouldShowContinueLabel(listOf(chapter(1, progress = 0.4f), chapter(2)), null))
        assertTrue(shouldShowContinueLabel(listOf(chapter(1, read = true), chapter(2)), null))
    }

    @Test
    fun activeReaderTrackerHandlesReentrantEnterAndDeferredRelease() = runTest {
        val tracker = ActiveReaderTracker()
        val released = ArrayList<Long>()
        val job = backgroundScope.launch { tracker.releasedDeferred.collect { released += it } }
        runCurrent()

        assertFalse(tracker.isActive(42L))
        tracker.enter(42L)
        tracker.enter(42L)
        tracker.markDeferred(42L)
        assertTrue(tracker.isActive(42L))
        tracker.leave(42L)
        assertTrue(tracker.isActive(42L))
        assertEquals(emptyList<Long>(), released)
        tracker.leave(42L)
        runCurrent()
        assertFalse(tracker.isActive(42L))
        assertEquals(listOf(42L), released)

        // Writing local progress suppresses deferred release.
        tracker.enter(43L)
        tracker.markDeferred(43L)
        tracker.leave(43L, wroteLocalProgress = true)
        runCurrent()
        assertFalse(tracker.isActive(43L))
        assertEquals(listOf(42L), released)
        job.cancel()
    }

    @Test
    fun activeChapterGuardKeepsOutgoingChapterActiveUntilPendingWritesComplete() = runTest {
        val tracker = ActiveReaderTracker()
        val released = ArrayList<Long>()
        val collectJob = backgroundScope.launch { tracker.releasedDeferred.collect { released += it } }
        var flushBarrier = CompletableDeferred<Unit>()
        val guard = ActiveChapterGuard(tracker, backgroundScope) { flushBarrier.await() }
        runCurrent()

        // Open chapter 1 and simulate a remote pull deferred while active.
        guard.switchTo(1L)
        tracker.markDeferred(1L)
        assertTrue(tracker.isActive(1L))

        // Switch to chapter 2 while chapter 1's async flush is still in flight.
        guard.switchTo(2L)
        runCurrent()
        assertTrue(tracker.isActive(2L))
        assertTrue("Outgoing chapter must stay active until flush finishes", tracker.isActive(1L))
        assertEquals(emptyList<Long>(), released)

        // Complete flush without local write -> chapter 1 leaves and triggers deferred reconcile.
        flushBarrier.complete(Unit)
        runCurrent()
        assertFalse(tracker.isActive(1L))
        assertTrue(tracker.isActive(2L))
        assertEquals(listOf(1L), released)

        // During teardown (switchTo(null)), chapter 2 stays active until its pending write finishes;
        // a local progress write suppresses deferred remote overwrite.
        flushBarrier = CompletableDeferred()
        tracker.markDeferred(2L)
        guard.switchTo(null)
        runCurrent()
        assertTrue("Teardown chapter must stay active until flush finishes", tracker.isActive(2L))
        guard.markLocalProgressWritten(2L)
        flushBarrier.complete(Unit)
        runCurrent()
        assertFalse(tracker.isActive(2L))
        assertEquals(listOf(1L), released)
        collectJob.cancel()
    }

    @Test
    fun returnsNullForEmptyChapterList() {
        assertNull(selectContinueChapter(emptyList(), ResolvedResume("/c/1", 1_000L)))
    }
}
