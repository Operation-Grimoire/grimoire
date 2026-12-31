package io.grimoire.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import io.grimoire.app.data.libraryupdate.ChapterNotice
import io.grimoire.app.data.local.entity.LibraryUpdateEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface LibraryUpdateDao {
    // The LEFT JOIN keeps rows whose novel is in the default category (categoryId = NULL)
    // visible regardless of :excludeHidden, matching the LibraryScreen filter semantics.
    @Query("""
        $UPDATE_TARGETS
        SELECT lu.id,lu.novelId,lu.sourcePackage,lu.novelUrl,lu.novelTitle,lu.novelThumbnailUrl,lu.chapterUrl,
               lu.chapterName,lu.chapterNumber,lu.foundAt,lu.locked,lu.unlockedFromLocked,t.target AS chapterId
        FROM library_updates lu JOIN targets t ON t.eventId=lu.id
        INNER JOIN novels n ON n.id = lu.novelId
        LEFT JOIN categories c ON c.id = n.categoryId
        WHERE :excludeHidden = 0 OR IFNULL(c.isHidden, 0) = 0
        ORDER BY lu.foundAt DESC, lu.id DESC
    """)
    fun getAll(excludeHidden: Boolean): Flow<List<LibraryUpdateEntity>>

    /** Unread chapters found after [foundAfter]. */
    fun count(excludeHidden: Boolean, foundAfter: Long = 0L): Flow<Int> = countBound(excludeHidden, foundAfter, false)

    /** [count] for novels with notifications on. */
    fun countSubscribed(excludeHidden: Boolean, foundAfter: Long = 0L): Flow<Int> = countBound(excludeHidden, foundAfter, true)

    @Query(BOUND_COUNT)
    fun countBound(excludeHidden: Boolean, foundAfter: Long, subscribed: Boolean): Flow<Int>

    @Query("SELECT COALESCE(MAX(id), 0) FROM library_updates")
    suspend fun latestId(): Long

    @Query("SELECT id, novelId, locked FROM library_updates WHERE id > :after ORDER BY id")
    suspend fun noticesAfter(after: Long): List<ChapterNotice>

    @Insert
    suspend fun insertAll(entries: List<LibraryUpdateEntity>)

    @Query(MOVE_UPDATES)
    suspend fun moveBound(book: Long, row: Long, from: String, to: String): Int

    @Query("DELETE FROM library_updates WHERE " + VISIBLE_UPDATE)
    suspend fun clearAll(unlocked: Boolean)

    @Query("DELETE FROM library_updates WHERE id IN (:ids) AND " + VISIBLE_UPDATE)
    suspend fun deleteByIds(ids: List<Long>, unlocked: Boolean)
}

private const val VISIBLE_UPDATE =
    "(:unlocked OR novelId NOT IN (SELECT n.id FROM novels n JOIN categories c ON c.id = n.categoryId WHERE c.isHidden))"

// Start from the much smaller event log. Otherwise SQLite can scan the entire library to avoid DISTINCT sorting.
// A row with more than one event contributes only once.
internal const val BOUND_COUNT = """
    $UPDATE_TARGETS
    SELECT COUNT(DISTINCT ch.id) FROM library_updates u JOIN targets t ON t.eventId=u.id
    CROSS JOIN chapters ch ON ch.id=t.target AND ch.novelId=u.novelId AND ch.url=u.chapterUrl
    JOIN novels n ON n.id=ch.novelId LEFT JOIN categories c ON c.id=n.categoryId
    WHERE u.foundAt>:foundAfter AND ch.read=0 AND ch.id NOT IN ($UNLISTED_CHAPTERS)
      AND (:excludeHidden=0 OR IFNULL(c.isHidden,0)=0)
      AND (:subscribed=0 OR n.notifyOnNewChapters=1 OR n.notifyOnNewLockedChapters=1)
"""
