package io.grimoire.app.data.local.dao

/**
 * Look up unread chapters of recently updated novels, then check membership in the log.
 * A join on the unindexed address compares each chapter with every update of its novel.
 * Repeated updates count once, but two chapter rows with the same address both count.
 */
internal const val NEW_CHAPTER_COUNT_QUERY = """
    SELECT COUNT(*) FROM chapters ch
    INNER JOIN novels n ON n.id = ch.novelId
    LEFT JOIN categories c ON c.id = n.categoryId
    WHERE (:excludeHidden = 0 OR IFNULL(c.isHidden, 0) = 0)
      AND ch.read = 0
      AND ch.novelId IN (SELECT novelId FROM library_updates WHERE foundAt > :foundAfter)
      AND (ch.novelId, ch.url) IN (SELECT novelId, chapterUrl FROM library_updates WHERE foundAt > :foundAfter)
"""

/** [NEW_CHAPTER_COUNT_QUERY] for novels with notifications on. */
internal const val SUBSCRIBED_NEW_CHAPTER_COUNT_QUERY = NEW_CHAPTER_COUNT_QUERY + """
      AND (n.notifyOnNewChapters = 1 OR n.notifyOnNewLockedChapters = 1)
"""

/** The same membership checks as [NEW_CHAPTER_COUNT_QUERY], over the entire log. */
internal const val LOGGED_CHAPTERS_QUERY = """
    SELECT ch.id, ch.novelId, ch.url, ch.name, ch.uploadDate, ch.chapterNumber,
           ch.translator, ch.read, ch.readProgress, ch.readAnchorItemIndex,
           ch.readAnchorItemOffset, ch.downloadStatus, ch.queueOrder,
           ch.firstReadAt, ch.wordCount, ch.locked
    FROM chapters ch
    WHERE ch.novelId IN (SELECT novelId FROM library_updates)
      AND (ch.novelId, ch.url) IN (SELECT novelId, chapterUrl FROM library_updates)
"""
