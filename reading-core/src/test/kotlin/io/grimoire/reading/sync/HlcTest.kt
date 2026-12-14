package io.grimoire.reading.sync

import org.junit.Assert.*
import org.junit.Test

class HlcTest {
    @Test fun ordersByTimeThenCounterThenDevice() {
        val stamp = Hlc(1, 0, "dev_b")
        assertTrue(Hlc(2, 0, "dev_a") > stamp)
        assertTrue(Hlc(1, 1, "dev_a") > stamp)
        assertTrue(Hlc(1, 0, "dev_c") > stamp)
        assertEquals(0, stamp.compareTo(stamp.copy()))
    }

    @Test fun theNextStampIsNewerWhateverTheDevice() {
        val stamp = Hlc(5, 3, "dev_z")
        assertEquals(Hlc(5, 4, "dev_a"), stamp.after("dev_a"))
        assertTrue(stamp.after("dev_a") > stamp)
        val full = Hlc(5, Hlc.MAX_COUNTER, "dev_z")
        assertEquals(Hlc(6, 0, "dev_a"), full.after("dev_a"))
    }

    @Test fun aNewStampFollowsTheClockButStaysAboveWhatWasSeen() {
        assertEquals(Hlc(100, 0, "dev_a"), Hlc.stamp(100, "dev_a", null, Hlc(99, 7, "dev_b")))
        assertEquals(Hlc(100, 8, "dev_a"), Hlc.stamp(100, "dev_a", Hlc(100, 7, "dev_b"), Hlc(50, 9, "dev_a")))
        assertEquals(Hlc(300, 1, "dev_a"), Hlc.stamp(100, "dev_a", Hlc(300, 0, "dev_b"), null))
        // The same instant on the same device still gives a newer stamp.
        assertEquals(Hlc(100, 1, "dev_a"), Hlc.stamp(100, "dev_a", Hlc(100, 0, "dev_a")))
        assertEquals(Hlc(0, 0, "dev_a"), Hlc.stamp(-5, "dev_a"))
    }

    @Test fun rejectsStampsTheServiceWouldNotRead() {
        for (invalid in listOf({ Hlc(-1, 0, "d") }, { Hlc(0, -1, "d") }, { Hlc(0, Hlc.MAX_COUNTER + 1, "d") })) {
            try { invalid(); fail("Invalid stamp accepted") } catch (_: IllegalArgumentException) { }
        }
    }
}
