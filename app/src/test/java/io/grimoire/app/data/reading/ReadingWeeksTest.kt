package io.grimoire.app.data.reading

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class ReadingWeeksTest {
    private val zone = ZoneId.of("Europe/Berlin")

    /** A Wednesday. */
    private val today = LocalDate.of(2026, 4, 1)
    private val weeks = ReadingWeeks(today, zone, DayOfWeek.MONDAY)

    private fun at(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()

    @Test fun aWeekStartsOnItsFirstDayAtMidnight() {
        assertEquals(at("2026-03-30T00:00:00"), weeks.start(1))
        // The clocks changed on 29 March, so this week is an hour short.
        assertEquals(at("2026-03-23T00:00:00"), weeks.start(2))
        assertEquals(at("2026-03-29T00:00:00"), ReadingWeeks(today, zone, DayOfWeek.SUNDAY).start(1))
    }

    @Test fun countsRunFromTheOldestWeekToThisOne() {
        val times = listOf(
            at("2026-03-15T23:59:59"), // a week too old
            at("2026-03-16T00:00:00"),
            at("2026-03-29T23:59:59"),
            at("2026-03-30T00:00:00"), at("2026-04-01T23:00:00"),
            at("2026-04-02T00:00:00"), // tomorrow, from a clock that was wrong
        )
        assertEquals(listOf(1, 1, 2), weeks.count(times, 3))
        assertEquals(listOf(2), weeks.count(times, 1))
        assertEquals(listOf(0, 0), weeks.count(emptyList(), 2))
    }
}
