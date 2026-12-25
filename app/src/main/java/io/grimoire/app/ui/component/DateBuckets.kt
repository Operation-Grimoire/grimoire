package io.grimoire.app.ui.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.grimoire.app.R
import io.grimoire.app.util.currentDay
import java.text.DateFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.Locale

/** How a heading names a day. */
internal enum class DayName {
    TODAY,
    YESTERDAY,

    /** The rest of the past week, in which no weekday comes twice. */
    WEEKDAY,

    /** This year, so the year goes without saying. */
    DATE,
    DATE_WITH_YEAR,
}

internal fun dayName(day: LocalDate, today: LocalDate): DayName = when (ChronoUnit.DAYS.between(day, today)) {
    0L -> DayName.TODAY
    1L -> DayName.YESTERDAY
    in 2L..6L -> DayName.WEEKDAY
    else -> if (day.year == today.year) DayName.DATE else DayName.DATE_WITH_YEAR
}

/** The current day, for [dayLabel]. It moves on at midnight. */
@Composable
internal fun rememberToday(): LocalDate {
    val today by remember { currentDay() }.collectAsStateWithLifecycle(remember { LocalDate.now() })
    return today
}

/** "Today", "Yesterday", "Monday", "Dec 19" or "Dec 19, 2025". */
@Composable
internal fun dayLabel(day: LocalDate, today: LocalDate): String {
    val locale = LocalConfiguration.current.locales[0]
    return when (dayName(day, today)) {
        DayName.TODAY -> stringResource(R.string.common_today)
        DayName.YESTERDAY -> stringResource(R.string.common_yesterday)
        DayName.WEEKDAY -> remember(day, locale) { formatWeekday(day, locale) }
        DayName.DATE -> remember(day, locale) { formatDay(day, "MMMd", locale) }
        DayName.DATE_WITH_YEAR -> remember(day, locale) { formatDay(day, "yMMMd", locale) }
    }
}

/**
 * Uses `EEEE` directly (not standalone `cccc`) so Android 8 (API 26) `java.time` never falls back
 * to a numeric day-of-week. Some languages write a weekday small, so it starts with a capital.
 */
internal fun formatWeekday(day: LocalDate, locale: Locale): String =
    DateTimeFormatter.ofPattern("EEEE", locale)
        .format(day)
        .replaceFirstChar { it.titlecase(locale) }

/** Some languages write a month small, but this one begins a heading. */
private fun formatDay(day: LocalDate, skeleton: String, locale: Locale): String =
    DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(locale, skeleton), locale)
        .format(day)
        .replaceFirstChar { it.titlecase(locale) }

/** Short clock time, e.g. "6:41 PM". */
internal fun timeLabel(timestamp: Long): String =
    DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(timestamp))
