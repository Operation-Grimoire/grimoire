package io.grimoire.app.ui.screen.reader

import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.KeptPlaceEntity
import io.grimoire.reading.place.PlaceRule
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
    ) = readerOffer(chapter, kept, finished, opened, other, hasNext, incognito, now)

    private val further = KeptPlaceEntity(1, 0.8, NOW)

    // Opening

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
        assertEquals(ReaderOffer.Finished, offer(opening.chapter, finished = true))
        // One that was read before opens as always.
        assertFalse(readerOpening(chapter(1f, read = true), chapter(1f, read = true), asked = true).finished)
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
        assertEquals(ReaderOffer.Finished, offer(kept = finished))
        assertEquals(ReaderOffer.Finished, offer(chapter(0.6f, read = true), finished))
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
        assertNull(offer(kept = further, finished = true, opened = true, other = ReaderOffer.OtherChapter(7, "Chapter 7"), incognito = true))
    }

    private companion object {
        const val NOW = 1_000_000L
    }
}
