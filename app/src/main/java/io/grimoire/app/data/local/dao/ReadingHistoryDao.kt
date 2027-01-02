package io.grimoire.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ReadingHistoryDao {
    /** Without its saved text (status 3, 5, 6 or 7) an entry of an import has no `chapterId`: it leads to the page of the book. */
    @Query("""
        WITH events AS (SELECT id,novelId,novelUrl,chapterUrl,chapterId FROM reading_history $EVENT_OWNERS
        SELECT h.id,h.sourcePackage,h.novelId,h.novelUrl,h.novelTitle,h.novelThumbnailUrl,
               h.chapterUrl,h.chapterName,h.chapterNumber,h.openedAt,c.id AS chapterId
        FROM reading_history h JOIN targets t ON t.eventId=h.id
        LEFT JOIN chapters c ON c.id=t.target AND c.novelId=h.novelId
            AND c.url=h.chapterUrl AND c.id NOT IN ($UNLISTED_CHAPTERS)
            AND (h.sourcePackage!='$LOCAL_PKG' OR c.downloadStatus IN (3,5,6,7))
        WHERE $HISTORY_SHOWN ORDER BY h.openedAt DESC
    """)
    fun getAll(excludeHidden: Boolean): Flow<List<ReadingHistoryEntity>>

    @Query("SELECT * FROM reading_history WHERE novelId = :novelId AND $HISTORY_LISTED AND chapterId IN (SELECT id FROM chapters WHERE novelId=:novelId) ORDER BY openedAt DESC, id DESC LIMIT 1")
    fun latestForNovel(novelId: Long): Flow<ReadingHistoryEntity?>

    /** When the user last opened a chapter outside Incognito, or null if History is empty. */
    @Query(LAST_OPENED_QUERY)
    fun lastOpenedAt(excludeHidden: Boolean): Flow<Long?>

    @Query("""
        SELECT id FROM reading_history
        WHERE (novelId=:book AND chapterId=:row)
           OR (sourcePackage=:source AND novelUrl=:novel AND chapterUrl=:chapter AND (
               (:row IS NULL AND chapterId IS NULL) OR (
                   :row IS NOT NULL AND (novelId=:book OR novelId IS NULL)
                   AND (chapterId IS NULL OR NOT EXISTS (SELECT 1 FROM chapters WHERE id=reading_history.chapterId))
                   AND (SELECT COUNT(*) FROM chapters WHERE novelId=:book AND url=:chapter)=1
                   AND trim(:chapter)!='' AND substr(ltrim(:chapter),1,1)!='#'
                   AND NOT EXISTS (SELECT 1 FROM chapter_addresses a JOIN novels n
                       ON n.sourceId=a.sourceId AND n.url=a.novelUrl WHERE n.id=:book AND a.book=0
                       AND a.url=:chapter AND (a.permanent IS NOT NULL OR a.doubted OR a.verifying))
               )))
        ORDER BY (chapterId IS :row) DESC, openedAt DESC, id DESC LIMIT 1
    """)
    suspend fun existingId(source: String, novel: String, chapter: String, book: Long?, row: Long?): Long?

    @Query("SELECT EXISTS(SELECT 1 FROM chapters WHERE id=:row AND novelId=:book AND url=:url)")
    suspend fun current(row: Long, book: Long, url: String): Boolean

    @Query(MOVE_HISTORY)
    suspend fun moveBound(book: Long, row: Long, from: String, to: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: ReadingHistoryEntity)

    @Transaction
    suspend fun refresh(entry: ReadingHistoryEntity) {
        if (entry.chapterId != null && !current(entry.chapterId, entry.novelId ?: return, entry.chapterUrl)) return
        val id = existingId(entry.sourcePackage, entry.novelUrl, entry.chapterUrl, entry.novelId, entry.chapterId) ?: 0L
        // Keep the ID carried by a History selection even if an accepted reopen runs first.
        upsert(entry.copy(id = id))
    }

    /** A book that was re-keyed keeps its history. */
    @Query("""
        UPDATE OR REPLACE reading_history SET novelUrl=:toNovel, chapterUrl=:toChapter, novelId=:book, chapterId=:owner
        WHERE sourcePackage = :source AND novelUrl = :novel AND chapterUrl = :chapter
    """)
    suspend fun rekey(source: String, novel: String, chapter: String, toNovel: String, toChapter: String, book: Long, owner: Long)

    @Query("""
        UPDATE reading_history SET chapterName = :name
        WHERE sourcePackage = :source AND novelUrl = :novel AND chapterUrl = :chapter
    """)
    suspend fun rename(source: String, novel: String, chapter: String, name: String)

    @Query("DELETE FROM reading_history WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    @Transaction
    suspend fun deleteSelected(ids: List<Long>) {
        for (group in ids.chunked(999)) deleteByIds(group)
    }

    @Query("DELETE FROM reading_history")
    suspend fun clearAll()
}
