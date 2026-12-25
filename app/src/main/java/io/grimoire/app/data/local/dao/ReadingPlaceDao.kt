package io.grimoire.app.data.local.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.SkipQueryVerification
import io.grimoire.app.data.local.entity.KeptPlaceEntity
import io.grimoire.app.data.sync.LibraryMirror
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

    /**
     * The user marked the chapter where everybody may know. If its mark was for this device alone
     * until now, it no longer is, and sync hears of it.
     */
    @Query(RELEASE_MARK)
    suspend fun release(chapterId: Long)

    /** Whether the time of the chapter's first read is for this device alone. */
    @Query("SELECT COUNT(*) FROM read_requests WHERE chapterId = :chapterId AND onlyHere = ${LibraryMirror.ONLY_HERE_DATED}")
    suspend fun hasPrivateFirstRead(chapterId: Long): Int

    @Query("DELETE FROM read_requests WHERE chapterId = :chapterId")
    suspend fun clearRequest(chapterId: Long)

    /** Call it after the chapter is written. Without sync nothing can disagree, so nothing is kept. */
    @SkipQueryVerification
    @Query(REQUEST_READ)
    suspend fun requestRead(chapterId: Long, read: Boolean, at: Long)
}

internal const val RELEASE_MARK = "UPDATE read_requests SET onlyHere = 0 WHERE chapterId = :chapterId AND onlyHere > 0"

/** `sync_state` is not one of Room's tables. */
internal const val REQUEST_READ =
    "INSERT OR REPLACE INTO read_requests (chapterId, read, at) SELECT :chapterId, :read, :at WHERE EXISTS (SELECT 1 FROM sync_state)"
