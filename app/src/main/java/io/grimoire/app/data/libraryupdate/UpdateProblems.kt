package io.grimoire.app.data.libraryupdate

import io.grimoire.app.data.local.dao.UpdateIssueDao
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What kept a novel from updating.
 *
 * @property warnsAfter how many failed updates in a row it takes to warn the user, or null for a
 * problem that is only listed. Problems that only the user can fix warn at once.
 */
internal enum class UpdateProblem(val warnsAfter: Int?) {
    SOURCE_MISSING(1),

    /** The website wants a browser check. */
    BLOCKED(1),
    NO_CONNECTION(3),
    NOT_RESPONDING(3),
    UNREADABLE(3),
    NO_CHAPTERS(3),
    CHAPTERS_GONE(3),
    MANY_CHAPTERS(null),

    /** No longer recorded, but versions before database 41 did. */
    INCOMPLETE_DATA(null),
    ;

    fun needsAttention(failures: Int): Boolean = warnsAfter != null && failures >= warnsAfter
}

/** The problem behind a stored message, which may come from an older version. */
internal fun updateProblemFor(message: String): UpdateProblem = when {
    message == ISSUE_SOURCE_MISSING -> UpdateProblem.SOURCE_MISSING
    message == ISSUE_NO_CHAPTERS -> UpdateProblem.NO_CHAPTERS
    message == ISSUE_CHAPTER_LIST_CHANGED -> UpdateProblem.CHAPTERS_GONE
    message == ISSUE_INCOMPLETE_DATA -> UpdateProblem.INCOMPLETE_DATA
    // Paused because its source failed on other novels. Which novels of a source fail by
    // themselves and which are skipped can differ between updates, so both are one problem.
    message == ISSUE_SOURCE_PAUSED -> UpdateProblem.NOT_RESPONDING
    isManyChaptersIssue(message) -> UpdateProblem.MANY_CHAPTERS
    else -> when (updateFailureFromStored(message)) {
        UpdateFailure.NO_CONNECTION -> UpdateProblem.NO_CONNECTION
        UpdateFailure.BLOCKED -> UpdateProblem.BLOCKED
        UpdateFailure.NOT_RESPONDING -> UpdateProblem.NOT_RESPONDING
        UpdateFailure.UNREADABLE -> UpdateProblem.UNREADABLE
    }
}

/** Which update problems the user is told about on More and at the top of Updates. */
@Singleton
class UpdateProblems @Inject constructor(private val updateIssueDao: UpdateIssueDao) {

    /** How many novels need attention. More and Updates show the same number. */
    fun needingAttention(excludeHidden: Boolean): Flow<Int> = updateIssueDao.getAll(excludeHidden)
        .map { issues -> issues.count { updateProblemFor(it.message).needsAttention(it.failures) } }
        .distinctUntilChanged()
}
