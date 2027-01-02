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

private const val READABLE_CHAPTER = """
    SELECT EXISTS (
        SELECT 1 FROM chapters c
        WHERE c.id = :chapterId AND c.novelId = :novelId AND NOT c.locked
          AND (:url IS NULL OR c.url = :url)
          AND (NOT :requireBody OR EXISTS (SELECT 1 FROM chapter_content WHERE chapterId = c.id))
          AND c.id NOT IN ($UNLISTED_CHAPTERS)
    )
"""

private const val SAFE_DOWNLOAD = """
    trim(url)!='' AND substr(ltrim(url),1,1)!='#'
    AND NOT EXISTS (SELECT 1 FROM novels n JOIN chapter_addresses a
        ON n.sourceId=a.sourceId AND n.url=a.novelUrl AND a.book=0 AND a.url=chapters.url
        WHERE n.id=chapters.novelId AND (a.permanent IS NOT NULL OR a.verifying))
"""

private const val DOWNLOAD_SHELF =
    "(:unlocked OR novelId NOT IN (SELECT n.id FROM novels n JOIN categories c ON c.id = n.categoryId WHERE c.isHidden))"

internal const val DOWNLOAD_BOOKS = "SELECT DISTINCT novelId FROM chapters WHERE id IN (:ids)"
internal const val SINGLE_DOWNLOAD_LINKS = """
    SELECT MIN(id) FROM chapters WHERE novelId IN (:books)
    GROUP BY novelId,url HAVING COUNT(*)=1
"""
internal const val REQUEST_DOWNLOADS = """
    UPDATE chapters SET downloadStatus=:status WHERE id IN (:ids)
      AND locked=0 AND downloadStatus IN (:previousStatuses) AND $SAFE_DOWNLOAD AND $DOWNLOAD_SHELF
"""

@Dao
interface ChapterDao {
    @Query(OLD_PLACE_IDS)
    suspend fun oldPlaceIds(novelId: Long): List<Long>

    @Query("SELECT EXISTS(SELECT 1 FROM chapters c WHERE c.id = :id AND $OLD_READING_PLACE)")
    suspend fun hasOldPlace(id: Long): Boolean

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
        WHERE novelId = :novelId AND (read = 1 OR readProgress > 0 OR firstReadAt IS NOT NULL
            OR readAnchorItemIndex > 0 OR readAnchorItemOffset > 0 OR EXISTS (SELECT 1 FROM read_requests r WHERE r.chapterId=chapters.id AND r.onlyHere > 0))
        ORDER BY chapterNumber ASC, id ASC
    """)
    suspend fun getBackupChaptersOnce(novelId: Long): List<ChapterEntity>

    @Query(CHAPTER_BY_NOVEL_ID_QUERY)
    suspend fun getByUrl(novelId: Long, url: String): ChapterEntity?

    @Query("""
        SELECT c.* FROM chapters c JOIN novels n ON n.id=c.novelId
        WHERE c.id=:row AND n.sourceId=:source AND n.url=:novel AND c.url=:url
    """)
    suspend fun atRow(row: Long, source: Long, novel: String, url: String): ChapterEntity?

    /** A chapter dropped while the reader was open may still be fetched from an ordinary book. */
    @Query("""
        SELECT EXISTS (SELECT 1 FROM novels n WHERE n.id=:book AND n.sourceId!=0
          AND NOT EXISTS (SELECT 1 FROM novel_files WHERE novelId=n.id)
          AND NOT EXISTS (SELECT 1 FROM chapters c WHERE c.novelId=n.id AND (c.url=:url OR c.id=:row OR c.locked))
          AND NOT EXISTS (SELECT 1 FROM chapter_addresses a WHERE a.sourceId=n.sourceId AND a.novelUrl=n.url
              AND (a.protectedBook OR a.permanent IS NOT NULL OR a.verifying)))
    """)
    suspend fun droppedFromOrdinaryBook(book: Long, row: Long, url: String): Boolean

    @Query(CHAPTER_BY_NOVEL_URL_QUERY)
    suspend fun getByNovelUrl(sourceId: Long, novelUrl: String, chapterUrl: String): ChapterEntity?

    @Query("""
        SELECT EXISTS (SELECT 1 FROM novels n JOIN chapter_addresses a
            ON a.sourceId=n.sourceId AND a.novelUrl=n.url AND a.book=0 AND a.url=:url
            WHERE n.id=:book AND (a.permanent IS NOT NULL OR a.verifying))
    """)
    suspend fun heldAddress(book: Long, url: String): Boolean

    suspend fun restricted(book: Long, url: String): Boolean =
        url.isBlank() || url.trimStart().startsWith('#') || heldAddress(book, url)

    @Query("""
        SELECT EXISTS(SELECT 1 FROM chapters c WHERE c.id=:row AND c.novelId=:book AND c.url=:url AND (:allowLocked OR NOT c.locked)
          AND c.id NOT IN ($UNLISTED_CHAPTERS)
          AND NOT EXISTS(SELECT 1 FROM chapters other WHERE other.novelId=c.novelId AND other.url=c.url AND other.id!=c.id))
    """)
    suspend fun soleOwner(book: Long, row: Long, url: String, allowLocked: Boolean = false): Boolean

    suspend fun hasOwnLink(chapter: ChapterEntity): Boolean =
        !restricted(chapter.novelId, chapter.url) && soleOwner(chapter.novelId, chapter.id, chapter.url, allowLocked = true)

    suspend fun canFetch(chapter: ChapterEntity): Boolean =
        !chapter.locked && !restricted(chapter.novelId, chapter.url) && soleOwner(chapter.novelId, chapter.id, chapter.url)

    /** A download may only claim or replace an unambiguous chapter. */
    @Query(DOWNLOAD_AT_ADDRESS_QUERY)
    suspend fun downloadCandidates(sourceId: Long, novelUrl: String, chapterUrl: String): List<ChapterEntity>

    @Query(ACTIVE_DOWNLOAD_AT_ADDRESS_QUERY)
    suspend fun activeDownloadAtAddress(sourceId: Long, novelUrl: String, chapterUrl: String, attemptId: String): ChapterEntity?

    @Query("""
        WITH requested AS (SELECT id,novelId FROM chapters WHERE downloadStatus IN (4, 7))
        SELECT id FROM requested WHERE id NOT IN (
            SELECT MIN(id) FROM chapters WHERE novelId IN (SELECT novelId FROM requested)
            GROUP BY novelId,url HAVING COUNT(*)=1
        )
    """)
    fun failedWithSharedLinks(): Flow<List<Long>>

    @Insert
    suspend fun insertAll(chapters: List<ChapterEntity>): List<Long>

    @Query(READABLE_CHAPTER)
    suspend fun isReadable(novelId: Long, chapterId: Long, url: String, requireBody: Boolean): Boolean

    /** After opening, a change of address alone does not take the text off the screen. */
    @Query(READABLE_CHAPTER)
    fun observeReadable(novelId: Long, chapterId: Long, url: String?, requireBody: Boolean): Flow<Boolean>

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
     * chapters, and their row ids are returned. Matched chapters also keep their row id.
     * What names a chapter by its address does not follow by itself: see `ChapterListRefresher`.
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
    ): List<Long> {
        // A source that restructured can drop more rows than SQLite takes arguments.
        deleteIds.chunked(999).forEach { deleteByIds(it) }
        for (u in updates) {
            updateChapterMeta(u.id, u.url, u.name, u.uploadDate, u.chapterNumber, u.translator, u.locked)
        }
        return if (inserts.isEmpty()) emptyList() else insertAll(inserts)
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

    /** Read-aloud has no page of its own, so the reader's own position goes: the chapter opens at this place. */
    @Query("UPDATE chapters SET readProgress = :progress, readAnchorItemIndex = 0, readAnchorItemOffset = 0 WHERE id = :id")
    suspend fun setReadProgress(id: Long, progress: Float)

    @Query("UPDATE chapters SET readProgress = :progress, readAnchorItemIndex = :index, readAnchorItemOffset = :offset WHERE id = :id")
    suspend fun setReadAnchor(id: Long, progress: Float, index: Int, offset: Int)

    /** The saved place after the chapter's text changed. What was read, and sync, stay as they are. */
    @Query("UPDATE chapters SET readAnchorItemIndex = :index, readAnchorItemOffset = :offset WHERE id = :id")
    suspend fun moveReadAnchor(id: Long, index: Int, offset: Int)

    @Query("UPDATE chapters SET url = :url, name = :name, chapterNumber = :number WHERE id = :id")
    suspend fun setIdentity(id: Long, url: String, name: String, number: Float)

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

    // Group each book once, including the chapters outside the selection. Keep the check
    // and all writes in the same transaction even when they need several SQL statements.
    @Transaction
    suspend fun queueRequestedDownloads(ids: List<Long>, status: Int, previousStatuses: List<Int>, unlocked: Boolean): Int {
        val books = ids.chunked(999).flatMapTo(HashSet()) { downloadBooks(it) }
        val unique = books.chunked(999).flatMapTo(HashSet()) { singleDownloadLinks(it) }
        return ids.filter { it in unique }.chunked(997 - previousStatuses.size).sumOf {
            queueUniqueDownloads(it, status, previousStatuses, unlocked)
        }
    }

    @Query(DOWNLOAD_BOOKS)
    suspend fun downloadBooks(ids: List<Long>): List<Long>

    @Query(SINGLE_DOWNLOAD_LINKS)
    suspend fun singleDownloadLinks(books: List<Long>): List<Long>

    @Query("""
        SELECT id FROM chapters WHERE id IN (:ids) AND locked=0 AND id NOT IN ($UNLISTED_CHAPTERS)
          AND $SAFE_DOWNLOAD
    """)
    suspend fun fetchableDownloadIds(ids: List<Long>): List<Long>

    @Query("SELECT * FROM chapters WHERE id IN (:ids)")
    suspend fun downloadRows(ids: List<Long>): List<ChapterEntity>

    @Query(REQUEST_DOWNLOADS)
    suspend fun queueUniqueDownloads(ids: List<Long>, status: Int, previousStatuses: List<Int>, unlocked: Boolean): Int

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

    @Query(
        "SELECT COUNT(*) FROM chapters WHERE id IN (:ids) AND locked = 0 AND downloadStatus IN (1, 5) " +
            "AND novelId IN (SELECT id FROM novels WHERE sourceId != 0) AND " + DOWNLOAD_SHELF
    )
    suspend fun countQueuedDownloads(ids: List<Long>, unlocked: Boolean): Int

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
            "WHERE id = :id AND locked = 0 AND downloadStatus IN (4, 7) " +
            "AND NOT EXISTS (SELECT 1 FROM chapters o WHERE o.novelId=chapters.novelId AND o.url=chapters.url AND o.id!=chapters.id) AND " + SAFE_DOWNLOAD + " AND " + DOWNLOAD_SHELF
    )
    suspend fun retryDownload(id: Long, unlocked: Boolean): Int

    // Retry of failed: fresh (4) → QUEUED (1); refresh (7) → REDOWNLOAD_QUEUED (5).
    @Query(
        "UPDATE chapters " +
            "SET downloadStatus = CASE WHEN downloadStatus = 7 THEN 5 ELSE 1 END " +
            "WHERE novelId = :novelId AND locked = 0 AND downloadStatus IN (4, 7) " +
            "AND id IN (SELECT MIN(id) FROM chapters WHERE novelId=:novelId GROUP BY url HAVING COUNT(*)=1) AND " + SAFE_DOWNLOAD + " AND " + DOWNLOAD_SHELF
    )
    suspend fun retryAllFailed(novelId: Long, unlocked: Boolean): Int

    // Cancel of failed: fresh (4) → NONE (0); refresh (7) → DOWNLOADED (3), keeping the
    // existing saved content (the failed refresh didn't wipe it).
    @Query(
        "UPDATE chapters " +
            "SET downloadStatus = CASE WHEN downloadStatus = 7 THEN 3 ELSE 0 END " +
            "WHERE novelId = :novelId AND downloadStatus IN (4, 7) AND " + DOWNLOAD_SHELF
    )
    suspend fun cancelAllFailed(novelId: Long, unlocked: Boolean)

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

    @Query("SELECT id FROM chapters WHERE downloadStatus IN (4, 7)")
    suspend fun getFailedDownloadIds(): List<Long>

    /** Novels with a chapter that is downloading or waits for its turn. */
    @Query("SELECT DISTINCT novelId FROM chapters WHERE downloadStatus IN (1, 2, 5, 6)")
    suspend fun getDownloadingNovelIds(): List<Long>

    @Query(DOWNLOAD_COUNT_QUERY)
    fun getActiveDownloadCount(excludeHidden: Boolean, statuses: List<Int>): Flow<Int>

    /** Chapters saved on this device. */
    fun getDownloadedCount(excludeHidden: Boolean): Flow<Int> =
        getActiveDownloadCount(excludeHidden, ChapterDownloadStatus.HAS_CONTENT_ORDINALS.toList())

    /** When chapters were finished, here or on another device, for `ReadingWeeks.count`. Excludes what was read in Incognito here. */
    @Query(CHAPTER_READ_TIMES_QUERY)
    fun getChapterReadTimes(excludeHidden: Boolean, since: Long): Flow<List<Long>>

    /**
     * Live chapter rows for exactly the
     * chapters referenced by a library-update log entry, matched on
     * (novelId, url).
     *
     * The Updates screen previously resolved live chapter state by loading every
     * chapter of every novel that appears in the log (`WHERE novelId IN (...)`)
     * and filtering down to the handful actually logged. For a large library that
     * pulled most of the library's chapter metadata into a `List` plus an
     * equally-large lookup map; during a sync the chapters table is rewritten
     * constantly, so this Flow re-emitted repeatedly and the
     * old generation was still held while the next was built — double-allocating
     * enough to OOM the app while the Updates page was open. This is bounded by
     * the log size instead.
     */
    @Query(LOGGED_CHAPTERS_QUERY)
    fun getChaptersForLogEntries(): Flow<List<ChapterEntity>>

    @Query(ALL_CHAPTER_STATS_QUERY)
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
    @Query(FAVORITE_CHAPTER_STATS_QUERY)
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
          (SELECT COUNT(*) FROM chapter_content) +
            (SELECT COUNT(*) FROM chapter_holds WHERE kind='BODY') AS downloadedTextCount,
          (SELECT COALESCE(SUM(LENGTH(content)), 0) FROM chapter_content) +
            (SELECT COALESCE(SUM(LENGTH(CAST(content AS BLOB))),0) FROM chapter_holds WHERE kind='BODY') AS downloadedTextBytes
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

private fun countWordsIn(content: StoredChapterContent): Int = chapterWordCount(decodeChapterContent(content))
