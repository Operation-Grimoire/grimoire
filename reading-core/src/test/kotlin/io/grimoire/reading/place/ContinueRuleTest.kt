package io.grimoire.reading.place

import org.junit.Assert.assertEquals
import org.junit.Test

/** The Continue rule as a table. Every app shows the same chapter for the same row. */
class ContinueRuleTest {
    private val unread = ContinueChapter(read = false)
    private val locked = ContinueChapter(read = false, locked = true)
    private fun read(progress: Double = 1.0, at: Long? = 10_000) = ContinueChapter(true, progress = progress, firstReadAt = at)
    private fun started(progress: Double) = ContinueChapter(false, progress = progress)

    private fun check(what: String, expected: Int?, lastOpened: Int?, openedAt: Long?, vararg chapters: ContinueChapter) =
        assertEquals(what, expected, ContinueRule.select(chapters.toList(), lastOpened, openedAt))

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
}
