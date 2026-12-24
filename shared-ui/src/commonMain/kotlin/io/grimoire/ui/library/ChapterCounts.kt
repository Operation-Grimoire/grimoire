package io.grimoire.ui.library

/**
 * Per-novel chapter counts shown on library covers and rows. [lockedReadCount] is how many of the
 * locked chapters are read: those count as read chapters either way, as on the novel page.
 */
data class ChapterCounts(
    val total: Int,
    val readCount: Int,
    val downloadedCount: Int,
    val lockedCount: Int = 0,
    val lockedReadCount: Int = 0,
)

/** Denominator for read progress; unread locked chapters are left out unless [includeLocked]. */
fun ChapterCounts.effectiveTotal(includeLocked: Boolean): Int =
    if (includeLocked) total else (total - (lockedCount - lockedReadCount)).coerceAtLeast(0)

fun ChapterCounts.unreadCount(includeLocked: Boolean): Int =
    (effectiveTotal(includeLocked) - readCount).coerceAtLeast(0)
