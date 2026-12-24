package io.grimoire.app.data.libraryupdate

import io.grimoire.app.data.local.dao.UpdateIssueDao
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

/** Which update problems the user is told about on More and at the top of Updates. */
@Singleton
class UpdateProblems @Inject constructor(private val updateIssueDao: UpdateIssueDao) {

    /** How many novels need attention. More and Updates show the same number. */
    fun needingAttention(excludeHidden: Boolean): Flow<Int> =
        // Counts every problem until slice 3 of the More page rework decides which ones matter.
        updateIssueDao.count(excludeHidden)
}
