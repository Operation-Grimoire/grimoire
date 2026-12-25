package io.grimoire.app.ui.screen.reader

import android.os.SystemClock
import io.grimoire.reading.anchor.ReadingProjection

/**
 * How long a chapter that fits on one screen was wholly on it. Nothing can be scrolled there, so it is read once
 * it was really shown and the reader leaves it.
 */
internal class ShownWhole(private val now: () -> Long = SystemClock::elapsedRealtime) {
    private var page: ReadingProjection? = null
    private var since: Long? = null
    private var shownMillis = 0L
    private var answered = false

    /** [whole] is false as well while the app is not in front. */
    fun update(projection: ReadingProjection, whole: Boolean) {
        if (page !== projection) {
            page = projection
            since = null
            shownMillis = 0
            answered = false
        }
        since?.let { shownMillis += now() - it }
        since = if (whole) now() else null
    }

    /** The reader marked the chapter by hand, and leaving it does not change that. */
    fun answer() { answered = true }

    fun counts(projection: ReadingProjection): Boolean =
        page === projection && !answered && shownMillis + (since?.let { now() - it } ?: 0) >= SHOWN_MILLIS

    private companion object {
        /** Paging past a chapter is quicker than this. */
        const val SHOWN_MILLIS = 3_000L
    }
}
