package io.grimoire.app.data.local.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import androidx.room.Transaction
import io.grimoire.app.extension.repo.localAddresses
import io.grimoire.app.data.local.entity.RepoEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface RepoDao {
    @Query("SELECT * FROM repos ORDER BY addedAt ASC")
    fun getAllFlow(): Flow<List<RepoEntity>>

    @Query("SELECT * FROM repos WHERE enabled = 1 ORDER BY addedAt ASC")
    suspend fun getEnabled(): List<RepoEntity>

    @Query("SELECT * FROM repos ORDER BY addedAt ASC")
    suspend fun getAllOnce(): List<RepoEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(repo: RepoEntity): Long

    @Update(onConflict = OnConflictStrategy.IGNORE)
    suspend fun update(repo: RepoEntity): Int

    @Transaction
    suspend fun saveDistinct(repo: RepoEntity, beforeCommit: suspend () -> Unit = {}): Boolean {
        val rows = getAllOnce()
        val previous = rows.firstOrNull { it.id == repo.id }
        if (previous?.indexUrl != repo.indexUrl && localAddresses.duplicate(rows, repo.indexUrl, repo.id)) {
            return false
        }
        val saved = if (repo.id == 0L) insert(repo) != -1L else update(repo) == 1
        // Keep the Room write uncommitted until revocation succeeds. A rejected edit
        // (including a conflict with a backup import) must not invalidate the old row.
        if (saved) beforeCommit()
        return saved
    }

    @Delete
    suspend fun delete(repo: RepoEntity)
}
