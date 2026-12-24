package io.grimoire.app.util

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

@OptIn(ExperimentalCoroutinesApi::class)
class CurrentDayTest {
    private var zone = ZoneId.of("Europe/Berlin")

    /** What the clock says beyond the time that passed here, as after a sleep or a change by hand. */
    private var ahead = Duration.ZERO

    private fun TestScope.daysFrom(start: ZonedDateTime): List<LocalDate> {
        val days = ArrayList<LocalDate>()
        val first = start.toInstant()
        backgroundScope.launch {
            currentDay { first.plusMillis(currentTime).plus(ahead).atZone(zone) }.toList(days)
        }
        runCurrent()
        return days
    }

    @Test fun aDayBeginsAtMidnightAndIsGivenOnce() = runTest {
        val days = daysFrom(ZonedDateTime.of(2026, 12, 24, 23, 30, 15, 500_000_000, zone))
        val untilMidnight = Duration.ofMinutes(29).plusSeconds(44).plusMillis(500).toMillis()
        advanceTimeBy(untilMidnight)
        assertEquals(listOf(LocalDate.of(2026, 12, 24)), days)
        runCurrent()
        assertEquals(listOf(LocalDate.of(2026, 12, 24), LocalDate.of(2026, 12, 25)), days)
        advanceTimeBy(Duration.ofHours(24).toMillis() + 1)
        assertEquals(LocalDate.of(2026, 12, 26), days.last())
        assertEquals(3, days.size)
    }

    @Test fun aDayOfAnotherLengthEndsAtItsOwnMidnight() = runTest {
        // The clocks go back in the night of 25 October 2026: that day has 25 hours.
        val days = daysFrom(ZonedDateTime.of(2026, 10, 25, 0, 0, 0, 0, zone))
        advanceTimeBy(Duration.ofHours(25).toMillis())
        assertEquals(1, days.size)
        runCurrent()
        assertEquals(LocalDate.of(2026, 10, 26), days.last())
    }

    @Test fun aSleepOrAnotherClockOrTimeZoneIsNoticedWithinAMinute() = runTest {
        val days = daysFrom(ZonedDateTime.of(2026, 12, 24, 22, 0, 0, 0, zone))
        ahead = Duration.ofHours(9)
        advanceTimeBy(60_001)
        assertEquals(LocalDate.of(2026, 12, 25), days.last())
        ahead = Duration.ZERO
        advanceTimeBy(60_001)
        assertEquals(LocalDate.of(2026, 12, 24), days.last())
        zone = ZoneId.of("Asia/Tokyo")
        advanceTimeBy(60_001)
        assertEquals(LocalDate.of(2026, 12, 25), days.last())
    }
}
