package io.grimoire.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import io.grimoire.app.data.libraryupdate.ChapterNotice
import io.grimoire.app.data.local.entity.LibraryUpdateEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface LibraryUpdateDao {
    // The LEFT JOIN keeps rows whose novel is in the default category (categoryId = NULL)
    // visible regardless of :excludeHidden, matching the LibraryScreen filter semantics.
    @Query("""
        SELECT lu.* FROM library_updates lu
        INNER JOIN novels n ON n.id = lu.novelId
        LEFT JOIN categories c ON c.id = n.categoryId
        WHERE :excludeHidden = 0 OR IFNULL(c.isHidden, 0) = 0
        ORDER BY lu.foundAt DESC, lu.id DESC
    """)
    fun getAll(excludeHidden: Boolean): Flow<List<LibraryUpdateEntity>>

    /** Unread chapters found after [foundAfter]. */
    @Query(NEW_CHAPTER_COUNT_QUERY)
    fun count(excludeHidden: Boolean, foundAfter: Long = 0L): Flow<Int>

    /** [count] for novels with notifications on. */
    @Query(SUBSCRIBED_NEW_CHAPTER_COUNT_QUERY)
    fun countSubscribed(excludeHidden: Boolean, foundAfter: Long = 0L): Flow<Int>

    @Query("SELECT COALESCE(MAX(id), 0) FROM library_updates")
    suspend fun latestId(): Long

    @Query("SELECT id, novelId, locked FROM library_updates WHERE id > :after ORDER BY id")
    suspend fun noticesAfter(after: Long): List<ChapterNotice>

    @Insert
    suspend fun insertAll(entries: List<LibraryUpdateEntity>)

    @Query(UPDATE_ADDRESSES_QUERY)
    suspend fun chapterUrls(novelId: Long): List<String>

    @Query(MOVE_UPDATES)
    suspend fun moveChapter(novelId: Long, from: String, to: String)

    /** Chapters that got another address keep their entries. */
    @Transaction
    suspend fun moveChapters(novelId: Long, moves: Map<String, String>) {
        for (from in chapterUrls(novelId)) moveChapter(novelId, from, moves[from] ?: continue)
    }

    @Query("DELETE FROM library_updates WHERE " + VISIBLE_UPDATE)
    suspend fun clearAll(unlocked: Boolean)

    @Query("DELETE FROM library_updates WHERE id IN (:ids) AND " + VISIBLE_UPDATE)
    suspend fun deleteByIds(ids: List<Long>, unlocked: Boolean)
}

private const val VISIBLE_UPDATE =
    "(:unlocked OR novelId NOT IN (SELECT n.id FROM novels n JOIN categories c ON c.id = n.categoryId WHERE c.isHidden))"
