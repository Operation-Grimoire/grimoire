package io.grimoire.app.data.local.dao

private const val LISTED = "c.id NOT IN ($UNLISTED_CHAPTERS)"

/** One novel's [io.grimoire.app.data.local.entity.NovelChapterStats], from chapters named `c`. */
private const val CHAPTER_STATS = """
    SELECT c.novelId AS novelId, COUNT(*) AS total, SUM(c.read) AS readCount,
           SUM(CASE WHEN c.downloadStatus IN (3, 5, 6, 7) THEN 1 ELSE 0 END) AS downloadedCount,
           SUM(CASE WHEN c.locked = 1 THEN 1 ELSE 0 END) AS lockedCount,
           SUM(CASE WHEN c.locked = 1 AND c.read = 1 THEN 1 ELSE 0 END) AS lockedReadCount
    FROM chapters c
"""

internal const val NOVEL_CHAPTER_STATS_QUERY = "$CHAPTER_STATS WHERE c.novelId = :novelId AND $LISTED GROUP BY c.novelId"

internal const val ALL_CHAPTER_STATS_QUERY = "$CHAPTER_STATS WHERE $LISTED GROUP BY c.novelId"

internal const val FAVORITE_CHAPTER_STATS_QUERY =
    "$CHAPTER_STATS INNER JOIN novels n ON n.id = c.novelId WHERE n.favorite = 1 AND $LISTED GROUP BY c.novelId"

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
 * marks it read like any other, so what this device finished counts only when it also is in
 * History: Incognito writes nothing there. Marking chapters read without opening them doesn't
 * count either.
 *
 * A chapter finished on another device comes by sync with its time, but only the last one opened
 * of each novel gets a row in History. Such a chapter has no receipt of being finished here, and
 * counts by its time alone. Several of one novel with the very same time were marked there, not read.
 * One finished or marked in Incognito is known by what is kept of it, also without a receipt.
 *
 * No index of History starts with the novel's address, so its rows are put in one list that is
 * searched for each chapter. Two sources can have a novel at the same address, so a row that knows its
 * novel counts for that one only. An address has no line break. The other two lists are for the same reason.
 */
internal const val CHAPTER_READ_TIMES_QUERY = """
    SELECT ch.firstReadAt FROM chapters ch
    INNER JOIN novels n ON n.id = ch.novelId
    LEFT JOIN categories c ON c.id = n.categoryId
    WHERE ch.firstReadAt >= :since
      AND (:excludeHidden = 0 OR IFNULL(c.isHidden, 0) = 0)
      AND (n.id || char(10) || ch.url IN (SELECT novelId || char(10) || chapterUrl FROM reading_history WHERE novelId IS NOT NULL)
        OR n.url || char(10) || ch.url IN (SELECT novelUrl || char(10) || chapterUrl FROM reading_history
          WHERE novelId IS NULL OR novelId NOT IN (SELECT id FROM novels))
        OR (ch.id NOT IN (SELECT chapterId FROM reading_state_receipts)
          AND ch.id NOT IN (SELECT chapterId FROM read_requests WHERE onlyHere > 0)
          AND ch.novelId || ' ' || ch.firstReadAt NOT IN (
            SELECT novelId || ' ' || firstReadAt FROM chapters WHERE firstReadAt >= :since
            GROUP BY novelId, firstReadAt HAVING COUNT(*) > 1)))
"""

private const val HIDDEN_NOVELS = "FROM novels n INNER JOIN categories c ON c.id = n.categoryId WHERE c.isHidden = 1"

/**
 * For rows named `h` of either history. They name their novel by id when they know it, so a hidden
 * novel is also looked up by address. In two lists: with an OR, every row would be compared with
 * every novel.
 */
private const val HISTORY_SHOWN = """
    :excludeHidden = 0 OR (
        IFNULL(h.novelId, -1) NOT IN (SELECT n.id $HIDDEN_NOVELS)
        AND h.novelUrl NOT IN (SELECT n.url $HIDDEN_NOVELS)
    )
"""

internal const val LAST_OPENED_QUERY = "SELECT MAX(h.openedAt) FROM reading_history h WHERE $HISTORY_SHOWN"

internal const val READING_HISTORY_QUERY =
    "SELECT h.* FROM reading_history h WHERE $HISTORY_SHOWN ORDER BY h.openedAt DESC"

internal const val BROWSING_HISTORY_QUERY =
    "SELECT h.* FROM browsing_history h WHERE $HISTORY_SHOWN ORDER BY h.openedAt DESC"

internal const val READING_STATS_QUERY = """
    WITH shown AS (
      SELECT n.id FROM novels n LEFT JOIN categories c ON c.id = n.categoryId
      WHERE :excludeHidden = 0 OR IFNULL(c.isHidden, 0) = 0
    ), opened AS (
      SELECT ch.novelId, ch.wordCount, ch.firstReadAt FROM chapters ch
      INNER JOIN shown ON shown.id = ch.novelId WHERE ch.firstReadAt IS NOT NULL
    )
    SELECT
      (SELECT COUNT(*) FROM opened) AS chaptersRead,
      (SELECT COALESCE(SUM(wordCount), 0) FROM opened) AS wordsRead,
      (SELECT COUNT(DISTINCT novelId) FROM opened) AS novelsStarted,
      (SELECT COUNT(*) FROM shown
         WHERE EXISTS (SELECT 1 FROM chapters WHERE novelId = shown.id)
           AND NOT EXISTS (SELECT 1 FROM chapters c WHERE c.novelId = shown.id AND c.firstReadAt IS NULL AND $LISTED)
      ) AS novelsCompleted,
      (SELECT MIN(firstReadAt) FROM opened) AS firstReadAt,
      (SELECT MAX(firstReadAt) FROM opened) AS lastReadAt
"""

internal const val LIBRARY_STATS_QUERY = """
    WITH shown AS (
      SELECT n.id, n.favorite FROM novels n LEFT JOIN categories c ON c.id = n.categoryId
      WHERE :excludeHidden = 0 OR IFNULL(c.isHidden, 0) = 0
    )
    SELECT
      (SELECT COUNT(*) FROM shown WHERE favorite = 1) AS favoriteNovels,
      (SELECT COUNT(*) FROM chapters c
         JOIN shown ON c.novelId = shown.id WHERE shown.favorite = 1 AND $LISTED) AS libraryChapters,
      (SELECT COUNT(*) FROM chapters c
         JOIN shown ON c.novelId = shown.id WHERE shown.favorite = 1 AND c.read = 0 AND $LISTED) AS libraryUnreadChapters,
      (SELECT COUNT(*) FROM chapters ch
         JOIN shown ON ch.novelId = shown.id WHERE ch.downloadStatus IN (3, 5, 6, 7)) AS downloadedChapters
"""

// A chapter's entries follow it to another address. See `ChapterListRefresher`.

/** An entry can lack the novel's row id, or name its source as it was before a reinstall. Not both. */
internal const val HISTORY_ADDRESSES_QUERY = """
    SELECT id, chapterUrl FROM reading_history
    WHERE novelUrl = :novel AND (novelId = :novelId OR sourcePackage = :source)
"""

internal const val DELETE_OLDER_HISTORY = """
    DELETE FROM reading_history WHERE id = :id AND openedAt <= (
        SELECT o.openedAt FROM reading_history o WHERE o.sourcePackage = reading_history.sourcePackage
          AND o.novelUrl = reading_history.novelUrl AND o.chapterUrl = :than
    )
"""

/** Without the chapters that the file here does not have, see [UNLISTED_CHAPTERS]. Continue does not go by them. */
internal const val HISTORY_LISTED = "chapterUrl NOT GLOB 'absent:*'"

internal const val MOVE_HISTORY = "UPDATE OR REPLACE reading_history SET chapterUrl = :to WHERE id = :id"

internal const val UPDATE_ADDRESSES_QUERY = "SELECT DISTINCT chapterUrl FROM library_updates WHERE novelId = :novelId"

internal const val MOVE_UPDATES =
    "UPDATE library_updates SET chapterUrl = :to WHERE novelId = :novelId AND chapterUrl = :from"
