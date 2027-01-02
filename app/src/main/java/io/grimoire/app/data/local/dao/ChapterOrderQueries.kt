package io.grimoire.app.data.local.dao

import io.grimoire.reading.sync.SyncSql

/**
 * A zero fraction can also mean a modern move to the first paragraph. Only an item with
 * no text anchor needs the old reader's rules. Opening registers a session with "anchor":null
 * and preserves any prior anchor, even one for different text. encodeReadingCheckpoint writes
 * compact JSON. Match its literal null field without requiring SQLite's JSON extension.
 * CASE avoids a checkpoint lookup for untouched chapters and nonzero progress.
 */
internal const val OLD_READING_PLACE = """
    CASE WHEN c.readProgress = 0 AND (c.readAnchorItemIndex != 0 OR c.readAnchorItemOffset != 0)
    THEN NOT EXISTS (SELECT 1 FROM reading_checkpoints p WHERE p.chapterId = c.id
        AND instr(p.state, '"anchor":null') = 0)
    ELSE 0 END
"""

internal const val OLD_PLACE_IDS = "SELECT c.id FROM chapters c WHERE c.novelId = :novelId AND $OLD_READING_PLACE"

internal fun SyncSql.oldPlaceIds(novelId: Long): Set<Long> =
    query(OLD_PLACE_IDS.replace(":novelId", "?"), listOf(novelId)) { it.long(0)!! }.toHashSet()

// Some sources omit chapter numbers. Ties must not follow an index containing
// mutable read/download state, otherwise a state update changes reading order.
internal const val CHAPTERS_IN_READING_ORDER_QUERY =
    "SELECT * FROM chapters WHERE novelId = :novelId ORDER BY chapterNumber ASC, id ASC"

/**
 * Chapters of a source EPUB that the file here does not have. Their rows keep a mark and a place, and no
 * list, count or "next chapter" has them.
 */
internal const val UNLISTED_CHAPTERS = "SELECT chapterId FROM source_chapter_identities WHERE listed = 0"

/** Chapters with something of the reader on them. */
internal const val CHAPTERS_WITH_READING_QUERY = """
    SELECT c.id FROM chapters c WHERE c.novelId = :novelId AND (
        c.read = 1 OR c.firstReadAt IS NOT NULL OR c.readProgress > 0 OR c.readAnchorItemIndex != 0 OR c.readAnchorItemOffset != 0
        OR c.id IN (SELECT chapterId FROM reading_checkpoints) OR c.id IN (SELECT chapterId FROM kept_places)
        OR c.id IN (SELECT chapterId FROM read_requests)
        OR EXISTS (SELECT 1 FROM reading_history h WHERE h.novelId = c.novelId AND h.chapterUrl = c.url))
"""

internal const val CHAPTER_METADATA_IN_READING_ORDER_QUERY =
    "SELECT id, novelId, url, name, uploadDate, chapterNumber, translator, read, " +
        "readProgress, readAnchorItemIndex, readAnchorItemOffset, downloadStatus, queueOrder, " +
        "firstReadAt, wordCount, locked FROM chapters WHERE novelId = :novelId AND id NOT IN ($UNLISTED_CHAPTERS) ORDER BY chapterNumber ASC, id ASC"
