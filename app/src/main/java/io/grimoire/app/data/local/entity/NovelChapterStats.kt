package io.grimoire.app.data.local.entity

data class NovelChapterStats(
    val novelId: Long,
    val total: Int,
    val readCount: Int,
    val downloadedCount: Int,
    val lockedCount: Int = 0,
    val lockedReadCount: Int = 0,
)

/**
 * Chapter count used as the denominator for read-progress UIs. When the user has set
 * `LibraryPreferences.includeLockedInTotals = false`, locked (paid / unavailable) chapters
 * are subtracted so the % reflects only chapters they can actually read. A locked chapter that
 * was read counts on both sides, or it would hide an unread one.
 */
fun NovelChapterStats.effectiveTotal(includeLocked: Boolean): Int =
    if (includeLocked) total else (total - (lockedCount - lockedReadCount)).coerceAtLeast(0)

fun NovelChapterStats.readPercent(includeLocked: Boolean): Int {
    val denom = effectiveTotal(includeLocked)
    return if (denom > 0) (readCount * 100 / denom).coerceIn(0, 100) else 0
}

/** Portable counts for the shared library badges. */
fun NovelChapterStats.counts(): io.grimoire.ui.library.ChapterCounts =
    io.grimoire.ui.library.ChapterCounts(total, readCount, downloadedCount, lockedCount, lockedReadCount)
