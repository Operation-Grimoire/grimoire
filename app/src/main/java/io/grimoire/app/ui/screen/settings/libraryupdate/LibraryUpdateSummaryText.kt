package io.grimoire.app.ui.screen.settings.libraryupdate

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import io.grimoire.app.R

/** The stored [summary] of a finished library update as text to show. Never shows an exception. */
@Composable
internal fun localizedLibraryUpdateSummary(summary: String, success: Boolean): String =
    when (val result = parseLibraryUpdateSummary(summary)) {
        is LibraryUpdateSummary.Counts -> listOfNotNull(
            pluralStringResource(R.plurals.library_update_new_chapters, result.newChapters, result.newChapters),
            result.warnings.takeIf { it > 0 }
                ?.let { pluralStringResource(R.plurals.library_update_warning_count, it, it) },
            result.errors.takeIf { it > 0 }
                ?.let { pluralStringResource(R.plurals.library_update_error_count, it, it) },
        ).joinToString(", ")
        is LibraryUpdateSummary.Other -> stringResource(
            when {
                success -> R.string.status_completed
                result.cause == LibraryUpdateFailure.OFFLINE -> R.string.library_update_error_offline
                result.cause == LibraryUpdateFailure.TIMED_OUT -> R.string.library_update_error_timed_out
                else -> R.string.library_update_error_unknown
            },
        )
    }
