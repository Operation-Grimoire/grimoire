package io.grimoire.app.ui.screen.updates

import androidx.annotation.StringRes
import io.grimoire.app.R
import io.grimoire.app.data.libraryupdate.UpdateProblem

/** What the user reads about a problem. The stored message is not for users. */
@get:StringRes
internal val UpdateProblem.text: Int
    get() = when (this) {
        UpdateProblem.SOURCE_MISSING -> R.string.update_issue_source_missing
        UpdateProblem.BLOCKED -> R.string.update_issue_blocked
        UpdateProblem.NO_CONNECTION -> R.string.update_issue_no_connection
        UpdateProblem.NOT_RESPONDING -> R.string.update_issue_not_responding
        UpdateProblem.UNREADABLE -> R.string.update_issue_unreadable
        UpdateProblem.NO_CHAPTERS -> R.string.update_issue_no_chapters
        UpdateProblem.CHAPTERS_GONE -> R.string.update_issue_chapter_list_changed
        UpdateProblem.CHAPTERS_UNRECOGNISED -> R.string.update_issue_chapters_unrecognised
        UpdateProblem.MANY_CHAPTERS -> R.string.update_issue_many_chapters
        UpdateProblem.INCOMPLETE_DATA -> R.string.update_issue_incomplete_data
    }
