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

    @Query("""
        SELECT COUNT(*) FROM update_issues ui
        INNER JOIN novels n ON n.id = ui.novelId
        LEFT JOIN categories c ON c.id = n.categoryId
        WHERE :excludeHidden = 0 OR IFNULL(c.isHidden, 0) = 0
    """)
    fun count(excludeHidden: Boolean): Flow<Int>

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
     * Replaces any existing issue for the novel, keeping exactly one row per novel. The same
     * problem keeps its count and stays dismissed.
     */
    @Transaction
    suspend fun setIssue(issue: UpdateIssueEntity) = replace(issue, addFailures = 0)

    /** [setIssue] for a library update that failed: the same problem counts one more. */
    @Transaction
    suspend fun recordFailure(issue: UpdateIssueEntity) = replace(issue, addFailures = 1)

    private suspend fun replace(issue: UpdateIssueEntity, addFailures: Int) {
        val same = getForNovel(issue.novelId)
            ?.takeIf { updateProblemFor(it.message) == updateProblemFor(issue.message) }
        clearForNovel(issue.novelId)
        insert(
            if (same == null) issue
            else issue.copy(failures = same.failures + addFailures, dismissed = same.dismissed),
        )
    }
}
