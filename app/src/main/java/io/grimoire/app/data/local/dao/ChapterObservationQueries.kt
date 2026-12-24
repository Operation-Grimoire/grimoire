package io.grimoire.app.data.local.dao

internal const val NOVEL_CHAPTER_STATS_QUERY = """
    SELECT novelId, COUNT(*) AS total, SUM(read) AS readCount,
           SUM(CASE WHEN downloadStatus IN (3, 5, 6, 7) THEN 1 ELSE 0 END) AS downloadedCount,
           SUM(CASE WHEN locked = 1 THEN 1 ELSE 0 END) AS lockedCount
    FROM chapters WHERE novelId = :novelId GROUP BY novelId
"""

/** Also counts saved chapters: the caller names the statuses. */
internal const val DOWNLOAD_COUNT_QUERY = """
    SELECT COUNT(*) FROM chapters ch
    INNER JOIN novels n ON n.id = ch.novelId
    LEFT JOIN categories c ON c.id = n.categoryId
    WHERE ch.downloadStatus IN (:statuses)
      AND (:excludeHidden = 0 OR IFNULL(c.isHidden, 0) = 0)
"""

/**
 * When each chapter was first finished, for counts by week. Finishing a chapter in Incognito
 * marks it read like any other, so only chapters that also are in History count: Incognito
 * writes nothing there. Marking chapters read without opening them doesn't count either.
 */
internal const val CHAPTER_READ_TIMES_QUERY = """
    SELECT ch.firstReadAt FROM chapters ch
    INNER JOIN novels n ON n.id = ch.novelId
    LEFT JOIN categories c ON c.id = n.categoryId
    WHERE ch.firstReadAt >= :since
      AND (:excludeHidden = 0 OR IFNULL(c.isHidden, 0) = 0)
      AND EXISTS (SELECT 1 FROM reading_history h WHERE h.novelUrl = n.url AND h.chapterUrl = ch.url)
"""

/** History names its novel by id when it knows it, so a hidden novel is also looked up by address. */
internal const val LAST_OPENED_QUERY = """
    SELECT MAX(h.openedAt) FROM reading_history h
    WHERE :excludeHidden = 0 OR NOT EXISTS (
        SELECT 1 FROM novels n INNER JOIN categories c ON c.id = n.categoryId
        WHERE c.isHidden = 1 AND (n.id = h.novelId OR n.url = h.novelUrl)
    )
"""
