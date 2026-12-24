package io.grimoire.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import io.grimoire.app.data.local.entity.ChapterContentEntity
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.LibraryStats
import io.grimoire.app.data.local.entity.NovelChapterStats
import io.grimoire.app.data.local.entity.ReadingStats
import io.grimoire.reading.StoredChapterContent
import io.grimoire.reading.chapterWordCount
import io.grimoire.reading.decodeChapterContent
import kotlinx.coroutines.flow.Flow

@Dao
interface ChapterDao {
    @Query(CHAPTER_METADATA_IN_READING_ORDER_QUERY)
    fun getChapters(novelId: Long): Flow<List<ChapterEntity>>

    @Query(CHAPTERS_IN_READING_ORDER_QUERY)
    suspend fun getChaptersOnce(novelId: Long): List<ChapterEntity>

    /**
     * Chapter metadata in reading order. Downloaded text lives in `chapter_content`
     * and is read per chapter on demand ([getContent]), so this stays cheap no matter
     * how much of the novel is downloaded. Mirrors [getChapters].
     */
    @Query(CHAPTER_METADATA_IN_READING_ORDER_QUERY)
    suspend fun getChapterMetadataOnce(novelId: Long): List<ChapterEntity>

    /**
     * Chapters that carry restorable user state — read flag, partial progress, or
     * a first-read timestamp. Untouched chapters are pure scraped metadata that the
     * source re-supplies on next open, so they're left out of backups.
     */
    @Query("""
        SELECT * FROM chapters
        WHERE novelId = :novelId AND (read = 1 OR readProgress > 0 OR firstReadAt IS NOT NULL)
        ORDER BY chapterNumber ASC, id ASC
    """)
    suspend fun getBackupChaptersOnce(novelId: Long): List<ChapterEntity>

    @Query(CHAPTER_BY_NOVEL_ID_QUERY)
    suspend fun getByUrl(novelId: Long, url: String): ChapterEntity?

    @Query(CHAPTER_BY_NOVEL_URL_QUERY)
    suspend fun getByNovelUrl(sourceId: Long, novelUrl: String, chapterUrl: String): ChapterEntity?

    @Insert
    suspend fun insertAll(chapters: List<ChapterEntity>): List<Long>

    @Query("DELETE FROM chapters WHERE novelId = :novelId")
    suspend fun deleteByNovelId(novelId: Long)

    /**
     * Replaces a novel's whole chapter list with [chapters], saving [contents][i] as
     * the downloaded text of [chapters][i] (null = none). Old rows and their content
     * are deleted (content cascades). Only for sources whose list is rebuilt from
     * scratch (local book import); web sources reconcile in place via [reconcileChapters]
     * so row ids, and the content keyed by them, survive a refresh.
     */
    @Transaction
    suspend fun replaceChaptersWithContent(
        novelId: Long,
        chapters: List<ChapterEntity>,
        contents: List<StoredChapterContent?>,
    ) {
        require(chapters.size == contents.size) { "chapters/contents size mismatch" }
        deleteByNovelId(novelId)
        val ids = insertAll(chapters)
        ids.forEachIndexed { i, id -> contents[i]?.let { upsertContent(ChapterContentEntity(id, it)) } }
    }

    /** Downloaded text of one chapter, or null when nothing is saved. */
    @Transaction
    suspend fun getContent(chapterId: Long): StoredChapterContent? {
        val token = getContentVersionToken(chapterId) ?: return null
        val version = requireNotNull(token.toIntOrNull()) { "Invalid chapter content version" }
        val byteLength = getContentByteLength(chapterId) ?: return null
        val content = readChapterContentInChunks(byteLength) { start, length ->
            getContentChunk(chapterId, start, length)
        } ?: return null
        return StoredChapterContent(content, version)
    }

    // Avoid cursor integer coercion truncating corrupt/future values to a known version.
    @Query("SELECT CAST(contentVersion AS TEXT) FROM chapter_content WHERE chapterId = :chapterId")
    suspend fun getContentVersionToken(chapterId: Long): String?

    @Query(CHAPTER_CONTENT_LENGTH_QUERY)
    suspend fun getContentByteLength(chapterId: Long): Long?

    @Query(CHAPTER_CONTENT_CHUNK_QUERY)
    suspend fun getContentChunk(chapterId: Long, start: Long, length: Int): ByteArray?

    @Upsert
    suspend fun upsertContent(content: ChapterContentEntity)

    @Query("DELETE FROM chapter_content WHERE chapterId = :chapterId")
    suspend fun deleteContent(chapterId: Long)

    /** Metadata for a novel's locally saved chapters, in reading order. */
    @Query("""
        SELECT c.* FROM chapters c
        INNER JOIN chapter_content cc ON cc.chapterId = c.id
        WHERE c.novelId = :novelId AND c.downloadStatus IN (3, 5, 6, 7) AND cc.content != ''
        ORDER BY c.chapterNumber ASC, c.id ASC
    """)
    suspend fun getDownloadedChapterMetadata(novelId: Long): List<ChapterEntity>

    @Query("DELETE FROM chapters WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    @Query(
        "UPDATE chapters SET url = :url, name = :name, uploadDate = :uploadDate, " +
            "chapterNumber = :chapterNumber, translator = :translator, locked = :locked " +
            "WHERE id = :id"
    )
    suspend fun updateChapterMeta(
        id: Long,
        url: String,
        name: String,
        uploadDate: Long,
        chapterNumber: Float,
        translator: String?,
        locked: Boolean,
    )

    /**
     * Reconciles a novel's stored chapters against a freshly fetched list **in
     * place**: matched rows keep their id, so their read state and their downloaded
     * text in `chapter_content` stay put without passing through app memory.
     *
     * Unlike a delete-all + insert-all rewrite, matched rows stay where they are:
     * [updates] rewrites only the scraped metadata, leaving read state and download
     * state untouched;
     * [deleteIds] drops rows the source no longer lists; [inserts] adds genuinely new
     * chapters. Matched chapters also keep their row id (downloads/images key off it).
     *
     * A library sync reconciles many novels concurrently; pulling every chapter's
     * downloaded text into a `List` just to write it straight back is what exhausted
     * the heap on a heavily-downloaded library.
     */
    @Transaction
    suspend fun reconcileChapters(
        deleteIds: List<Long>,
        updates: List<ChapterMetaUpdate>,
        inserts: List<ChapterEntity>,
    ) {
        if (deleteIds.isNotEmpty()) deleteByIds(deleteIds)
        for (u in updates) {
            updateChapterMeta(u.id, u.url, u.name, u.uploadDate, u.chapterNumber, u.translator, u.locked)
        }
        if (inserts.isNotEmpty()) insertAll(inserts)
    }

    @Upsert
    suspend fun upsertAll(chapters: List<ChapterEntity>)

    @Query("UPDATE chapter_download_state SET activeAttemptId=NULL, activeOwner=NULL, baseRevision=NULL, " +
        "committedAttemptId=NULL, digest=NULL, contentVersion=NULL, wordCount=NULL, " +
        "revision=lower(hex(randomblob(16))) WHERE chapterId IN (:ids)")
    suspend fun invalidateRestoredOwnership(ids: List<Long>)

    @Query("UPDATE chapters SET downloadStatus=CASE WHEN downloadStatus=6 THEN 5 ELSE 1 END " +
        "WHERE id IN (:ids) AND downloadStatus IN (2,6)")
    suspend fun requeueRestoredDownloads(ids: List<Long>)

    @Query(io.grimoire.app.data.local.NORMALIZE_INELIGIBLE_DOWNLOADS)
    suspend fun normalizeIneligibleDownloads()

    /** Restore is an explicit invalidation even when merge preserves the active ordinal. */
    @Transaction
    suspend fun restoreChapters(chapters: List<ChapterEntity>) {
        upsertAll(chapters)
        chapters.map { it.id }.filter { it != 0L }.chunked(999).forEach {
            invalidateRestoredOwnership(it)
            requeueRestoredDownloads(it)
        }
        normalizeIneligibleDownloads()
    }

    @Query(
        "UPDATE chapters SET read = :read, " +
            "firstReadAt = CASE WHEN :read AND firstReadAt IS NULL " +
            "  THEN CAST(strftime('%s','now') AS INTEGER) * 1000 ELSE firstReadAt END " +
            "WHERE id = :id"
    )
    suspend fun setReadRaw(id: Long, read: Boolean)

    suspend fun setRead(id: Long, read: Boolean) {
        setReadRaw(id, read)
        if (read) backfillWordCountsFromDownloads()
    }

    @Query("UPDATE chapters SET readProgress = :progress WHERE id = :id")
    suspend fun setReadProgress(id: Long, progress: Float)

    @Query("UPDATE chapters SET readProgress = :progress, readAnchorItemIndex = :index, readAnchorItemOffset = :offset WHERE id = :id")
    suspend fun setReadAnchor(id: Long, progress: Float, index: Int, offset: Int)

    @Query("UPDATE chapters SET wordCount = :count WHERE id = :id AND wordCount != :count")
    suspend fun setWordCount(id: Long, count: Int)

    @Query(
        "UPDATE chapters SET read = :read, " +
            "firstReadAt = CASE WHEN :read AND firstReadAt IS NULL " +
            "  THEN CAST(strftime('%s','now') AS INTEGER) * 1000 ELSE firstReadAt END " +
            "WHERE novelId = :novelId AND chapterNumber <= :chapterNumber"
    )
    suspend fun markAllBeforeRaw(novelId: Long, chapterNumber: Float, read: Boolean)

    suspend fun markAllBefore(novelId: Long, chapterNumber: Float, read: Boolean) {
        markAllBeforeRaw(novelId, chapterNumber, read)
        if (read) backfillWordCountsFromDownloads()
    }

    @Query(
        "UPDATE chapters SET read = :read, " +
            "firstReadAt = CASE WHEN :read AND firstReadAt IS NULL " +
            "  THEN CAST(strftime('%s','now') AS INTEGER) * 1000 ELSE firstReadAt END " +
            "WHERE novelId = :novelId AND chapterNumber >= :chapterNumber"
    )
    suspend fun markAllAfterRaw(novelId: Long, chapterNumber: Float, read: Boolean)

    suspend fun markAllAfter(novelId: Long, chapterNumber: Float, read: Boolean) {
        markAllAfterRaw(novelId, chapterNumber, read)
        if (read) backfillWordCountsFromDownloads()
    }

    @Query("UPDATE chapters SET downloadStatus = :status WHERE id = :id")
    suspend fun setDownloadStatus(id: Long, status: Int)

    @Query(
        "UPDATE chapters SET downloadStatus = :status WHERE id IN (:ids) " +
            "AND locked = 0 AND downloadStatus IN (:previousStatuses)"
    )
    suspend fun queueRequestedDownloads(ids: List<Long>, status: Int, previousStatuses: List<Int>): Int

    @Query("UPDATE chapters SET downloadStatus = :status WHERE id IN (:ids)")
    suspend fun setDownloadStatusBatch(ids: List<Long>, status: Int)

    @Query(
        "UPDATE chapters SET downloadStatus = :status, " +
            "wordCount = CASE WHEN :wordCount > 0 THEN :wordCount ELSE wordCount END " +
            "WHERE id = :id"
    )
    suspend fun setDownloadedStatusRaw(id: Long, status: Int, wordCount: Int)

    /** Saves [content] as the chapter's downloaded text and flips its download state. */
    @Transaction
    suspend fun setDownloadedContent(id: Long, content: StoredChapterContent, status: Int) {
        upsertContent(ChapterContentEntity(id, content))
        setDownloadedStatusRaw(id, status, countWordsIn(content))
    }

    @Query("SELECT downloadStatus FROM chapters WHERE id = :id")
    suspend fun getDownloadStatus(id: Long): Int?

    @Query("SELECT COUNT(*) FROM chapters WHERE downloadStatus IN (1, 2, 5, 6) AND locked=0 AND novelId IN (SELECT id FROM novels WHERE sourceId != 0)")
    suspend fun getPendingDownloadCount(): Int

    @Query(
        "UPDATE chapters SET downloadStatus = CASE WHEN downloadStatus IN (5, 6) THEN 3 ELSE 0 END " +
            "WHERE id IN (:ids) AND downloadStatus IN (1, 2, 5, 6)"
    )
    suspend fun cancelDownloads(ids: List<Long>)

    @Query("UPDATE chapters SET downloadStatus = 0 WHERE id = :id")
    suspend fun clearDownloadStatus(id: Long)

    @Transaction
    suspend fun deleteDownload(id: Long) {
        deleteContent(id)
        clearDownloadStatus(id)
    }

    // AndroidDownloadQueue claims eligible queued rows through the shared facade.
    @Query("SELECT * FROM chapters WHERE downloadStatus IN (1, 5) AND locked = 0 AND novelId IN (SELECT id FROM novels WHERE sourceId != 0) ORDER BY queueOrder DESC, id ASC LIMIT 1")
    suspend fun getNextQueued(): ChapterEntity?

    @Query("UPDATE chapters SET queueOrder = :order WHERE novelId = :novelId AND downloadStatus IN (1, 5)")
    suspend fun setQueueOrder(novelId: Long, order: Long)

    @Query("UPDATE chapters SET queueOrder = :order WHERE id = :id")
    suspend fun setChapterQueueOrder(id: Long, order: Long)

    @Query("SELECT COUNT(*) FROM chapters WHERE downloadStatus IN (1, 5) AND locked=0 AND novelId IN (SELECT id FROM novels WHERE sourceId != 0)")
    suspend fun getQueuedCount(): Int

    @Query("SELECT COUNT(*) FROM chapters WHERE id IN (:ids) AND locked = 0 AND downloadStatus IN (1, 5) AND novelId IN (SELECT id FROM novels WHERE sourceId != 0)")
    suspend fun countQueuedDownloads(ids: List<Long>): Int

    // Reset both DOWNLOADING (2) → QUEUED (1) and REDOWNLOADING (6) → REDOWNLOAD_QUEUED (5).
    @Query(
        "UPDATE chapters " +
            "SET downloadStatus = CASE WHEN downloadStatus = 6 THEN 5 ELSE 1 END " +
            "WHERE downloadStatus IN (2, 6)"
    )
    suspend fun resetStuckDownloads()

    // Cancelling queued or active rows preserves saved text for refresh downloads.
    @Query(
        "UPDATE chapters " +
            "SET downloadStatus = CASE WHEN downloadStatus IN (5, 6) THEN 3 ELSE 0 END " +
            "WHERE novelId = :novelId AND downloadStatus IN (1, 2, 5, 6)"
    )
    suspend fun cancelAllQueued(novelId: Long)

    @Query(
        "UPDATE chapters " +
            "SET downloadStatus = CASE WHEN downloadStatus IN (5, 6) THEN 3 ELSE 0 END " +
            "WHERE downloadStatus IN (1, 2, 5, 6)"
    )
    suspend fun cancelAllQueuedDownloads()

    @Query(
        "DELETE FROM chapter_content WHERE chapterId IN " +
            "(SELECT id FROM chapters WHERE novelId = :novelId AND downloadStatus = 3)"
    )
    suspend fun deleteSettledContent(novelId: Long)

    @Query("UPDATE chapters SET downloadStatus = 0 WHERE novelId = :novelId AND downloadStatus = 3")
    suspend fun clearSettledDownloadStatus(novelId: Long)

    // Only deletes settled DOWNLOADED rows — leaves anything in flight to settle first.
    @Transaction
    suspend fun deleteAllDownloads(novelId: Long) {
        deleteSettledContent(novelId)
        clearSettledDownloadStatus(novelId)
    }

    @Query(
        "UPDATE chapters SET downloadStatus = CASE WHEN downloadStatus = 7 THEN 5 ELSE 1 END " +
            "WHERE id = :id AND downloadStatus IN (4, 7)"
    )
    suspend fun retryDownload(id: Long): Int

    // Retry of failed: fresh (4) → QUEUED (1); refresh (7) → REDOWNLOAD_QUEUED (5).
    @Query(
        "UPDATE chapters " +
            "SET downloadStatus = CASE WHEN downloadStatus = 7 THEN 5 ELSE 1 END " +
            "WHERE novelId = :novelId AND downloadStatus IN (4, 7)"
    )
    suspend fun retryAllFailed(novelId: Long): Int

    // Cancel of failed: fresh (4) → NONE (0); refresh (7) → DOWNLOADED (3), keeping the
    // existing saved content (the failed refresh didn't wipe it).
    @Query(
        "UPDATE chapters " +
            "SET downloadStatus = CASE WHEN downloadStatus = 7 THEN 3 ELSE 0 END " +
            "WHERE novelId = :novelId AND downloadStatus IN (4, 7)"
    )
    suspend fun cancelAllFailed(novelId: Long)

    @Query("""
        SELECT ch.id, ch.novelId, ch.url, ch.name, ch.uploadDate, ch.chapterNumber,
               ch.translator, ch.read, ch.readProgress, ch.readAnchorItemIndex,
               ch.readAnchorItemOffset, ch.downloadStatus, ch.queueOrder,
               ch.firstReadAt, ch.wordCount, ch.locked
        FROM chapters ch
        INNER JOIN novels n ON n.id = ch.novelId
        LEFT JOIN categories c ON c.id = n.categoryId
        WHERE ch.downloadStatus != 0
          AND (:excludeHidden = 0 OR IFNULL(c.isHidden, 0) = 0)
        ORDER BY ch.novelId ASC, ch.chapterNumber ASC, ch.id ASC
    """)
    fun getAllDownloads(excludeHidden: Boolean): Flow<List<ChapterEntity>>

    @Query(DOWNLOAD_COUNT_QUERY)
    fun getActiveDownloadCount(excludeHidden: Boolean, statuses: List<Int>): Flow<Int>

    /** Chapters saved on this device. */
    fun getDownloadedCount(excludeHidden: Boolean): Flow<Int> =
        getActiveDownloadCount(excludeHidden, ChapterDownloadStatus.HAS_CONTENT_ORDINALS.toList())

    /** When chapters were finished, for `ReadingWeeks.count`. Excludes what was read in Incognito. */
    @Query(CHAPTER_READ_TIMES_QUERY)
    fun getChapterReadTimes(excludeHidden: Boolean, since: Long): Flow<List<Long>>

    /**
     * Live chapter rows for exactly the
     * chapters referenced by a library-update log entry, matched on
     * (novelId, url) via a join against `library_updates`.
     *
     * The Updates screen previously resolved live chapter state by loading every
     * chapter of every novel that appears in the log (`WHERE novelId IN (...)`)
     * and filtering down to the handful actually logged. For a large library that
     * pulled most of the library's chapter metadata into a `List` plus an
     * equally-large lookup map; during a sync the chapters table is rewritten
     * constantly, so this Flow re-emitted repeatedly and the
     * old generation was still held while the next was built — double-allocating
     * enough to OOM the app while the Updates page was open. Joining against the
     * log bounds the result to the log size instead.
     */
    @Query("""
        SELECT DISTINCT ch.id, ch.novelId, ch.url, ch.name, ch.uploadDate, ch.chapterNumber,
               ch.translator, ch.read, ch.readProgress, ch.readAnchorItemIndex,
               ch.readAnchorItemOffset, ch.downloadStatus, ch.queueOrder,
               ch.firstReadAt, ch.wordCount, ch.locked
        FROM chapters ch
        INNER JOIN library_updates lu ON lu.novelId = ch.novelId AND lu.chapterUrl = ch.url
    """)
    fun getChaptersForLogEntries(): Flow<List<ChapterEntity>>

    @Query("""
        SELECT novelId,
               COUNT(*) AS total,
               SUM(read) AS readCount,
               SUM(CASE WHEN downloadStatus IN (3, 5, 6, 7) THEN 1 ELSE 0 END) AS downloadedCount,
               SUM(CASE WHEN locked = 1 THEN 1 ELSE 0 END) AS lockedCount
        FROM chapters
        GROUP BY novelId
    """)
    fun getStatsForAll(): Flow<List<NovelChapterStats>>

    @Query(NOVEL_CHAPTER_STATS_QUERY)
    fun getStatsForNovel(novelId: Long): Flow<NovelChapterStats?>

    /**
     * Per-novel chapter stats restricted to favorited (library) novels. The library
     * only ever shows favorites, so joining on `novels.favorite = 1` keeps the GROUP BY
     * from aggregating every chapter the user has ever browsed — its cost scales with
     * the library, not the whole chapters table. The reader uses [getStatsForNovel]
     * for its current novel, including non-favorites opened from browse.
     */
    @Query("""
        SELECT c.novelId AS novelId,
               COUNT(*) AS total,
               SUM(c.read) AS readCount,
               SUM(CASE WHEN c.downloadStatus IN (3, 5, 6, 7) THEN 1 ELSE 0 END) AS downloadedCount,
               SUM(CASE WHEN c.locked = 1 THEN 1 ELSE 0 END) AS lockedCount
        FROM chapters c
        INNER JOIN novels n ON n.id = c.novelId
        WHERE n.favorite = 1
        GROUP BY c.novelId
    """)
    fun getFavoriteStats(): Flow<List<NovelChapterStats>>

    @Query(READ_DOWNLOADS_MISSING_WORD_COUNT_QUERY)
    suspend fun getReadDownloadedMissingWordCountIds(): List<Long>

    suspend fun backfillWordCountsFromDownloads() {
        for (id in getReadDownloadedMissingWordCountIds()) {
            val content = getContent(id) ?: continue
            val n = countWordsIn(content)
            if (n > 0) setWordCount(id, n)
        }
    }

    /** Reading totals. [excludeHidden] leaves out hidden categories, as every number on screen does while they are locked. */
    @Query(READING_STATS_QUERY)
    fun getReadingStats(excludeHidden: Boolean): Flow<ReadingStats>

    /** Library totals, with [excludeHidden] as in [getReadingStats]. */
    @Query(LIBRARY_STATS_QUERY)
    fun getLibraryStats(excludeHidden: Boolean): Flow<LibraryStats>

    /**
     * One-shot chapter counts/bytes for the Data management screen. Downloaded text
     * is sized by SUM(LENGTH(content)) — char length, a close estimate of
     * the on-disk byte cost for mostly-Latin prose.
     */
    @Query("""
        SELECT
          (SELECT COUNT(*) FROM chapters c
             JOIN novels n ON n.id = c.novelId WHERE n.favorite = 1) AS libraryChapters,
          (SELECT COUNT(*) FROM chapter_content) AS downloadedTextCount,
          (SELECT COALESCE(SUM(LENGTH(content)), 0) FROM chapter_content) AS downloadedTextBytes
    """)
    suspend fun getStorageChapterStats(): StorageChapterStats
}

data class StorageChapterStats(
    val libraryChapters: Int,
    val downloadedTextCount: Int,
    val downloadedTextBytes: Long,
)

/** A single in-place chapter-metadata update applied by [ChapterDao.reconcileChapters]. */
data class ChapterMetaUpdate(
    val id: Long,
    val url: String,
    val name: String,
    val uploadDate: Long,
    val chapterNumber: Float,
    val translator: String?,
    val locked: Boolean,
)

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
           AND NOT EXISTS (SELECT 1 FROM chapters WHERE novelId = shown.id AND firstReadAt IS NULL)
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
      (SELECT COUNT(*) FROM chapters ch
         JOIN shown ON ch.novelId = shown.id WHERE shown.favorite = 1) AS libraryChapters,
      (SELECT COUNT(*) FROM chapters ch
         JOIN shown ON ch.novelId = shown.id WHERE shown.favorite = 1 AND ch.read = 0) AS libraryUnreadChapters,
      (SELECT COUNT(*) FROM chapters ch
         JOIN shown ON ch.novelId = shown.id WHERE ch.downloadStatus IN (3, 5, 6, 7)) AS downloadedChapters
"""

private fun countWordsIn(content: StoredChapterContent): Int = chapterWordCount(decodeChapterContent(content))
