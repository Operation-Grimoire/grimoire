package io.grimoire.app.ui.screen.updates

import io.grimoire.app.data.local.entity.LibraryUpdateEntity
import io.grimoire.app.ui.component.dayKey

/** New chapters from one novel found in a single library refresh. */
internal data class UpdateGroup(val entries: List<LibraryUpdateEntity>) {
    val first: LibraryUpdateEntity get() = entries.first()

    /** Stays the same while the log grows, so an open group stays open. */
    val key: String get() = "${first.novelId}-${first.foundAt}"
}

/**
 * Buckets log entries into day-grouped novel update groups. Each library refresh
 * inserts a novel's new chapters with the same timestamp, so (novelId, foundAt)
 * identifies one novel's findings from one sync; those groups are then grouped by
 * day. Returns day buckets in the entries' existing order (newest first).
 */
internal fun bucketDays(entries: List<LibraryUpdateEntity>): List<Pair<Long, List<UpdateGroup>>> =
    entries
        .groupBy { it.novelId to it.foundAt }
        .map { (_, found) -> UpdateGroup(found.sortedBy { it.chapterNumber }) }
        .groupBy { dayKey(it.first.foundAt) }
        .toList()
