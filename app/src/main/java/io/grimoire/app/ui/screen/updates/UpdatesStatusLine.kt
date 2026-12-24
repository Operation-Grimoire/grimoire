package io.grimoire.app.ui.screen.updates

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.data.libraryupdate.LibraryUpdateProgress
import io.grimoire.ui.component.ReadProgressLine
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.KeyboardArrowRight
import io.grimoire.ui.icon.WarningAmber

/** What the line at the top of Updates is about. */
internal sealed interface UpdatesStatus {
    /** Nothing to say, so there is no line. */
    data object Quiet : UpdatesStatus

    data class Updating(val progress: LibraryUpdateProgress) : UpdatesStatus

    data class NotUpdating(val novels: Int) : UpdatesStatus
}

/** A running update may be fixing the problems, so its progress comes first. */
internal fun updatesStatus(progress: LibraryUpdateProgress?, novelsNotUpdating: Int): UpdatesStatus = when {
    progress != null -> UpdatesStatus.Updating(progress)
    novelsNotUpdating > 0 -> UpdatesStatus.NotUpdating(novelsNotUpdating)
    else -> UpdatesStatus.Quiet
}

/** The running update with Cancel, or how many novels aren't updating. Both are equally high. */
@Composable
internal fun UpdatesStatusLine(status: UpdatesStatus?, onCancel: () -> Unit, onOpenProblems: () -> Unit) {
    Column(Modifier.fillMaxWidth().animateContentSize()) {
        when (status) {
            is UpdatesStatus.Updating -> UpdateProgress(status.progress, onCancel)
            is UpdatesStatus.NotUpdating -> StatusRow(Modifier.clickable(role = Role.Button, onClick = onOpenProblems)) {
                Icon(AppIcons.WarningAmber, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                Text(
                    pluralStringResource(R.plurals.updates_not_updating, status.novels, status.novels),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    AppIcons.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(end = 12.dp),
                )
            }
            UpdatesStatus.Quiet, null -> Unit
        }
    }
}

@Composable
private fun UpdateProgress(progress: LibraryUpdateProgress, onCancel: () -> Unit) {
    Box {
        StatusRow {
            // Read as one: "Updating library, 12 / 40 novels". The line below repeats it.
            Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
                Text(stringResource(R.string.library_update_running), style = MaterialTheme.typography.bodyLarge)
                Text(
                    if (progress.total > 0) {
                        pluralStringResource(
                            R.plurals.library_update_novels_progress, progress.total, progress.done, progress.total,
                        )
                    } else stringResource(R.string.library_update_starting),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) }
        }
        ReadProgressLine(progress.fraction ?: 0f, description = null, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun StatusRow(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        modifier = modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        content = content,
    )
}
