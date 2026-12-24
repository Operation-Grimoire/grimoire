package io.grimoire.app.ui.component

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

class DayNameTest {
    private val today = LocalDate.of(2026, 12, 24)
    private fun ago(days: Long, today: LocalDate = this.today) = dayName(today.minusDays(days), today)

    @Test
    fun `the past week goes by weekday and what is older by date`() {
        assertEquals(DayName.TODAY, ago(0))
        assertEquals(DayName.YESTERDAY, ago(1))
        assertEquals(DayName.WEEKDAY, ago(2))
        assertEquals(DayName.WEEKDAY, ago(6))
        // The same weekday as today, which could be taken for today.
        assertEquals(DayName.DATE, ago(7))
    }

    @Test
    fun `only another year is named`() {
        assertEquals(DayName.DATE, dayName(LocalDate.of(2026, 1, 1), today))
        assertEquals(DayName.DATE_WITH_YEAR, dayName(LocalDate.of(2025, 12, 31), today))
    }

    @Test
    fun `days around new year keep their short names`() {
        val newYear = LocalDate.of(2027, 1, 1)
        assertEquals(DayName.YESTERDAY, ago(1, newYear))
        assertEquals(DayName.WEEKDAY, ago(5, newYear))
        assertEquals(DayName.DATE_WITH_YEAR, ago(7, newYear))
    }

    @Test
    fun `a day to come, from a clock that was changed, is a date`() {
        assertEquals(DayName.DATE, ago(-1))
    }
}
