package io.grimoire.reading.place

import io.grimoire.reading.sync.Hlc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The Continue rule as a table. Every app shows the same chapter for the same row. */
class ContinueRuleTest {
    private val unread = ContinueChapter(read = false)
    private val locked = ContinueChapter(read = false, locked = true)
    private fun read(progress: Double = 1.0, at: Long? = 10_000) = ContinueChapter(true, progress = progress, firstReadAt = at)
    private fun started(progress: Double) = ContinueChapter(false, progress = progress)

    private fun check(what: String, expected: Int?, lastOpened: Int?, openedAt: Long?, vararg chapters: ContinueChapter) =
        assertEquals(what, expected, ContinueRule.select(chapters.toList(), lastOpened, openedAt))

    @Test fun onlyANewerUnreadMarkCanResetABookWithNoEffectiveProgress() {
        val fresh = List(500) { unread }
        assertEquals(499, ContinueRule.select(fresh, 499, 1000))
        assertEquals(499, ContinueRule.select(fresh, 499, 1000, 1000))
        assertEquals(499, ContinueRule.select(fresh, 499, 1002, 1001))
        assertEquals(499, ContinueRule.select(fresh, 499, null, 1001))
        assertEquals(0, ContinueRule.select(fresh, 499, 1000, 1001))
        assertEquals(1, ContinueRule.select(listOf(locked, started(1.0), unread), 2, 1000, 1001))
        assertEquals(2, ContinueRule.select(listOf(unread, started(0.1), unread), 2, 1000, 1001))
        assertEquals(2, ContinueRule.select(listOf(unread, read(), unread), 2, 1000, 1001))
        assertNull(ContinueRule.select(emptyList(), 2, 1000, 1001))
    }

    @Test fun theChapterOpenedLastGoesOnUntilItIsRead() {
        check("not finished", 2, 2, 20_000, read(), read(), started(0.65), unread)
        check("opened and not moved in", 2, 2, 20_000, read(), read(), unread, unread)
        check("an earlier one was skipped", 2, 2, 20_000, unread, read(), started(0.65), unread)
        check("gone back to an earlier one", 0, 0, 20_000, started(0.2), read(), unread)
    }

    @Test fun aFinishedChapterLeadsToTheNextUnreadOne() {
        check("V finished, VI unread", 5, 4, 9_000, read(), read(), read(), read(), read(), unread, unread)
        check("marked read part way", 3, 2, 10_500, read(), read(), read(0.6), unread)
        check("finished by a device that opened it earlier", 3, 2, 9_000, read(), read(), read(0.6), unread)
        check("the next one is read too", 3, 1, 9_000, read(), read(), read(), unread)
        check("not back to one that was skipped", 3, 2, 9_000, unread, read(), read(), unread)
        check("only a skipped one is left", 0, 2, 9_000, unread, read(), read())
        check("read, with no time of it", 1, 0, 90_000, read(0.4, at = null), unread)
    }

    @Test fun aChapterThatIsReadAgainGoesOn() {
        check("opened after it was finished, partly read", 1, 1, 50_000, read(), read(0.45), unread)
        check("a second after counts", 1, 1, 11_000, read(), read(0.45), unread)
        check("less than a second does not", 2, 1, 10_999, read(), read(0.45), unread)
        check("at its end it is finished again", 2, 1, 50_000, read(), read(1.0), unread)
        check("not started again", 2, 1, 50_000, read(), read(0.0), unread)
        check("opened at a time nobody knows", 2, 1, null, read(), read(0.45), unread)
    }

    @Test fun lockedChaptersArePassedOver() {
        check("the next one is locked", 3, 1, 9_000, read(), read(), locked, unread)
        check("the one opened last is locked now", 1, 2, 9_000, read(), unread, locked)
        check("only locked ones are left", 1, 1, 9_000, read(), read(), locked)
        check("all are locked", 1, null, null, locked, locked)
    }

    @Test fun withoutAChapterOpenedLastTheFirstUnreadOneIsNext() {
        check("never opened", 0, null, null, unread, unread)
        check("some are read", 1, null, null, read(), unread, unread)
        check("it is gone from the list", 1, -1, 9_000, read(), unread)
        check("out of the list", 1, 7, 9_000, read(), unread)
        check("everything is read", 2, 2, 9_000, read(), read(), read())
        check("no chapters", null, null, null)
    }

    @Test fun resumeRuleResolvesTwoDevicesReadingApartWhileKeepingTrueRereads() {
        val older = Hlc(100_000, 0, "dev_phone")
        val newer = Hlc(200_000, 0, "dev_desktop")

        // Case 1: mine (ch 8) is newer, not known read when opened, arrived read from phone, phone is further (ch 11) -> TAKE_ARRIVING.
        assertEquals(
            ResumeDecision.TAKE_ARRIVING,
            ResumeRule.resolve(
                ResumeConflict(
                    waitingChapterId = "ch8", waitingStamp = newer, waitingOrder = 7,
                    waitingKnownRead = false, waitingArrivedRead = true,
                    arrivingChapterId = "ch11", arrivingStamp = older, arrivingOrder = 10,
                    arrivingFinishWaitingHere = false,
                ),
            ),
        )

        // True reread: mine (ch 8) WAS already known read when opened -> NEWEST_WINS.
        assertEquals(
            ResumeDecision.NEWEST_WINS,
            ResumeRule.resolve(
                ResumeConflict(
                    waitingChapterId = "ch8", waitingStamp = newer, waitingOrder = 7,
                    waitingKnownRead = true, waitingArrivedRead = true,
                    arrivingChapterId = "ch11", arrivingStamp = older, arrivingOrder = 10,
                    arrivingFinishWaitingHere = false,
                ),
            ),
        )

        // Case 2: theirs (ch 8) is newer, mine (ch 11) is further, ch 8 finish still waits here -> KEEP_WAITING_FRESH.
        assertEquals(
            ResumeDecision.KEEP_WAITING_FRESH,
            ResumeRule.resolve(
                ResumeConflict(
                    waitingChapterId = "ch11", waitingStamp = older, waitingOrder = 10,
                    waitingKnownRead = false, waitingArrivedRead = false,
                    arrivingChapterId = "ch8", arrivingStamp = newer, arrivingOrder = 7,
                    arrivingFinishWaitingHere = true,
                ),
            ),
        )

        // Case 2 guard: if their chapter's finish is NOT waiting here (they already knew it was read), it's a true reread -> NEWEST_WINS.
        assertEquals(
            ResumeDecision.NEWEST_WINS,
            ResumeRule.resolve(
                ResumeConflict(
                    waitingChapterId = "ch11", waitingStamp = older, waitingOrder = 10,
                    waitingKnownRead = false, waitingArrivedRead = false,
                    arrivingChapterId = "ch8", arrivingStamp = newer, arrivingOrder = 7,
                    arrivingFinishWaitingHere = false,
                ),
            ),
        )

        // Unknown chapter order or older not further on -> NEWEST_WINS.
        assertEquals(
            ResumeDecision.NEWEST_WINS,
            ResumeRule.resolve(
                ResumeConflict(
                    waitingChapterId = "ch8", waitingStamp = newer, waitingOrder = null,
                    waitingKnownRead = false, waitingArrivedRead = true,
                    arrivingChapterId = "ch11", arrivingStamp = older, arrivingOrder = 10,
                    arrivingFinishWaitingHere = false,
                ),
            ),
        )
        assertEquals(
            ResumeDecision.NEWEST_WINS,
            ResumeRule.resolve(
                ResumeConflict(
                    waitingChapterId = "ch11", waitingStamp = newer, waitingOrder = 10,
                    waitingKnownRead = false, waitingArrivedRead = true,
                    arrivingChapterId = "ch8", arrivingStamp = older, arrivingOrder = 7,
                    arrivingFinishWaitingHere = false,
                ),
            ),
        )

        // Same chapter finished elsewhere without opening a further one -> drop newer unseen open so it doesn't look like a reread.
        assertEquals(
            ResumeDecision.TAKE_ARRIVING,
            ResumeRule.resolve(
                ResumeConflict(
                    waitingChapterId = "ch8", waitingStamp = newer, waitingOrder = 7,
                    waitingKnownRead = false, waitingArrivedRead = true,
                    arrivingChapterId = "ch8", arrivingStamp = older, arrivingOrder = 7,
                    arrivingFinishWaitingHere = false,
                ),
            ),
        )

        // Chapter finished elsewhere with no remote resume at all -> drop unseen open.
        assertEquals(
            ResumeDecision.TAKE_ARRIVING,
            ResumeRule.resolve(
                ResumeConflict(
                    waitingChapterId = "ch8", waitingStamp = newer, waitingOrder = 7,
                    waitingKnownRead = false, waitingArrivedRead = true,
                    arrivingChapterId = null, arrivingStamp = null, arrivingOrder = null,
                    arrivingFinishWaitingHere = false,
                ),
            ),
        )
    }

    @Test fun afterFinishedElsewhereJumpsToFurtherUnreadResumeThenNextUnreadThenPlainNext() {
        val chapters = listOf(
            ContinueChapter(read = true),  // 0 (current)
            ContinueChapter(read = true),  // 1
            ContinueChapter(read = true),  // 2
            ContinueChapter(read = false), // 3 (first unread after 0)
            ContinueChapter(read = false), // 4 (other device is here)
            ContinueChapter(read = false, locked = true), // 5
        )
        // Newest resume is after current and unread -> jump straight there.
        assertEquals(4, ContinueRule.afterFinishedElsewhere(chapters, current = 0, resume = 4))
        // Resume is already read or not after current -> next unread after current.
        assertEquals(3, ContinueRule.afterFinishedElsewhere(chapters, current = 0, resume = 2))
        assertEquals(3, ContinueRule.afterFinishedElsewhere(chapters, current = 0, resume = 0))
        assertEquals(3, ContinueRule.afterFinishedElsewhere(chapters, current = 0, resume = null))
        // Resume is locked -> next unread unlocked after current.
        assertEquals(3, ContinueRule.afterFinishedElsewhere(chapters, current = 0, resume = 5))
        // Immediate next is unread and resume is null -> immediate next (index 1).
        val immediateUnread = listOf(ContinueChapter(read = true), ContinueChapter(read = false), ContinueChapter(read = false))
        assertEquals(1, ContinueRule.afterFinishedElsewhere(immediateUnread, current = 0, resume = null))
        assertEquals(1, ContinueRule.afterFinishedElsewhere(immediateUnread, current = 0, resume = 1))
        // All remaining chapters are read -> plain next chapter (current + 1).
        val allRead = listOf(ContinueChapter(read = true), ContinueChapter(read = true), ContinueChapter(read = true))
        assertEquals(1, ContinueRule.afterFinishedElsewhere(allRead, current = 0, resume = 2))
        // Last chapter -> null.
        assertNull(ContinueRule.afterFinishedElsewhere(allRead, current = 2, resume = null))
    }
}
