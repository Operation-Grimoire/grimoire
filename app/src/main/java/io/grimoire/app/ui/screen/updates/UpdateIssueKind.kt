package io.grimoire.app.ui.screen.updates

import androidx.annotation.StringRes
import io.grimoire.app.R
import io.grimoire.app.data.libraryupdate.ISSUE_CHAPTER_LIST_CHANGED
import io.grimoire.app.data.libraryupdate.ISSUE_INCOMPLETE_DATA
import io.grimoire.app.data.libraryupdate.ISSUE_NO_CHAPTERS
import io.grimoire.app.data.libraryupdate.ISSUE_SOURCE_MISSING
import io.grimoire.app.data.libraryupdate.ISSUE_SOURCE_PAUSED
import io.grimoire.app.data.libraryupdate.UpdateFailure
import io.grimoire.app.data.libraryupdate.isManyChaptersIssue
import io.grimoire.app.data.libraryupdate.updateFailureFromStored

/**
 * What a stored update issue is about, derived from its message — the entity
 * predates any kind column, and the messages are already stable strings the
 * screen matches on for localization. Drives which action a row offers.
 */
internal enum class UpdateIssueKind {
    /** The novel's extension isn't installed — fix is installing it. */
    SOURCE_MISSING,

    /** A Cloudflare challenge blocked the refresh — fix is solving it in the WebView. */
    CLOUDFLARE,

    /** Anything else (transient network/parse trouble) — fix is retrying. */
    OTHER,
}

internal fun issueKindFor(message: String): UpdateIssueKind = when {
    message == ISSUE_SOURCE_MISSING -> UpdateIssueKind.SOURCE_MISSING
    // The stored code, and the exception names older versions stored, share the prefix.
    message.startsWith(UpdateFailure.BLOCKED.code) -> UpdateIssueKind.CLOUDFLARE
    else -> UpdateIssueKind.OTHER
}

/** The text for a stored [message]. Never the stored text itself, which is not for users. */
@StringRes
internal fun issueTextFor(message: String): Int = when {
    message == ISSUE_SOURCE_MISSING -> R.string.update_issue_source_missing
    message == ISSUE_NO_CHAPTERS -> R.string.update_issue_no_chapters
    message == ISSUE_SOURCE_PAUSED -> R.string.error_source_not_available
    message == ISSUE_CHAPTER_LIST_CHANGED -> R.string.update_issue_chapter_list_changed
    message == ISSUE_INCOMPLETE_DATA -> R.string.update_issue_incomplete_data
    isManyChaptersIssue(message) -> R.string.update_issue_many_chapters
    else -> when (updateFailureFromStored(message)) {
        UpdateFailure.NO_CONNECTION -> R.string.update_issue_no_connection
        UpdateFailure.BLOCKED -> R.string.update_issue_blocked
        UpdateFailure.NOT_RESPONDING -> R.string.update_issue_not_responding
        UpdateFailure.UNREADABLE -> R.string.update_issue_unreadable
    }
}
