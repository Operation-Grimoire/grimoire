package io.grimoire.app.ui.screen.history

import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import io.grimoire.app.ui.component.dayKey

/** Groups already-sorted (newest-first) entries into day buckets, preserving order. */
internal fun <T> bucketByDay(items: List<T>, timestamp: (T) -> Long): List<Pair<Long, List<T>>> =
    items.groupBy { dayKey(timestamp(it)) }.toList()

/** Chapters of one novel read in a row on one day, newest first. */
internal data class ReadingGroup(val entries: List<ReadingHistoryEntity>) {
    val first: ReadingHistoryEntity get() = entries.first()

    /** From the oldest entry: reading on adds newer ones, and an open group must stay open. */
    val key: String get() = "${dayKey(first.openedAt)}-${entries.last().id}"
}

/**
 * Folds a day's reading entries (newest-first) into runs of the same novel: each maximal
 * stretch of adjacent rows sharing (sourcePackage, novelUrl) becomes one group. A novel read
 * straight through is one group; switching novels and returning starts a fresh one.
 */
internal fun groupConsecutiveByNovel(entries: List<ReadingHistoryEntity>): List<ReadingGroup> {
    val groups = mutableListOf<MutableList<ReadingHistoryEntity>>()
    for (entry in entries) {
        val last = groups.lastOrNull()
        if (last != null && last[0].sourcePackage == entry.sourcePackage && last[0].novelUrl == entry.novelUrl) {
            last.add(entry)
        } else {
            groups.add(mutableListOf(entry))
        }
    }
    return groups.map(::ReadingGroup)
}
