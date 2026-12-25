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

/**
 * The chapters the log is about. No index of chapters has the address, so the log's rows are put
 * in one list that is searched for each chapter of a logged novel; a join would compare every log
 * row with every chapter of its novel. An address has no line break.
 */
internal const val LOGGED_CHAPTERS_QUERY = """
    SELECT ch.id, ch.novelId, ch.url, ch.name, ch.uploadDate, ch.chapterNumber,
           ch.translator, ch.read, ch.readProgress, ch.readAnchorItemIndex,
           ch.readAnchorItemOffset, ch.downloadStatus, ch.queueOrder,
           ch.firstReadAt, ch.wordCount, ch.locked
    FROM chapters ch
    WHERE ch.novelId IN (SELECT novelId FROM library_updates)
      AND ch.novelId || char(10) || ch.url IN (SELECT novelId || char(10) || chapterUrl FROM library_updates)
"""
