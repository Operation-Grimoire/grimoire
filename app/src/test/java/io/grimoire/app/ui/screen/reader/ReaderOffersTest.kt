package io.grimoire.app.ui.screen.reader

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.KeptPlaceEntity
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.ChapterOrigin
import io.grimoire.reading.LoadedChapter
import io.grimoire.reading.NovelKey
import io.grimoire.reading.anchor.CanonicalDocument
import io.grimoire.reading.anchor.LegacyReaderViewport
import io.grimoire.reading.anchor.ReaderCheckpoints
import io.grimoire.reading.anchor.ReadingAnchor
import io.grimoire.reading.place.PlaceRule
import io.grimoire.reading.storage.ChapterStorageObservation
import io.grimoire.reading.storage.CheckpointCommand
import io.grimoire.reading.storage.CheckpointCommit
import io.grimoire.reading.storage.ReadingCheckpointDao
import io.grimoire.reading.storage.ReadingSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The case table of docs/sync.md, "Reading places", as the reader shows it. */
class ReaderOffersTest {
    private fun chapter(progress: Float, read: Boolean = false, anchor: Int = 0) =
        ChapterEntity(id = 1, novelId = 1, url = "/c/1", name = "Chapter 1", readProgress = progress, read = read, readAnchorItemIndex = anchor)

    private fun offer(
        chapter: ChapterEntity? = chapter(0.44f),
        kept: KeptPlaceEntity? = null,
        finished: Boolean = false,
        opened: Boolean = false,
        other: ReaderOffer.OtherChapter? = null,
        hasNext: Boolean = true,
        incognito: Boolean = false,
        now: Long = NOW,
        finishedIsImmediateNext: Boolean = true,
    ) = readerOffer(chapter, kept, finished, opened, other, hasNext, incognito, now, finishedIsImmediateNext)

    private val further = KeptPlaceEntity(1, 0.8, NOW)

    // Opening

    @Test fun aRereadFinishedElsewhereOpensAtTheTopWithoutAnnouncingAMove() {
        val opening = readerOpening(chapter(.45f, read = true), chapter(1f, read = true), true)
        assertTrue(opening.resetToStart)
        assertFalse(opening.moved)
    }

    @Test fun reopeningTheEndIgnoresAnchorsButKeepsTheReadMarkAndStoredProgress() {
        val end = chapter(1f, read = true, anchor = 42)
        val partial = end.copy(readProgress = 0.43f)
        for (asked in listOf(false, true)) {
            val opening = readerOpening(end, end, asked)
            assertTrue(opening.resetToStart)
            assertTrue(opening.chapter.read)
            assertEquals(1f, opening.chapter.readProgress)
            assertFalse(opening.moved)
            assertFalse(opening.finished)
            assertFalse(readerOpening(partial, partial, asked).resetToStart)
        }
    }

    @Test fun aChapterOpensAtThePlaceThatCameInTime() {
        val opening = readerOpening(chapter(0.38f, anchor = 12), chapter(0.8f), asked = true)
        assertEquals(0.8f, opening.chapter.readProgress)
        assertTrue(opening.moved)
        assertFalse(opening.finished)
        // Nothing new came, or it is this device's own (read aloud goes on by itself).
        assertFalse(readerOpening(chapter(0.38f), chapter(0.38f), asked = true).moved)
        assertFalse(readerOpening(chapter(0.38f), chapter(0.8f), asked = false).moved)
    }

    @Test fun aChapterFinishedElsewhereOpensWhereThisDeviceWas() {
        val opening = readerOpening(chapter(0.38f, anchor = 12), chapter(1f, read = true), asked = true)
        assertEquals(0.38f, opening.chapter.readProgress)
        assertEquals(12, opening.chapter.readAnchorItemIndex)
        assertTrue(opening.chapter.read)
        assertTrue(opening.finished)
        assertFalse(opening.moved)
        assertEquals(ReaderOffer.Finished(isImmediateNext = true), offer(opening.chapter, finished = true))
        // One that was read before opens as always.
        assertFalse(readerOpening(chapter(1f, read = true), chapter(1f, read = true), asked = true).finished)
        // One marked unread locally (read = false, stored progress = 1f, stale anchor) still opens at 0 and shows the offer.
        val unreadFinished = readerOpening(chapter(1f, read = false, anchor = 42), chapter(1f, read = true), asked = true)
        assertEquals(0f, unreadFinished.chapter.readProgress)
        assertEquals(0, unreadFinished.chapter.readAnchorItemIndex)
        assertTrue(unreadFinished.finished)
        assertEquals(ReaderOffer.Finished(isImmediateNext = true), offer(unreadFinished.chapter, finished = true))
        // Marked unread locally, fetch brings nothing new: does not falsely report moved.
        assertFalse(readerOpening(chapter(1f, read = false), chapter(1f, read = false), asked = true).moved)
    }

    @Test fun anUnreadFinishedChapterThatFinishesElsewhereStillOpensAtStartWithSavedCheckpoint() = runBlocking {
        val key = ChapterKey(NovelKey(1, "/n"), "/c/1")
        val pages = (0..10).map { NovelPage(it, PageContent.Text("Paragraph $it with enough text to matter.")) }
        val loaded = androidReaderContent(1, key, LoadedChapter(pages, ChapterOrigin.SOURCE))
        val endAnchor = loaded.projection.capture(10)!!
        val dao = object : ReadingCheckpointDao {
            override suspend fun register(observation: ChapterStorageObservation, document: CanonicalDocument): ReadingSession? =
                ReadingSession("s1", observation, document, endAnchor)
            override suspend fun commit(command: CheckpointCommand): CheckpointCommit =
                CheckpointCommit.Committed(command.anchor, command.sequence, false)
            override suspend fun read(key: ChapterKey): ReadingAnchor? = endAnchor
        }
        val checkpoints = ReaderCheckpoints(dao)

        // Device A had marked Chapter 1 unread (read=false, readProgress=1f, legacy anchor + checkpoint at end),
        // and Device B finished it (read=true, readProgress=1f) while opening.
        val opening = readerOpening(chapter(1f, read = false, anchor = 10), chapter(1f, read = true, anchor = 10), asked = true)
        assertTrue(opening.finished)
        assertTrue(opening.resetToStart)
        val fresh = opening.chapter
        val legacy = LegacyReaderViewport(fresh.readAnchorItemIndex, fresh.readAnchorItemOffset).takeIf {
            !opening.resetToStart && (fresh.readAnchorItemIndex != 0 || fresh.readAnchorItemOffset != 0)
        }
        val prepared = prepareReaderCheckpoint(loaded, checkpoints, legacy, fresh.readProgress, fresh.read, resetToStart = opening.resetToStart)
        assertEquals(PageTarget(0), prepared.opening)
        assertNull(prepared.notice())
        assertEquals(ReaderOffer.Finished(isImmediateNext = true), offer(fresh, finished = true))
    }

    @Test fun readerChapterPercentCountsUnreadFinishedAsZeroButNeverJumpsWhileFinishingLive() {
        val unreadFinished = chapter(1f, read = false)
        assertEquals(0, readerChapterPercent(unreadFinished, live = null))
        // Reader just scrolled to the bottom right now, before the async read mark arrives: shows 100%.
        assertEquals(100, readerChapterPercent(unreadFinished, live = ReaderPosition(1, 1f, 5, 0)))
        assertEquals(50, readerChapterPercent(chapter(0.5f, read = false), live = null))
        assertEquals(100, readerChapterPercent(chapter(1f, read = true), live = null))
    }

    @Test fun theLastChapterFinishedElsewhereIsReadAlthoughNothingIsOffered() {
        val done = KeptPlaceEntity(1, null, NOW)
        assertNull(offer(kept = done, hasNext = false))
        assertTrue(isFinishedElsewhere(chapter(0.44f), done, finished = false, incognito = false, now = NOW))
        assertTrue(isFinishedElsewhere(chapter(0.44f), null, finished = true, incognito = false, now = NOW))
        assertFalse(isFinishedElsewhere(chapter(0.44f), further, finished = false, incognito = false, now = NOW))
        assertFalse(isFinishedElsewhere(chapter(0.44f), done, finished = false, incognito = true, now = NOW))
        assertFalse(isFinishedElsewhere(chapter(0.44f), done.copy(chapterId = 2), finished = false, incognito = false, now = NOW))
        assertFalse(isFinishedElsewhere(null, done, finished = false, incognito = false, now = NOW))
    }

    // Continue: other devices follow the chapter that is recorded as opened last.

    @Test fun continueRecordsTheChapterOnlyOnceTheAccountWasAsked() {
        var recorded = 0
        val opening = ContinuedOpening({ false }) { recorded++ }
        opening.shown()
        opening.moved()
        assertEquals("Another device may have opened a newer one", 0, recorded)
        opening.looked(offered = false)
        assertEquals(1, recorded)
        opening.moved(); opening.chosen(); opening.closed()
        assertEquals(1, recorded)
    }

    @Test fun continueNeverRecordsUntilContentIsActuallyShownAndCountsAfterRetry() {
        // Error, Cloudflare check, empty chapter, or leaving while loading: never recorded.
        var failedCount = 0
        val failed = ContinuedOpening({ false }) { failedCount++ }
        failed.looked(offered = false)
        assertEquals("Must not record before text or image is shown", 0, failedCount)
        failed.closed()
        assertEquals(0, failedCount)

        // Leaving for another chapter before content loads: never recorded even if shown fires late.
        var leftCount = 0
        val left = ContinuedOpening({ false }) { leftCount++ }
        left.looked(offered = false)
        left.leftForOther()
        left.shown()
        assertEquals(0, leftCount)

        // Retry succeeds after "Try again": recorded once content is shown.
        var retriedCount = 0
        val retried = ContinuedOpening({ false }) { retriedCount++ }
        retried.looked(offered = false)
        assertEquals(0, retriedCount)
        retried.shown()
        assertEquals(1, retriedCount)
        retried.shown()
        assertEquals(1, retriedCount)
    }

    @Test fun aNewerChapterElsewhereStaysTheLastOneUntilTheReaderStaysWithThisOne() {
        fun recorded(then: ContinuedOpening.() -> Unit): Int {
            var recorded = 0
            ContinuedOpening({ false }) { recorded++ }.apply { shown(); moved(); looked(offered = true); then() }
            return recorded
        }
        assertEquals("Closed without an answer", 0, recorded { closed() })
        assertEquals("Took the other chapter", 0, recorded { leftForOther(); chosen(); closed() })
        assertEquals("Dismissed the offer", 1, recorded { chosen() })
        assertEquals("Read on with the offer in sight", 1, recorded { moved(); moved() })
    }

    @Test fun aReaderClosedBeforeTheAnswerCountsOnlyWhenTheChapterWasReadIn() {
        var recorded = 0
        ContinuedOpening({ false }) { recorded++ }.apply { shown(); closed() }
        assertEquals(0, recorded)
        ContinuedOpening({ false }) { recorded++ }.apply { shown(); moved(); closed(); looked(offered = false) }
        assertEquals(1, recorded)
    }

    @Test fun aChapterThatWasReadWholeBeforeTheAnswerCountsAndIsNoAnswerToAnOffer() {
        var recorded = 0
        ContinuedOpening({ false }) { recorded++ }.apply { shown(); readWhole(); closed() }
        assertEquals(1, recorded)
        ContinuedOpening({ false }) { recorded++ }.apply { shown(); looked(offered = true); readWhole(); closed() }
        assertEquals("Chapter 10 of the other device stays the last one", 1, recorded)
    }

    @Test fun anOpeningIsPrivateWhenIncognitoIsOnByThenOrWasBefore() {
        val recorded = ArrayList<Boolean>()
        for ((before, then) in listOf(false to false, false to true, true to false)) {
            var incognito = before
            val opening = ContinuedOpening({ incognito }) { recorded += it }
            opening.shown()
            opening.looked(offered = true)
            incognito = then
            opening.moved()
        }
        assertEquals(listOf(false, true, true), recorded)
    }

    @Test fun openingWaitsForTheAnswerAndNoLongerThanTheRuleSays() = runBlocking {
        val answer = CompletableDeferred<Unit>()
        var asked = 0
        fun latest(can: Boolean, since: Long?) = LatestPlace(this, { can }, { since }) { asked++; answer.await() }
        // Offline, signed out or in Incognito; or fetched a moment ago.
        assertNull(latest(false, null).ask().job)
        assertNull(latest(true, 1_000).ask().job)
        assertEquals(0, asked)

        val slow = latest(true, null).ask()
        val started = System.nanoTime()
        slow.await()
        val waited = (System.nanoTime() - started) / 1_000_000
        assertTrue("$waited ms", waited in PlaceRule.OPEN_WAIT_MILLIS - 100..PlaceRule.OPEN_WAIT_MILLIS + 1_000)
        assertTrue("It goes on, for the offer", slow.job!!.isActive)
        // The time is counted from the request: the chapter may have taken as long to load.
        val again = System.nanoTime()
        slow.await()
        assertTrue((System.nanoTime() - again) / 1_000_000 < 500)
        answer.complete(Unit)
        slow.job.join()
        assertEquals(1, asked)
    }

    // Offers

    @Test fun aFurtherPlaceIsOfferedUntilTheReaderReachesIt() {
        assertEquals(ReaderOffer.Further(0.8), offer(kept = further))
        assertEquals(80, ReaderOffer.Further(0.8).percent)
        // Offer percentage uses shownPercent rounding (round down, never 100% below 1.0).
        assertEquals(45, ReaderOffer.Further(0.456).percent)
        assertEquals(99, ReaderOffer.Further(0.996).percent)
        assertEquals("After a small step", ReaderOffer.Further(0.8), offer(chapter(0.6f), further))
        assertNull(offer(chapter(0.76f), further))
        assertNull(offer(chapter(0.95f), further))
        assertNull("Marked read here", offer(chapter(0.44f, read = true), further))
        assertNull("After a month", offer(kept = further, now = NOW + PlaceRule.KEEP_MILLIS))
        assertNull("Of another chapter", offer(kept = further.copy(chapterId = 2)))
        assertNull(offer(chapter = null, kept = further))
    }

    @Test fun aChapterFinishedElsewhereOffersTheNextOne() {
        val finished = KeptPlaceEntity(1, null, NOW)
        // The page does not know yet that the chapter is read.
        assertEquals(ReaderOffer.Finished(isImmediateNext = true), offer(kept = finished))
        assertEquals(ReaderOffer.Finished(isImmediateNext = false), offer(kept = finished, finishedIsImmediateNext = false))
        assertEquals(ReaderOffer.Finished(isImmediateNext = true), offer(chapter(0.6f, read = true), finished))
        assertNull("Read to the end", offer(chapter(1f, read = true), finished))
        assertNull("There is none", offer(kept = finished, hasNext = false))
    }

    @Test fun oneThingIsSaidAtATimeAndThePlaceInThisChapterFirst() {
        val other = ReaderOffer.OtherChapter(7, "Chapter 7")
        assertEquals(ReaderOffer.Further(0.8), offer(kept = further, other = other, opened = true))
        assertEquals(other, offer(other = other, opened = true))
        assertNull("It is the open one", offer(other = other.copy(chapterId = 1)))
        assertEquals(ReaderOffer.Opened, offer(opened = true))
        assertNull(offer())
    }

    @Test fun incognitoShowsNothing() {
        assertNull(
            readerOffer(
                chapter = chapter(0.44f), kept = further, finished = true, opened = true,
                other = ReaderOffer.OtherChapter(7, "Chapter 7"), hasNext = true, incognito = true,
                now = NOW, returnTo = ReaderOffer.ReturnChapter(5, "V. In the Golden Age"),
            ),
        )
    }

    @Test fun openingAnEarlierChapterOffersReturnExceptInContinueIncognitoOrWhenHiddenLocked() {
        val chapters = (1..5).map { i ->
            ChapterEntity(id = i.toLong(), novelId = 1, url = "/c/$i", name = "Chapter $i", chapterNumber = i.toFloat())
        }
        val expected = ReaderOffer.ReturnChapter(5L, "Chapter 5")
        assertEquals(
            expected,
            lookbackReturnChapter(chapters, openedIndex = 1, previousId = 5L, previousUrl = "/c/5", fromContinue = false, incognito = false),
        )
        assertNull(
            lookbackReturnChapter(chapters, openedIndex = 4, previousId = 5L, previousUrl = "/c/5", fromContinue = false, incognito = false),
        )
        assertNull(
            lookbackReturnChapter(chapters, openedIndex = 1, previousId = 5L, previousUrl = "/c/5", fromContinue = true, incognito = false),
        )
        assertNull(
            lookbackReturnChapter(chapters, openedIndex = 1, previousId = 5L, previousUrl = "/c/5", fromContinue = false, incognito = true),
        )
        val lockedChapters = chapters.map { if (it.id == 5L) it.copy(locked = true) else it }
        assertNull(
            lookbackReturnChapter(lockedChapters, openedIndex = 1, previousId = 5L, previousUrl = "/c/5", fromContinue = false, incognito = false),
        )

        // Shown below sync offers, hidden when hidden-shelf is locked or already on that chapter.
        assertEquals(expected, readerOffer(chapter(0.1f), null, false, false, null, true, false, NOW, returnTo = expected, hiddenLocked = false))
        assertNull(readerOffer(chapter(0.1f), null, false, false, null, true, false, NOW, returnTo = expected, hiddenLocked = true))
        assertEquals(ReaderOffer.Further(0.8), readerOffer(chapter(0.1f), further, false, false, null, true, false, NOW, returnTo = expected))
        assertNull(readerOffer(chapter(0.1f).copy(id = 5L), null, false, false, null, true, false, NOW, returnTo = expected))
    }

    @Test fun finishedElsewhereSignalStillFiresWhenCachedChapterProgressIsStaleAfterUnreadAndScrollUp() {
        // After in-session mark-unread + scroll up to 20%, _chapters[idx] still carries stale
        // readProgress = 1f while livePosition is 0.2f. isFinishedElsewhere on the stale row
        // returns false, whereas hasFinishedElsewhereSignal stays true so finishedIsImmediateNext
        // resolves the jump target accurately without querying Room on every scroll frame.
        val staleRow = chapter(1f, read = false)
        val liveShown = chapter(0.2f, read = false)
        val keptFinished = KeptPlaceEntity(staleRow.id, null, NOW)

        assertFalse(isFinishedElsewhere(staleRow, keptFinished, finished = false, incognito = false, now = NOW + 1_000L))
        assertTrue(hasFinishedElsewhereSignal(staleRow, keptFinished, finished = false, incognito = false))
        assertFalse(hasFinishedElsewhereSignal(staleRow, keptFinished, finished = false, incognito = true))
        assertFalse(hasFinishedElsewhereSignal(staleRow, keptFinished.copy(fraction = 0.8), finished = false, incognito = false))
        assertTrue(hasFinishedElsewhereSignal(staleRow, kept = null, finished = true, incognito = false))
        assertEquals(
            ReaderOffer.Finished(isImmediateNext = false),
            readerOffer(
                chapter = liveShown,
                kept = keptFinished,
                finished = false,
                opened = false,
                other = null,
                hasNext = true,
                incognito = false,
                now = NOW + 1_000L,
                finishedIsImmediateNext = false,
            ),
        )
    }

    private companion object {
        const val NOW = 1_000_000L
    }
}
