package io.grimoire.app.data.local.dao

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Delete
import androidx.room.Query
import androidx.room.Upsert
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.NovelFileEntity
import kotlinx.coroutines.flow.Flow

data class CatalogBook(@Embedded val novel: NovelEntity, val hidden: Boolean) {
    fun locked(unlocked: Boolean) = hidden && !unlocked
}

/** A null flag means the category is absent in the same snapshot as the book. */
data class LibraryFavorite(@Embedded val novel: NovelEntity, val categoryHidden: Boolean?)

data class CatalogFavorite(val sourceId: Long, val url: String, val hidden: Boolean)

private const val CATALOG_BOOK = "SELECT n.*, IFNULL(c.isHidden, 0) AS hidden " +
    "FROM novels n LEFT JOIN categories c ON c.id = n.categoryId "

data class FavoriteKey(val sourceId: Long, val url: String)

/** Counts as opening the novel, so that pruning leaves the row alone while an undo may still come. */
internal const val LEAVE_LIBRARY = "UPDATE novels SET favorite = 0, lastAccessedAt = :now WHERE favorite = 1 AND id IN (:ids)"

internal const val RETURN_TO_LIBRARY = "UPDATE novels SET favorite = 1 WHERE id IN (:ids)"

@Dao
interface NovelDao {
    @Upsert
    suspend fun keepOriginal(file: NovelFileEntity)

    @Query("SELECT * FROM novel_files WHERE novelId = :id")
    suspend fun original(id: Long): NovelFileEntity?

    @Query("SELECT novelId FROM novel_files")
    fun sourceBookIds(): Flow<List<Long>>

    @Query("DELETE FROM novel_files WHERE novelId = :id")
    suspend fun forgetOriginal(id: Long)

    @Query("SELECT * FROM novels WHERE favorite = 1 ORDER BY title ASC")
    fun getFavorites(): Flow<List<NovelEntity>>

    @Query(
        "SELECT n.*, c.isHidden AS categoryHidden FROM novels n LEFT JOIN categories c ON c.id = n.categoryId " +
            "WHERE n.favorite = 1 ORDER BY n.title ASC",
    )
    fun libraryFavorites(): Flow<List<LibraryFavorite>>

    /** Library books that have no chapter here yet. Imported books (source 0) have theirs in the file. */
    @Query(
        "SELECT * FROM novels WHERE favorite = 1 AND sourceId != 0 " +
            "AND NOT EXISTS (SELECT 1 FROM chapters WHERE chapters.novelId = novels.id)",
    )
    fun observeFavoritesWithoutChapters(): Flow<List<NovelEntity>>

    @Query("SELECT * FROM novels")
    suspend fun getAll(): List<NovelEntity>

    /**
     * Novels worth backing up: everything in the library, plus any non-favorite
     * with at least one fully-read chapter (so browse-and-bail rows stay out of
     * the backup while real read history is always preserved). A partial read
     * percentage does not count — only `read = 1`.
     */
    @Query("""
        SELECT * FROM novels
        WHERE favorite = 1
           OR id IN (SELECT DISTINCT novelId FROM chapters WHERE read = 1)
    """)
    suspend fun getForBackup(): List<NovelEntity>

    /**
     * Delete transient web browse rows: not in the library, no fully-read chapter,
     * no reading place or download state, and untouched since [cutoff].
     * Chapters cascade-delete, so an unfinished chapter also protects the book.
     * Imported books keep their reading state even after their local files are cleared.
     * Returns the number of novels removed.
     */
    @Query("""
        DELETE FROM novels
        WHERE favorite = 0 AND sourceId != 0
          AND id NOT IN (SELECT novelId FROM chapter_holds WHERE account IS NULL AND novelId IS NOT NULL)
          AND id NOT IN (SELECT novelId FROM novel_files)
          AND lastAccessedAt < :cutoff
          AND id NOT IN (
              SELECT DISTINCT novelId FROM chapters
              WHERE read = 1 OR readProgress > 0 OR readAnchorItemIndex != 0 OR readAnchorItemOffset != 0
                 OR downloadStatus != 0 OR id IN (SELECT chapterId FROM reading_checkpoints)
                 OR id IN (SELECT chapterId FROM reading_states) OR id IN (SELECT chapterId FROM kept_places)
          )
          AND id NOT IN (SELECT novelId FROM reading_history WHERE novelId IS NOT NULL)
    """)
    suspend fun pruneTransient(cutoff: Long): Int

    @Query("SELECT sourceId, url FROM novels")
    suspend fun getAllKeys(): List<FavoriteKey>

    @Query("SELECT sourceId, url FROM novels WHERE favorite = 1")
    fun getFavoriteKeys(): Flow<List<FavoriteKey>>

    @Query("""
        SELECT n.sourceId, n.url, IFNULL(c.isHidden, 0) AS hidden FROM novels n
        LEFT JOIN categories c ON c.id = n.categoryId
        WHERE n.favorite = 1 AND (:sourceId IS NULL OR n.sourceId = :sourceId)
    """)
    fun catalogFavorites(sourceId: Long?): Flow<List<CatalogFavorite>>

    @Query("SELECT n.id FROM novels n JOIN categories c ON c.id = n.categoryId WHERE c.isHidden")
    fun hiddenBookIds(): Flow<List<Long>>

    @Query(CATALOG_BOOK + "WHERE n.sourceId = :sourceId AND n.url = :url")
    suspend fun catalogBook(sourceId: Long, url: String): CatalogBook?

    @Query(CATALOG_BOOK + "WHERE n.id = :id")
    suspend fun catalogBook(id: Long): CatalogBook?

    @Query(CATALOG_BOOK + "WHERE n.id = :id")
    fun observeCatalogBook(id: Long): Flow<CatalogBook?>

    @Query("SELECT COUNT(*) FROM novels WHERE favorite = 1")
    suspend fun countFavorites(): Int

    /**
     * Non-favorite browse rows that a "clear browse data" would remove right now:
     * no saved reading place and no download (matches [pruneTransient]'s protection,
     * minus the age filter, since a manual clear ignores the grace window).
     */
    @Query("""
        SELECT COUNT(*) FROM novels
        WHERE favorite = 0 AND sourceId != 0
          AND id NOT IN (SELECT novelId FROM chapter_holds WHERE account IS NULL AND novelId IS NOT NULL)
          AND id NOT IN (SELECT novelId FROM novel_files)
          AND id NOT IN (
              SELECT DISTINCT novelId FROM chapters
              WHERE read = 1 OR readProgress > 0 OR readAnchorItemIndex != 0 OR readAnchorItemOffset != 0
                 OR downloadStatus != 0 OR id IN (SELECT chapterId FROM reading_checkpoints)
                 OR id IN (SELECT chapterId FROM reading_states) OR id IN (SELECT chapterId FROM kept_places)
          )
          AND id NOT IN (SELECT novelId FROM reading_history WHERE novelId IS NOT NULL)
    """)
    suspend fun countClearableBrowse(): Int

    @Query("SELECT * FROM novels WHERE id = :id")
    suspend fun getById(id: Long): NovelEntity?

    /** Null for a missing book. A move and a shelf visibility change both invalidate this query. */
    @Query("""
        SELECT IFNULL(c.isHidden, 0) FROM novels n
        LEFT JOIN categories c ON c.id = n.categoryId WHERE n.id = :id
    """)
    fun observeHidden(id: Long): Flow<Boolean?>

    /** The novel as it is stored, again whenever that changes. */
    @Query("SELECT * FROM novels WHERE id = :id")
    fun observe(id: Long): Flow<NovelEntity?>

    @Query("SELECT * FROM novels WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<Long>): List<NovelEntity>

    @Query("SELECT * FROM novels WHERE sourceId = :sourceId AND url = :url")
    suspend fun getBySourceUrl(sourceId: Long, url: String): NovelEntity?

    /** The URLs of local EPUBs that are keyed by their file. */
    @Query("SELECT url FROM novels WHERE sourceId = 0 AND url LIKE 'epub:sha256:%'")
    suspend fun getKeyedEpubUrls(): List<String>

    /** Local EPUBs with this title from before a book was keyed by its file: `epub:<random>`. */
    @Query("""
        SELECT * FROM novels WHERE sourceId = 0 AND title = :title
          AND url LIKE 'epub:%' AND url NOT LIKE 'epub:sha256:%'
    """)
    suspend fun getUnkeyedEpubs(title: String): List<NovelEntity>

    /** TXT books imported before books were keyed by their file, under a random key. */
    @Query("""
        SELECT * FROM novels WHERE sourceId = 0 AND title = :title
          AND url LIKE 'txt:%' AND url NOT LIKE 'txt:sha256:%'
    """)
    suspend fun getUnkeyedTxts(title: String): List<NovelEntity>

    /** Membership writes must not copy stale metadata or modify categories/progress. */
    @Query("UPDATE novels SET favorite = :inLibrary WHERE sourceId = :sourceId AND url = :url")
    suspend fun setLibraryMembership(sourceId: Long, url: String, inLibrary: Boolean): Int

    /** See `LibraryRemoval`. Everything the user set stays on the row. */
    @Query(LEAVE_LIBRARY)
    suspend fun leaveLibrary(ids: List<Long>, now: Long)

    @Query(RETURN_TO_LIBRARY)
    suspend fun returnToLibrary(ids: List<Long>)

    @Query("UPDATE novels SET status = :status WHERE id = :id AND status != :status")
    suspend fun setSourceStatus(id: Long, status: Int)

    @Upsert
    suspend fun upsert(novel: NovelEntity): Long

    /** Re-keys a novel's source identity. Used by the one-time source-id migration. */
    @Query("UPDATE novels SET sourceId = :sourceId WHERE id = :id")
    suspend fun updateSourceId(id: Long, sourceId: Long)

    @Query("UPDATE novels SET chapterSortOrder = :order WHERE id = :id")
    suspend fun updateChapterSort(id: Long, order: Int)

    @Query("""
        UPDATE novels SET categoryId = :categoryId WHERE id = :id AND favorite = 1
        AND (:unlocked OR categoryId IS NULL OR categoryId NOT IN (SELECT id FROM categories WHERE isHidden))
    """)
    suspend fun moveFavorite(id: Long, categoryId: Long?, unlocked: Boolean)

    @Query("UPDATE novels SET categoryId = :categoryId WHERE id = :id")
    suspend fun updateCategory(id: Long, categoryId: Long?)

    @Query("UPDATE novels SET categoryId = NULL WHERE categoryId = :categoryId")
    suspend fun clearCategory(categoryId: Long)

    @Query("UPDATE novels SET readerTextAlign = :align WHERE id = :id")
    suspend fun updateReaderTextAlign(id: Long, align: Int)

    @Query("UPDATE novels SET lastReadAt = :timestamp WHERE id = :id")
    suspend fun updateLastReadAt(id: Long, timestamp: Long)

    /** Bump the browse access time so re-opening a cached novel extends its prune TTL. */
    @Query("UPDATE novels SET lastAccessedAt = :timestamp WHERE id = :id")
    suspend fun touchAccessed(id: Long, timestamp: Long)

    @Query("UPDATE novels SET notifyOnNewChapters = :value WHERE id = :id")
    suspend fun updateNotifyOnNewChapters(id: Long, value: Boolean)

    @Query("UPDATE novels SET notifyOnNewLockedChapters = :value WHERE id = :id")
    suspend fun updateNotifyOnNewLockedChapters(id: Long, value: Boolean)

    @Query("UPDATE novels SET autoDownloadNewChapters = :value WHERE id = :id")
    suspend fun updateAutoDownloadNewChapters(id: Long, value: Boolean)

    /** Write the user's 1–10 rating. Pass null to clear it (back to unrated). */
    @Query("UPDATE novels SET userRating = :rating WHERE id = :id")
    suspend fun updateUserRating(id: Long, rating: Int?)

    /** Write the per-field metadata overrides (#152). A null clears that field's override. */
    @Query("""
        UPDATE novels SET
            overrideTitle = :title,
            overrideAuthor = :author,
            overrideDescription = :description,
            overrideStatus = :status,
            overrideGenres = :genres
        WHERE id = :id
    """)
    suspend fun updateMetadataOverrides(
        id: Long,
        title: String?,
        author: String?,
        description: String?,
        status: Int?,
        genres: String?,
    )

    /** Write the cover override (#151). Pass both null to reset to the source cover. */
    @Query("UPDATE novels SET customCoverPath = :path, customCoverUrl = :url WHERE id = :id")
    suspend fun updateCustomCover(id: Long, path: String?, url: String?)

    @Query("""
        SELECT n.id FROM novels n
        LEFT JOIN categories c ON c.id = n.categoryId
        WHERE (n.notifyOnNewChapters = 1 OR n.notifyOnNewLockedChapters = 1)
          AND (:excludeHidden = 0 OR IFNULL(c.isHidden, 0) = 0)
    """)
    fun getSubscribedNovelIds(excludeHidden: Boolean): Flow<List<Long>>

    @Delete
    suspend fun delete(novel: NovelEntity)
}
