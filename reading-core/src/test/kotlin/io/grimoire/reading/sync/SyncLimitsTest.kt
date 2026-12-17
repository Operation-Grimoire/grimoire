package io.grimoire.reading.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SyncLimitsTest {
    /** One character to the service, two `Char`s here. */
    private val wide = "𝔊"

    @Test fun textIsCutToWhatTheServiceTakes() {
        assertNull(SyncLimits.text(null))
        assertNull(SyncLimits.text(""))
        assertEquals(" ", SyncLimits.text(" "))
        assertEquals("Title", SyncLimits.text("Title"))
        assertEquals("a".repeat(500), SyncLimits.text("a".repeat(500)))
        assertEquals("a".repeat(500), SyncLimits.text("a".repeat(501)))
        // Counted as the service counts, and never cut inside a character.
        assertEquals(wide.repeat(500), SyncLimits.text(wide.repeat(500)))
        assertEquals(wide.repeat(500), SyncLimits.text(wide.repeat(501)))
        assertEquals("a" + wide.repeat(499), SyncLimits.text("a" + wide.repeat(500)))
        // More than 500 `Char`s, and fewer than 500 characters.
        assertEquals(wide.repeat(300), SyncLimits.text(wide.repeat(300)))
    }

    @Test fun aChapterTitleIsTrimmedAndCutAndNeverBlank() {
        for (blank in listOf(null, "", " ", "\t\n\u3000")) assertNull(SyncLimits.chapterTitle(blank))
        assertEquals("Chapter 1", SyncLimits.chapterTitle("  Chapter 1\n"))
        assertEquals("a".repeat(500), SyncLimits.chapterTitle(" " + "a".repeat(500) + " "))
        assertEquals("a".repeat(500), SyncLimits.chapterTitle("a".repeat(501)))
        assertEquals(wide.repeat(500), SyncLimits.chapterTitle(wide.repeat(501)))
        // A cut that ends in a space leaves none.
        assertEquals("a".repeat(499), SyncLimits.chapterTitle("a".repeat(499) + " b"))
    }

    @Test fun aChapterNumberOutsideTheRangeIsNone() {
        for (none in listOf(null, -1.0, -0.5, 1_000_000_000.5, 1e300, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertNull("$none", SyncLimits.chapterNumber(none))
        }
        for (number in listOf(0.0, 12.5, 42.0, 1_000_000_000.0)) assertEquals(number, SyncLimits.chapterNumber(number)!!, 0.0)
        assertEquals("0.0", SyncLimits.chapterNumber(-0.0).toString())
    }

    @Test fun anAddressIsTakenWholeOrNotAtAll() {
        assertNull(SyncLimits.url(null))
        assertNull(SyncLimits.url(""))
        assertEquals("/n/1", SyncLimits.url("/n/1"))
        assertEquals("a".repeat(2048), SyncLimits.url("a".repeat(2048)))
        assertNull(SyncLimits.url("a".repeat(2049)))
        assertEquals(wide.repeat(2048), SyncLimits.url(wide.repeat(2048)))
        assertNull(SyncLimits.url(wide.repeat(2049)))
    }
}
