package io.grimoire.app.ui.screen.browse

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.data.sync.BookFileProblem
import io.grimoire.app.data.sync.BookFileView
import io.grimoire.app.data.sync.BookTransfer
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.CloudDownload
import io.grimoire.ui.icon.CloudUpload

/** Whether Novel Detail has something to say about this imported book's file. */
internal fun bookLockerCardVisible(view: BookFileView): Boolean = when {
    view.cloudOnly || view.transfer != null -> true
    !view.syncing -> false
    view.inCloud || view.keptLocal -> view.local
    // Waiting for its upload: only where the account's locker takes files.
    else -> view.local && view.lockerEnabled == true
}

/**
 * An imported book's file and the Book Locker: a book that came from sync without its
 * file can be downloaded; one here shows whether it is uploaded, why not, and can leave
 * the cloud while every copy on a device stays.
 */
@Composable
internal fun BookLockerCard(
    view: BookFileView,
    onDownload: () -> Unit,
    onRemoveFromCloud: () -> Unit,
    onUploadAgain: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var confirmRemove by remember { mutableStateOf(false) }
    val transfer = view.transfer
    OutlinedCard(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when {
                transfer == BookTransfer.Downloading -> {
                    Line(stringResource(R.string.book_locker_downloading), download = true)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                transfer == BookTransfer.Uploading -> {
                    Line(stringResource(R.string.book_locker_uploading), download = false)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                view.cloudOnly -> {
                    Line(stringResource(R.string.book_locker_cloud_only), download = true)
                    (transfer as? BookTransfer.Failed)?.let { Problem(it.problem) }
                    if (view.syncing) {
                        Button(onClick = onDownload, modifier = Modifier.fillMaxWidth()) {
                            Icon(AppIcons.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(if (transfer is BookTransfer.Failed) R.string.book_locker_retry else R.string.book_locker_download))
                        }
                    } else {
                        Text(stringResource(R.string.book_locker_sign_in), style = MaterialTheme.typography.bodySmall)
                    }
                }
                transfer is BookTransfer.Failed -> {
                    Line(stringResource(R.string.book_locker_not_uploaded), download = false)
                    Problem(transfer.problem)
                    // A file the locker can never take is not offered again.
                    if (view.syncing && transfer.problem != BookFileProblem.TOO_LARGE && transfer.problem != BookFileProblem.BLOCKED) {
                        TextButton(onClick = onUploadAgain) { Text(stringResource(R.string.book_locker_retry)) }
                    }
                }
                view.inCloud -> {
                    Line(stringResource(R.string.book_locker_saved), download = false)
                    TextButton(onClick = { confirmRemove = true }) { Text(stringResource(R.string.book_locker_remove)) }
                }
                view.keptLocal -> {
                    Line(stringResource(R.string.book_locker_kept_local), download = false)
                    TextButton(onClick = onUploadAgain) { Text(stringResource(R.string.book_locker_upload)) }
                }
                else -> Line(stringResource(R.string.book_locker_waiting), download = false)
            }
        }
    }
    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text(stringResource(R.string.book_locker_remove_title)) },
            text = { Text(stringResource(R.string.book_locker_remove_text)) },
            confirmButton = {
                TextButton(onClick = { confirmRemove = false; onRemoveFromCloud() }) {
                    Text(stringResource(R.string.book_locker_remove))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemove = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

@Composable
private fun Line(text: String, download: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (download) AppIcons.CloudDownload else AppIcons.CloudUpload,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(12.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Problem(problem: BookFileProblem) {
    Text(
        stringResource(
            when (problem) {
                BookFileProblem.TOO_LARGE -> R.string.book_locker_error_too_large
                BookFileProblem.STORAGE_FULL -> R.string.book_locker_error_full
                BookFileProblem.BLOCKED -> R.string.book_locker_error_blocked
                BookFileProblem.UNAVAILABLE -> R.string.book_locker_error_unavailable
                BookFileProblem.NOT_FOUND -> R.string.book_locker_error_not_found
                BookFileProblem.DAMAGED -> R.string.book_locker_error_damaged
                BookFileProblem.FAILED -> R.string.book_locker_error_failed
            },
        ),
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
    )
}
