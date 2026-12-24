package io.grimoire.app.data.local.dao

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import io.grimoire.app.data.libraryupdate.updateProblemFor
import io.grimoire.app.data.local.entity.UpdateIssueEntity
import kotlinx.coroutines.flow.Flow

/** An update problem with the source of its novel, which the problem can't name once it is uninstalled. */
data class SourceUpdateIssue(@Embedded val issue: UpdateIssueEntity, val sourceId: Long)

@Dao
interface UpdateIssueDao {
    /** Problems not dismissed, of library novels that still get updates. */
    @Query(OPEN_ISSUES_QUERY)
    fun getAll(excludeHidden: Boolean): Flow<List<UpdateIssueEntity>>

    /** [getAll] with the source of each novel. */
    @Query(OPEN_ISSUES_WITH_SOURCE_QUERY)
    fun getAllWithSource(excludeHidden: Boolean): Flow<List<SourceUpdateIssue>>

    @Query("SELECT * FROM update_issues WHERE novelId = :novelId")
    suspend fun getForNovel(novelId: Long): UpdateIssueEntity?

    @Insert
    suspend fun insert(issue: UpdateIssueEntity)

    @Query("DELETE FROM update_issues WHERE novelId = :novelId")
    suspend fun clearForNovel(novelId: Long)

    /** Drops the problems of novels that left the library or are Completed: no update will clear those. */
    @Query(CLEAR_ISSUES_OF_NOVELS_NOT_UPDATED_QUERY)
    suspend fun clearForNovelsNotUpdated()

    /** Hides the problem until the novel updates cleanly or has a different one. */
    @Query("UPDATE update_issues SET dismissed = 1 WHERE novelId = :novelId")
    suspend fun dismiss(novelId: Long)

    @Transaction
    suspend fun dismissAll(novelIds: List<Long>) = novelIds.forEach { dismiss(it) }

    /**
     * Stores what a try by hand ran into. Only library updates count, so the failures in a row
     * stay as they are. If the new problem would not warn yet and the stored one does, the stored
     * one stays: the novel still doesn't update, and the user must not lose sight of that.
     */
    @Transaction
    suspend fun setIssue(issue: UpdateIssueEntity) {
        val stored = getForNovel(issue.novelId)
        val next = issue.after(stored, addFailures = 0)
        if (stored != null && stored.warns() && next.fails() && !next.warns()) return
        replace(next)
    }

    /** Stores why a library update failed for the novel: one more failure in a row. */
    @Transaction
    suspend fun recordFailure(issue: UpdateIssueEntity) =
        replace(issue.after(getForNovel(issue.novelId), addFailures = 1))

    /** Keeps exactly one row per novel. */
    private suspend fun replace(issue: UpdateIssueEntity) {
        clearForNovel(issue.novelId)
        insert(issue)
    }
}

/** This problem following [stored]: failures count on whatever their reason, only the same problem stays dismissed. */
private fun UpdateIssueEntity.after(stored: UpdateIssueEntity?, addFailures: Int) = copy(
    failures = (stored?.takeIf { it.fails() }?.failures ?: 0) + addFailures,
    dismissed = stored != null && stored.dismissed && updateProblemFor(stored.message) == updateProblemFor(message),
)

/** Whether the novel didn't update, rather than updated with a remark. */
private fun UpdateIssueEntity.fails() = updateProblemFor(message).warnsAfter != null

private fun UpdateIssueEntity.warns() = !dismissed && updateProblemFor(message).needsAttention(failures)
