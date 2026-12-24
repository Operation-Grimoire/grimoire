package io.grimoire.app.data.local.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.SkipQueryVerification
import io.grimoire.app.data.local.entity.KeptPlaceEntity
import kotlinx.coroutines.flow.Flow

/** What this device keeps for the reader and never syncs. The library mirror writes most of it. */
@Dao
interface ReadingPlaceDao {
    /** What the reader of a chapter is offered, while the chapter's own place and mark leave it standing. */
    @Query("SELECT * FROM kept_places WHERE chapterId = :chapterId")
    fun offer(chapterId: Long): Flow<KeptPlaceEntity?>

    /** The reader answered. */
    @Query("DELETE FROM kept_places WHERE chapterId = :chapterId")
    suspend fun forget(chapterId: Long)

    /** Call it after the chapter is written. Without sync nothing can disagree, so nothing is kept. */
    @SkipQueryVerification
    @Query(REQUEST_READ)
    suspend fun requestRead(chapterId: Long, read: Boolean, at: Long)
}

/** `sync_state` is not one of Room's tables. */
internal const val REQUEST_READ =
    "INSERT OR REPLACE INTO read_requests (chapterId, read, at) SELECT :chapterId, :read, :at WHERE EXISTS (SELECT 1 FROM sync_state)"
