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

    @Test fun sharedHistoryUsesTheSelectedRowForBothContinueActions() {
        val rows = listOf(chapter(2, read = true), chapter(3), chapter(4).copy(url = "/c/3"))
        val selected = resolveResume(sourceId, novelUrl, rows, "/c/3", 2_000L, null, latestHistoryChapterId = 4L)
        assertEquals(4L, selectContinueChapter(rows, selected)?.id)
        assertEquals(4L, rows[requireNotNull(selectChapterAfterFinishedElsewhere(rows, 2L, selected))].id)
    }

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
    fun pendingLocalResumeTakesPrecedenceOverHigherHlcSyncedResume() {
        val chapters = listOf(chapter(1), chapter(2), chapter(3))
        val resolved = resolveResume(
            sourceId = sourceId,
            novelUrl = novelUrl,
            chapters = chapters,
            latestHistoryChapterUrl = "/c/1",
            latestHistoryOpenedAt = 1_000L,
            syncedResume = resume("/c/3", 5_000L),
            hasPendingLocalResume = true,
        )
        assertEquals(ResolvedResume("/c/1", 1_000L), resolved)
        assertEquals("/c/1", selectContinueChapter(chapters, resolved)?.url)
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
        // Unread chapter whose stored progress stayed at 1.0 (marked unread after finishing) counts as 0.
        assertFalse(shouldShowContinueLabel(listOf(chapter(1, read = false, progress = 1f), chapter(2)), null))
        // Partial progress below 1.0 still shows Continue.
        assertTrue(shouldShowContinueLabel(listOf(chapter(1, read = false, progress = 0.99f), chapter(2)), null))
    }

    @Test
    fun selectChapterAfterFinishedElsewhereSkipsFinishedChaptersToRemoteResumeOrNextUnread() {
        val chapters = listOf(
            chapter(1, read = true),
            chapter(2, read = true),
            chapter(3, read = true),
            chapter(4, read = false, progress = 0.25f),
            chapter(5, read = false, progress = 0.42f),
        )
        // Other device finished 1..3 and is reading 5 at 42% -> jumps directly to index 4 (chapter 5).
        assertEquals(
            4,
            selectChapterAfterFinishedElsewhere(chapters, currentChapterId = 1L, resume = ResolvedResume("/c/5", 5_000L)),
        )
        // Without a further unread resume -> jumps to next unread (index 3, chapter 4).
        assertEquals(
            3,
            selectChapterAfterFinishedElsewhere(chapters, currentChapterId = 1L, resume = ResolvedResume("/c/3", 3_000L)),
        )
        // When immediate next is unread and no later resume -> goes to immediate next (index 1).
        val nextUnread = listOf(chapter(1, read = true), chapter(2, read = false), chapter(3, read = false))
        assertEquals(
            1,
            selectChapterAfterFinishedElsewhere(nextUnread, currentChapterId = 1L, resume = null),
        )
    }

    @Test
    fun activeReaderTrackerHandlesReentrantEnterAtomicDeferAndSuperseding() = runTest {
        val tracker = ActiveReaderTracker()
        val released = ArrayList<DeferredChapterRelease>()
        val job = backgroundScope.launch { tracker.releasedDeferred.collect { released += it } }
        runCurrent()

        assertFalse(tracker.isActive(42L))
        assertFalse(tracker.deferIfActive(42L, reset = false))
        tracker.enter(42L)
        tracker.enter(42L)
        assertTrue(tracker.deferIfActive(42L, reset = false))
        assertTrue(tracker.isActive(42L))
        tracker.leave(42L)
        assertTrue(tracker.isActive(42L))
        assertEquals(emptyList<DeferredChapterRelease>(), released)
        tracker.leave(42L)
        runCurrent()
        assertFalse(tracker.isActive(42L))
        assertEquals(listOf(DeferredChapterRelease(42L, reset = false)), released)

        // Tombstone reset while active emits reset = true, and a newer update supersedes reset = true.
        tracker.enter(44L)
        assertTrue(tracker.deferIfActive(44L, reset = true))
        tracker.leave(44L)
        runCurrent()
        assertEquals(
            listOf(DeferredChapterRelease(42L, reset = false), DeferredChapterRelease(44L, reset = true)),
            released,
        )

        tracker.enter(45L)
        assertTrue(tracker.deferIfActive(45L, reset = true))
        assertTrue(tracker.deferIfActive(45L, reset = false))
        tracker.leave(45L)
        runCurrent()
        assertEquals(
            listOf(
                DeferredChapterRelease(42L, reset = false),
                DeferredChapterRelease(44L, reset = true),
                DeferredChapterRelease(45L, reset = false),
            ),
            released,
        )
        job.cancel()
    }

    @Test
    fun activeChapterGuardKeepsOutgoingChapterActiveUntilPendingWritesComplete() = runTest {
        val tracker = ActiveReaderTracker()
        val released = ArrayList<DeferredChapterRelease>()
        val collectJob = backgroundScope.launch { tracker.releasedDeferred.collect { released += it } }
        var flushBarrier = CompletableDeferred<Unit>()
        val guard = ActiveChapterGuard(tracker, backgroundScope) { flushBarrier.await() }
        runCurrent()

        // Open chapter 1 and simulate a remote pull deferred while active.
        guard.switchTo(1L)
        assertTrue(tracker.deferIfActive(1L, reset = false))
        assertTrue(tracker.isActive(1L))

        // Switch to chapter 2 while chapter 1's async flush is still in flight.
        guard.switchTo(2L)
        runCurrent()
        assertTrue(tracker.isActive(2L))
        assertTrue("Outgoing chapter must stay active until flush finishes", tracker.isActive(1L))
        assertEquals(emptyList<DeferredChapterRelease>(), released)

        // Complete flush without local write -> chapter 1 leaves and triggers deferred reconcile.
        flushBarrier.complete(Unit)
        runCurrent()
        assertFalse(tracker.isActive(1L))
        assertTrue(tracker.isActive(2L))
        assertEquals(listOf(DeferredChapterRelease(1L, reset = false)), released)

        // During teardown (switchTo(null)), chapter 2 stays active until its pending write finishes.
        // The place that was put off is released also after a write here: whether it is newer
        // than that is for the mirror to say, which knows what still waits to be sent.
        flushBarrier = CompletableDeferred()
        assertTrue(tracker.deferIfActive(2L, reset = false))
        guard.switchTo(null)
        runCurrent()
        assertTrue("Teardown chapter must stay active until flush finishes", tracker.isActive(2L))
        flushBarrier.complete(Unit)
        runCurrent()
        assertFalse(tracker.isActive(2L))
        assertEquals(listOf(DeferredChapterRelease(1L, reset = false), DeferredChapterRelease(2L, reset = false)), released)
        collectJob.cancel()
    }

    @Test
    fun fallsBackToAdoptedChapterWhenPreferredRemoteChapterIsMissingUntilRefreshAddsIt() {
        val chaptersBefore = listOf(chapter(1, read = true), chapter(2, read = true), chapter(3), chapter(4), chapter(5))
        // Local history is newer (/c/3 at 20_000) than adopted /c/5 (5_000); remote /c/12 (15_000) is missing locally.
        val beforeRefresh = resolveResume(
            sourceId = sourceId,
            novelUrl = novelUrl,
            chapters = chaptersBefore,
            latestHistoryChapterUrl = "/c/3",
            latestHistoryOpenedAt = 20_000L,
            syncedResume = resume("/c/12", 15_000L),
            preferSyncedResume = true,
            fallbackSyncedChapterUrl = "/c/5",
            fallbackSyncedOpenedAt = 5_000L,
        )
        assertEquals(ResolvedResume("/c/5", 5_000L), beforeRefresh)
        assertEquals("/c/5", selectContinueChapter(chaptersBefore, beforeRefresh)?.url)

        // Pending local resume still overrides both the preferred remote target and the adopted fallback.
        val pendingLocal = resolveResume(
            sourceId = sourceId,
            novelUrl = novelUrl,
            chapters = chaptersBefore,
            latestHistoryChapterUrl = "/c/3",
            latestHistoryOpenedAt = 20_000L,
            syncedResume = resume("/c/12", 15_000L),
            hasPendingLocalResume = true,
            preferSyncedResume = true,
            fallbackSyncedChapterUrl = "/c/5",
            fallbackSyncedOpenedAt = 5_000L,
        )
        assertEquals(ResolvedResume("/c/3", 20_000L), pendingLocal)

        // Once refresh adds /c/12, Continue switches directly to /c/12.
        val chaptersAfter = chaptersBefore + chapter(12)
        val afterRefresh = resolveResume(
            sourceId = sourceId,
            novelUrl = novelUrl,
            chapters = chaptersAfter,
            latestHistoryChapterUrl = "/c/3",
            latestHistoryOpenedAt = 20_000L,
            syncedResume = resume("/c/12", 15_000L),
            preferSyncedResume = true,
            fallbackSyncedChapterUrl = "/c/5",
            fallbackSyncedOpenedAt = 5_000L,
        )
        assertEquals(ResolvedResume("/c/12", 15_000L), afterRefresh)
        assertEquals("/c/12", selectContinueChapter(chaptersAfter, afterRefresh)?.url)
    }

    @Test
    fun returnsNullForEmptyChapterList() {
        assertNull(selectContinueChapter(emptyList(), ResolvedResume("/c/1", 1_000L)))
    }
}
