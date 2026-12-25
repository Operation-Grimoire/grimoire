package io.grimoire.app.data.reading

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.time.temporal.WeekFields
import java.util.Locale

/** The calendar weeks that "this week" on More and the weekly chart in Statistics count by. */
class ReadingWeeks(
    private val today: LocalDate,
    private val zone: ZoneId = ZoneId.systemDefault(),
    firstDay: DayOfWeek = WeekFields.of(Locale.getDefault()).firstDayOfWeek,
) {
    private val thisWeek: LocalDate = today.with(TemporalAdjusters.previousOrSame(firstDay))

    /** When the oldest of the last [weeks] weeks began. 1 is this week. */
    fun start(weeks: Int): Long =
        thisWeek.minusWeeks(weeks - 1L).atStartOfDay(zone).toInstant().toEpochMilli()

    /** How many of [times] fall in each of the last [weeks] weeks, oldest first and this week last. */
    fun count(times: List<Long>, weeks: Int): List<Int> {
        val counts = IntArray(weeks)
        val first = thisWeek.minusWeeks(weeks - 1L)
        for (time in times) {
            val day = Instant.ofEpochMilli(time).atZone(zone).toLocalDate()
            if (day < first || day > today) continue
            counts[ChronoUnit.WEEKS.between(first, day).toInt()]++
        }
        return counts.toList()
    }
}

/**
 * Earliest chapter completion time included in weekly statistics: [periodStart], or right after
 * [clearedAt] when reading history was cleared more recently so pre-clear reads stay excluded.
 */
internal fun readTimesSince(periodStart: Long, clearedAt: Long): Long =
    if (clearedAt > 0L) maxOf(periodStart, clearedAt + 1L) else periodStart
