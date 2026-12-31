package io.grimoire.app.ui.screen.browse

import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.Alignment
import androidx.compose.material3.FilledTonalButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.extension.InstallState
import io.grimoire.ui.component.sheet.SheetSwitchRow
import io.grimoire.ui.component.sheet.SheetTitle

/** What to do when library updates find new chapters of this novel. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NewChaptersSheet(
    notifyNew: Boolean,
    onNotifyNew: (Boolean) -> Unit,
    notifyLocked: Boolean,
    onNotifyLocked: (Boolean) -> Unit,
    autoDownload: Boolean,
    onAutoDownload: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.navigationBarsPadding().padding(bottom = 16.dp)) {
            SheetTitle(stringResource(R.string.novel_new_chapters_title))
            SheetSwitchRow(
                title = stringResource(R.string.novel_notify_new),
                checked = notifyNew,
                onCheckedChange = onNotifyNew,
            )
            SheetSwitchRow(
                title = stringResource(R.string.novel_notify_locked),
                checked = notifyLocked,
                onCheckedChange = onNotifyLocked,
            )
            SheetSwitchRow(
                title = stringResource(R.string.novel_auto_download_new),
                checked = autoDownload,
                onCheckedChange = onAutoDownload,
            )
        }
    }
}

/** Offers the one step that brings back a source whose extension is gone. */
@Composable
internal fun MissingSourceDialog(
    sourceName: String?,
    canInstall: Boolean,
    installState: InstallState?,
    onInstall: () -> Unit,
    onOpenExtensions: () -> Unit,
    onDismiss: () -> Unit,
) {
    val installing = installState.isRunning()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.novel_source_missing_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    sourceName?.let { stringResource(R.string.novel_source_missing_message, it) }
                        ?: stringResource(R.string.novel_source_missing_generic),
                )
                if (installing) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else if (installState is InstallState.Error) {
                    Text(
                        installState.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            if (canInstall) {
                TextButton(enabled = !installing, onClick = onInstall) { Text(stringResource(R.string.action_install)) }
            } else {
                TextButton(onClick = onOpenExtensions) { Text(stringResource(R.string.action_open_extensions)) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
        },
    )
}

private fun InstallState?.isRunning() = this is InstallState.Queued || this is InstallState.Downloading ||
    this is InstallState.Verifying || this is InstallState.Installing

/** Stands where the chapters would be: why there are none, and the way to them. */
@Composable
internal fun MissingSourceChapters(
    sourceName: String?,
    canInstall: Boolean,
    installState: InstallState?,
    onInstall: () -> Unit,
    onOpenExtensions: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val installing = installState.isRunning()
    Column(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
    ) {
        Text(
            sourceName?.let { stringResource(R.string.novel_source_missing_chapters, it) }
                ?: stringResource(R.string.novel_source_missing_chapters_generic),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (installing) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else if (installState is InstallState.Error) {
            Text(installState.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        FilledTonalButton(enabled = !installing, onClick = if (canInstall) onInstall else onOpenExtensions) {
            Text(stringResource(if (canInstall) R.string.action_install else R.string.action_open_extensions))
        }
    }
}

/**
 * A chapter the source hasn't unlocked. Signed out, signing in may be enough; signed in,
 * it has to be unlocked on the source's website.
 */
@Composable
internal fun LockedChapterDialog(
    sourceName: String,
    signedIn: Boolean,
    onSignIn: () -> Unit,
    onOpenWebsite: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.novel_locked_title, sourceName)) },
        confirmButton = {
            TextButton(onClick = if (signedIn) onOpenWebsite else onSignIn) {
                Text(stringResource(if (signedIn) R.string.action_open_in_webview else R.string.novel_log_in))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
        },
    )
}

@Composable
internal fun ConfirmMigrationDialog(
    matchCount: Int,
    fromTitle: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.novel_migrate_confirm_title)) },
        text = {
            Text(
                stringResource(
                    R.string.novel_migrate_summary,
                    if (matchCount > 0) {
                        pluralStringResource(R.plurals.novel_migrate_matched_chapters, matchCount, matchCount)
                    } else {
                        stringResource(R.string.novel_migrate_no_matches)
                    },
                    fromTitle,
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(R.string.novel_migrate_action)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
internal fun MigrationFailedDialog(message: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.novel_migrate_failed)) },
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_ok)) }
        },
    )
}
