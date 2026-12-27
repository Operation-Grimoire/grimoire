package io.grimoire.reading.storage

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingPeriodTest {
    @Test fun privateAndStaleInputCannotBeSavedByALaterCallback() {
        val before = ReadingPeriod(incognito = false)
        val private = ReadingPeriod(incognito = true)
        val after = ReadingPeriod(incognito = false)
        assertTrue(before.canRecordIn(before))
        assertFalse(before.canRecordIn(private))
        assertFalse(private.canRecordIn(private))
        assertFalse(private.canRecordIn(after))
        assertFalse(before.canRecordIn(after))
        assertTrue(after.canRecordIn(after))
    }
}
