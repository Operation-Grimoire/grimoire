package io.grimoire.app.ui.screen.tasks

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import io.grimoire.app.R

/** The stored [summary] of a finished task as text to show. Never shows an exception. */
@Composable
internal fun localizedTaskSummary(summary: String, success: Boolean): String =
    when (val result = parseTaskSummary(summary)) {
        is TaskSummary.Downloads -> listOfNotNull(
            pluralStringResource(R.plurals.tasks_downloaded_summary, result.downloaded, result.downloaded),
            result.failed.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.tasks_failed_count, it, it) },
        ).joinToString(", ")
        is TaskSummary.LibraryUpdate -> listOfNotNull(
            pluralStringResource(R.plurals.tasks_new_chapters, result.newChapters, result.newChapters),
            result.warnings.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.tasks_warning_count, it, it) },
            result.errors.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.tasks_error_count, it, it) },
        ).joinToString(", ")
        is TaskSummary.Other -> stringResource(
            when {
                success -> R.string.status_completed
                result.cause == TaskFailure.OFFLINE -> R.string.tasks_error_offline
                result.cause == TaskFailure.TIMED_OUT -> R.string.tasks_error_timed_out
                else -> R.string.tasks_error_unknown
            },
        )
    }
