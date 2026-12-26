package io.grimoire.reading.place

import io.grimoire.reading.place.PlaceOffer.Finished
import io.grimoire.reading.place.PlaceOffer.Further
import io.grimoire.reading.sync.Hlc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The case table of docs/sync.md, "Reading places", from the side of the device called "here". */
class PlaceRuleTest {
    private fun here(fraction: Double, at: Long) = StampedPlace(fraction, Hlc(at, 0, HERE))
    private fun there(fraction: Double, at: Long, device: String = THERE) = StampedPlace(fraction, Hlc(at, 0, device))

    private fun arrival(
        local: Double?,
        arriving: StampedPlace?,
        known: StampedPlace? = local?.let { here(it, 1) },
        waits: Boolean = false,
        readBefore: Boolean = false,
        readAfter: Boolean = false,
        open: Boolean = false,
        incognito: Boolean = false,
    ) = PlaceArrival(local, waits, readBefore, readAfter, known, arriving, HERE, open, incognito)

    private fun arrived(arrival: PlaceArrival, kept: PlaceOffer? = null) = PlaceRule.arrived(kept, arrival, NOW)

    // Second device opened before its fetch finished.

    @Test fun aPlaceThatArrivesBeforeTheReaderMovesIsWhereTheChapterOpens() {
        assertEquals(0.8, PlaceRule.opensAt(opened = 0.38, latest = 0.8, hasMoved = false, finishedMeanwhile = false))
        // Also one further back: the newest place wins.
        assertEquals(0.2, PlaceRule.opensAt(opened = 0.38, latest = 0.2, hasMoved = false, finishedMeanwhile = false))
        assertEquals(0.8, PlaceRule.opensAt(opened = null, latest = 0.8, hasMoved = false, finishedMeanwhile = false))
        assertNull("Nothing new", PlaceRule.opensAt(opened = 0.8, latest = 0.8, hasMoved = false, finishedMeanwhile = false))
        assertNull("Nothing known", PlaceRule.opensAt(opened = 0.8, latest = null, hasMoved = false, finishedMeanwhile = false))
    }

    @Test fun onceTheReaderMovedThePageStaysAndTheFurtherPlaceIsOffered() {
        assertNull(PlaceRule.opensAt(opened = 0.38, latest = 0.8, hasMoved = true, finishedMeanwhile = false))
        // 80% was sent there; here the reader went from 38% to 44% before hearing of it.
        val offer = arrived(arrival(local = 0.44, known = here(0.38, 1), arriving = there(0.8, 5), waits = true, open = true))
        assertEquals(Further(0.8, NOW), offer)
    }

    @Test fun openingWaitsOnlyWhenAnAnswerCanCome() {
        assertEquals(1_500L, PlaceRule.openWait(canFetch = true, sinceLastFetch = null))
        assertEquals(1_500L, PlaceRule.openWait(canFetch = true, sinceLastFetch = 5_000))
        assertEquals(0L, PlaceRule.openWait(canFetch = true, sinceLastFetch = 4_999))
        assertEquals(0L, PlaceRule.openWait(canFetch = false, sinceLastFetch = null))
        // A clock that was set back says nothing of the last fetch.
        assertEquals(1_500L, PlaceRule.openWait(canFetch = true, sinceLastFetch = -1))
    }

    // Both devices open in the same chapter.

    @Test fun theDeviceThatWasFurtherKeepsItsPlaceWhenALowerOneReplacesIt() {
        // The page stays at 80% while it is open. What it put off is taken when it closes.
        assertNull(arrived(arrival(local = 0.8, known = here(0.8, 3), arriving = there(0.44, 9), open = true)))
        val offer = arrived(arrival(local = 0.8, known = here(0.8, 3), arriving = there(0.44, 9)))
        assertEquals("The 80% to 44% of the report", Further(0.8, NOW), offer)
        assertEquals("The 18% to 10%", 0.18, (arrived(arrival(local = 0.18, arriving = there(0.10, 9))) as Further).fraction, 0.0)
    }

    @Test fun theDeviceThatIsBehindIsOfferedTheFurtherPlaceWhileItsPageStays() {
        val offer = arrived(arrival(local = 0.44, known = here(0.44, 3), arriving = there(0.8, 9), open = true))
        assertEquals(Further(0.8, NOW), offer)
        // It closes without having moved: the newer place is taken, and nothing is left to offer.
        assertNull(arrived(arrival(local = 0.44, known = here(0.44, 3), arriving = there(0.8, 9)), offer))
        // It moved first: its own place is the newest, and the offer stays.
        assertEquals(offer, arrived(arrival(local = 0.5, known = here(0.44, 3), arriving = here(0.5, 12)), offer))
    }

    @Test fun lessThanFivePointsIsNoOffer() {
        assertNull(arrived(arrival(local = 0.66, arriving = there(0.63, 9))))
        assertNull(arrived(arrival(local = 0.61, arriving = there(0.64, 9), waits = true)))
        assertTrue("Exactly five points", PlaceRule.isFurther(0.85, 0.80))
        assertFalse(PlaceRule.isFurther(0.849, 0.80))
        assertFalse(PlaceRule.isFurther(Double.NaN, 0.0))
        assertFalse(PlaceRule.isFurther(null, 0.0))
        assertTrue(PlaceRule.isFurther(0.3, null))
    }

    @Test fun aFurtherPlaceThatIsTakenNeedsNoOffer() {
        assertNull(arrived(arrival(local = 0.38, arriving = there(0.8, 9))))
        assertNull(arrived(arrival(local = null, known = null, arriving = there(0.8, 9))))
    }

    // One side offline.

    @Test fun aLaterPlaceMadeOfflineKeepsTheFurtherOneThatArrives() {
        val offer = arrived(arrival(local = 0.3, known = there(0.1, 1), arriving = there(0.7, 5), waits = true))
        assertEquals(0.7, (offer as Further).fraction, 0.0)
    }

    @Test fun anOlderPlaceMadeOfflineLosesAndIsOffered() {
        // Its push was answered with the newer, lower place: nothing waits any more.
        val offer = arrived(arrival(local = 0.7, known = there(0.1, 1), arriving = there(0.3, 9)))
        assertEquals(0.7, (offer as Further).fraction, 0.0)
    }

    // Going back to re-read.

    @Test fun theDeviceThatWentBackIsOfferedNothing() {
        // The answer to its own earlier 80%, while its own 20% waits.
        assertNull(arrived(arrival(local = 0.2, known = null, arriving = here(0.8, 5), waits = true)))
        // The record is the one it had when it went back.
        assertNull(arrived(arrival(local = 0.2, known = there(0.8, 5), arriving = there(0.8, 5), waits = true)))
        assertNull(arrived(arrival(local = 0.2, known = here(0.8, 5), arriving = here(0.2, 7))))
    }

    @Test fun aStepBackMadeWhereTheFurtherPlaceWasMadeIsOfferedNowhere() {
        assertNull(arrived(arrival(local = 0.8, known = there(0.8, 5), arriving = there(0.2, 9))))
        // Two different devices, or a place this one had moved on from: one offer.
        assertEquals(0.8, (arrived(arrival(local = 0.8, known = there(0.8, 5, "dev_third"), arriving = there(0.2, 9))) as Further).fraction, 0.0)
        assertEquals(0.9, (arrived(arrival(local = 0.9, known = there(0.8, 5), arriving = there(0.2, 9))) as Further).fraction, 0.0)
    }

    @Test fun theFurthestPlaceIsKeptThroughSeveralStepsBack() {
        val first = arrived(arrival(local = 0.8, arriving = there(0.5, 9)))
        assertEquals(first, arrived(arrival(local = 0.5, known = there(0.5, 9), arriving = there(0.2, 12)), first))
        val further = arrived(arrival(local = 0.95, arriving = there(0.2, 12)), first)
        assertEquals(0.95, (further as Further).fraction, 0.0)
    }

    // Finishing a chapter.

    @Test fun aChapterFinishedElsewhereOffersTheNextOneAndNeverJumpsToItsEnd() {
        assertNull(PlaceRule.opensAt(opened = 0.44, latest = 1.0, hasMoved = false, finishedMeanwhile = true))
        val offer = arrived(arrival(local = 0.44, arriving = there(1.0, 9), readAfter = true, open = true, waits = true))
        assertEquals(Finished(NOW), offer)
        // It stays through the records that follow, and while the reader reads on here.
        assertEquals(offer, arrived(arrival(local = 0.5, arriving = there(1.0, 9), readBefore = true, readAfter = true, open = true), offer))
        assertEquals(offer, PlaceRule.moved(offer, 0.5, read = true, now = NOW))
        assertNull("Read to the end here", PlaceRule.moved(offer, 1.0, read = true, now = NOW))
        assertNull("Marked unread here", PlaceRule.moved(offer, 0.5, read = false, now = NOW))
        // Marked read there without a new place.
        assertEquals(offer, arrived(arrival(local = 0.44, arriving = null, readAfter = true, open = true)))
    }

    @Test fun aFinishedChapterOffersNoPlace() {
        val kept = Further(0.8, NOW)
        assertNull("Marked read here", PlaceRule.moved(kept, 0.4, read = true, now = NOW))
        assertNull("Finished elsewhere", arrived(arrival(local = 0.4, arriving = there(1.0, 9), readAfter = true), kept))
        assertNull("Being read again", arrived(arrival(local = 0.8, arriving = there(0.1, 9), readBefore = true, readAfter = true)))
        assertNull("Closed since", arrived(arrival(local = 0.4, arriving = there(1.0, 9), readBefore = true, readAfter = true), Finished(NOW)))
    }

    // App closed, or offline, before the offer is answered.

    @Test fun anOfferLastsUntilItIsAnsweredOrThirtyDaysOld() {
        val kept = Further(0.8, NOW)
        assertEquals(kept, PlaceRule.moved(kept, 0.44, read = false, now = NOW + PlaceRule.KEEP_MILLIS - 1))
        assertNull(PlaceRule.moved(kept, 0.44, read = false, now = NOW + PlaceRule.KEEP_MILLIS))
        assertNull(PlaceRule.arrived(kept, arrival(local = 0.44, arriving = null), NOW + PlaceRule.KEEP_MILLIS))
        // A record that says nothing of the place, such as an unread mark, leaves it.
        assertEquals(kept, arrived(arrival(local = 0.44, arriving = null), kept))
    }

    @Test fun readingUpToTheKeptPlaceAnswersTheOffer() {
        val kept = Further(0.8, NOW)
        assertEquals(kept, PlaceRule.moved(kept, 0.74, read = false, now = NOW))
        assertNull(PlaceRule.moved(kept, 0.76, read = false, now = NOW))
        assertNull(PlaceRule.moved(kept, 0.9, read = false, now = NOW))
        assertNull("Read up to there elsewhere", arrived(arrival(local = 0.44, known = there(0.44, 9), arriving = there(0.8, 12)), kept))
        assertNull(PlaceRule.moved(null, 0.9, read = false, now = NOW))
    }

    // Mark unread.

    @Test fun anUnreadMarkLeavesThePlaceAndNeedsNoOffer() {
        assertNull(arrived(arrival(local = 1.0, known = there(1.0, 5), arriving = there(1.0, 9), readBefore = true, readAfter = false)))
        // Marking unread from a third device or locally never offers a stale Finished or Further(1.0).
        assertNull(arrived(arrival(local = 1.0, known = here(1.0, 5), arriving = there(1.0, 9), readBefore = true, readAfter = false), Finished(NOW)))
        assertNull(arrived(arrival(local = 1.0, known = there(1.0, 5), arriving = here(1.0, 9), readBefore = true, readAfter = false), Finished(NOW)))
        assertNull(arrived(arrival(local = 1.0, known = there(1.0, 5, "dev_third"), arriving = there(1.0, 9), readBefore = true, readAfter = false)))
        assertNull(arrived(arrival(local = 1.0, known = here(1.0, 5), arriving = there(0.3, 9), readBefore = true, readAfter = false)))
        assertNull(arrived(arrival(local = 1.0, known = here(1.0, 5), arriving = there(0.3, 9), readBefore = false, readAfter = false)))
        assertNull(arrived(arrival(local = 0.4, known = here(0.4, 5), arriving = there(1.0, 9), waits = true, readBefore = false, readAfter = false)))
        assertNull(arrived(arrival(local = 0.4, known = here(0.4, 5), arriving = there(1.0, 9), open = true, readBefore = false, readAfter = false)))
        // A legacy kept Further(1.0) is never preserved.
        assertNull(arrived(arrival(local = 0.4, arriving = null, readBefore = false, readAfter = false), Further(1.0, NOW)))
        assertNull(PlaceRule.moved(Further(1.0, NOW), 0.4, read = false, now = NOW))
        // A genuine partial place below 1.0 is still protected when an unread 1.0 arrives from elsewhere.
        assertEquals(Further(0.6, NOW), arrived(arrival(local = 0.6, known = here(0.6, 5), arriving = there(1.0, 9), readBefore = false, readAfter = false)))
        assertEquals(Further(0.6, NOW), PlaceRule.moved(Further(0.6, NOW), 1.0, read = false, now = NOW))
    }

    // Incognito.

    @Test fun incognitoKeepsNothingNewAndForgetsNothingOld() {
        assertNull(arrived(arrival(local = 0.8, arriving = there(0.2, 9), incognito = true)))
        val kept = Further(0.8, NOW)
        assertEquals(kept, arrived(arrival(local = 0.1, arriving = there(0.9, 9), incognito = true), kept))
        assertEquals(0L, PlaceRule.openWait(canFetch = false, sinceLastFetch = null))
    }

    // Two devices with wrong clocks.

    @Test fun theOfferLooksAtPlacesAndNotAtStamps() {
        // The lower place won because its device's clock ran ahead. The further one is still offered.
        assertEquals(0.8, (arrived(arrival(local = 0.8, known = here(0.8, 500), arriving = there(0.2, 9_000_000))) as Further).fraction, 0.0)
        assertEquals(0.8, (arrived(arrival(local = 0.2, known = null, arriving = there(0.8, 1), waits = true)) as Further).fraction, 0.0)
    }

    private companion object {
        const val HERE = "dev_here"
        const val THERE = "dev_there"
        const val NOW = 1_000_000L
    }
}
