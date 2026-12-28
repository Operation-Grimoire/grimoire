package io.grimoire.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ReadingHistoryDao {
    @Query(READING_HISTORY_QUERY)
    fun getAll(excludeHidden: Boolean): Flow<List<ReadingHistoryEntity>>

    @Query("SELECT * FROM reading_history WHERE novelId = :novelId AND $HISTORY_LISTED ORDER BY openedAt DESC, id DESC LIMIT 1")
    fun latestForNovel(novelId: Long): Flow<ReadingHistoryEntity?>

    /** When the user last opened a chapter outside Incognito, or null if History is empty. */
    @Query(LAST_OPENED_QUERY)
    fun lastOpenedAt(excludeHidden: Boolean): Flow<Long?>

    @Query("SELECT id FROM reading_history WHERE sourcePackage=:source AND novelUrl=:novel AND chapterUrl=:chapter")
    suspend fun existingId(source: String, novel: String, chapter: String): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: ReadingHistoryEntity)

    @Transaction
    suspend fun refresh(entry: ReadingHistoryEntity) {
        val id = existingId(entry.sourcePackage, entry.novelUrl, entry.chapterUrl) ?: 0L
        // Keep the ID carried by a History selection even if an accepted reopen runs first.
        upsert(entry.copy(id = id))
    }

    /** A book that was re-keyed keeps its history. */
    @Query("""
        UPDATE OR REPLACE reading_history SET novelUrl = :toNovel, chapterUrl = :toChapter
        WHERE sourcePackage = :source AND novelUrl = :novel AND chapterUrl = :chapter
    """)
    suspend fun rekey(source: String, novel: String, chapter: String, toNovel: String, toChapter: String)

    @Query("""
        UPDATE reading_history SET chapterName = :name
        WHERE sourcePackage = :source AND novelUrl = :novel AND chapterUrl = :chapter
    """)
    suspend fun rename(source: String, novel: String, chapter: String, name: String)

    @Query(HISTORY_ADDRESSES_QUERY)
    suspend fun chapterAddresses(novelId: Long, source: String, novel: String): List<HistoryAddress>

    @Query(DELETE_OLDER_HISTORY)
    suspend fun deleteIfOlder(id: Long, than: String)

    @Query(MOVE_HISTORY)
    suspend fun moveChapter(id: Long, to: String)

    /** Chapters that got another address keep their entries. Of two entries for one chapter, the later stays. */
    @Transaction
    suspend fun moveChapters(novelId: Long, source: String, novel: String, moves: Map<String, String>) {
        for (entry in chapterAddresses(novelId, source, novel)) {
            val to = moves[entry.chapterUrl] ?: continue
            deleteIfOlder(entry.id, than = to)
            moveChapter(entry.id, to)
        }
    }

    @Query("DELETE FROM reading_history WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    @Transaction
    suspend fun deleteSelected(ids: List<Long>) {
        for (group in ids.chunked(999)) deleteByIds(group)
    }

    @Query("DELETE FROM reading_history")
    suspend fun clearAll()
}

/** Which chapter an entry of History is of. */
data class HistoryAddress(val id: Long, val chapterUrl: String)
