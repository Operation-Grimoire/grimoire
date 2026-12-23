package io.grimoire.app.data.local.dao

/** Unread chapters found after a time, each counted once however often an update recorded it. */
internal const val NEW_CHAPTER_COUNT_QUERY = """
    SELECT COUNT(DISTINCT ch.id) FROM library_updates lu
    INNER JOIN novels n ON n.id = lu.novelId
    INNER JOIN chapters ch ON ch.novelId = lu.novelId AND ch.url = lu.chapterUrl
    LEFT JOIN categories c ON c.id = n.categoryId
    WHERE (:excludeHidden = 0 OR IFNULL(c.isHidden, 0) = 0)
      AND ch.read = 0 AND lu.foundAt > :foundAfter
"""

/** [NEW_CHAPTER_COUNT_QUERY] for novels with notifications on. */
internal const val SUBSCRIBED_NEW_CHAPTER_COUNT_QUERY = NEW_CHAPTER_COUNT_QUERY + """
      AND (n.notifyOnNewChapters = 1 OR n.notifyOnNewLockedChapters = 1)
"""
