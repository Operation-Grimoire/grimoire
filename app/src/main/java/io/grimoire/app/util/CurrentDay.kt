package io.grimoire.app.util

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import java.time.Duration
import java.time.LocalDate
import java.time.ZonedDateTime

private const val LONGEST_WAIT_MS = 60_000L

/**
 * The day it is, and each new one when it begins. A page that says "today" or counts from it takes
 * the day from here, so it moves on when it stays open past midnight.
 *
 * The clock is read at least once a minute: a wait for midnight stands still while the device
 * sleeps, and does not follow a clock or time zone that is changed.
 */
internal fun currentDay(now: () -> ZonedDateTime = ZonedDateTime::now): Flow<LocalDate> = flow {
    while (true) {
        val time = now()
        val today = time.toLocalDate()
        emit(today)
        val untilMidnight = Duration.between(time, today.plusDays(1).atStartOfDay(time.zone)).toMillis()
        delay(untilMidnight.coerceIn(1, LONGEST_WAIT_MS))
    }
}.distinctUntilChanged()
