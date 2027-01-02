package io.grimoire.app.ui.screen.browse

import android.text.format.Formatter
import android.widget.Toast
import androidx.annotation.StringRes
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
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.ui.screen.settings.account.detail
import io.grimoire.app.ui.screen.settings.account.headline
import io.grimoire.app.auth.account.AccountConfig
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.data.sync.BookFileProblem
import io.grimoire.app.data.sync.BookFileView
import io.grimoire.app.data.sync.BookLockerSync
import io.grimoire.app.data.sync.BookLockerUsage
import io.grimoire.app.data.sync.BookTransfer
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.CloudDownload
import io.grimoire.ui.icon.CloudUpload
import io.grimoire.ui.icon.Smartphone
import io.grimoire.ui.icon.WarningAmber

/**
 * Whether Novel Detail has something to say about this book's file. The file of a source book has its
 * state and its actions on the card, wherever the file is. An imported book has the card when its file has to be
 * downloaded, or is moving or failed to. One that is simply here, uploaded or not, needs
 * no card; its actions are in the overflow menu.
 */
internal fun bookLockerCardVisible(view: BookFileView): Boolean =
    if (view.source) view.local || view.inCloud else view.cloudOnly || view.transfer != null

/** Whether the overflow menu offers to upload a book kept on this device only. */
internal fun canUploadToBookLocker(view: BookFileView): Boolean =
    view.syncing && view.local && view.keptLocal && !view.inCloud && view.transfer == null && view.canUpload

/** Whether the overflow menu offers to delete the Book Locker's copy. */
internal fun canRemoveFromBookLocker(view: BookFileView): Boolean =
    !view.source && view.syncing && view.local && view.inCloud && view.transfer == null

/** What helps when an imported book has nothing to read here. */
internal enum class BookNotHere { SIGN_IN, IMPORT, DOWNLOAD }

/** Null while the file is here, on its way or waiting in the Book Locker, or it is not known yet whether it can come. */
internal fun bookNotHere(view: BookFileView?, account: AccountState): BookNotHere? {
    if (view == null || view.source || view.local) return null
    if (view.transfer == BookTransfer.Downloading || view.transfer == BookTransfer.Uploading) return null
    if (view.inCloud) {
        val problem = (view.transfer as? BookTransfer.Failed)?.problem
        return when {
            // The Book Locker card offers to sign in, to download, or to manage the account.
            !view.syncing || problem == null || problem.pause != null -> null
            problem == BookFileProblem.FAILED || problem == BookFileProblem.UNAVAILABLE || problem == BookFileProblem.DAMAGED -> BookNotHere.DOWNLOAD
            // The same file would fail again.
            else -> BookNotHere.IMPORT
        }
    }
    return when {
        view.syncing -> BookNotHere.IMPORT.takeIf { view.libraryKnown }
        account == AccountState.SignedOut || account == AccountState.Expired -> BookNotHere.SIGN_IN
        else -> null
    }
}

/** What the Book Locker card says first about a book's file. */
internal enum class BookLockerLine { DOWNLOADING, UPLOADING, CLOUD_ONLY, NOT_UPLOADED, SAVED, KEPT_LOCAL, WAITING }

/** What the Book Locker card offers to do. */
internal enum class BookLockerAction { DOWNLOAD, RETRY_DOWNLOAD, RETRY_UPLOAD, UPLOAD, REMOVE, SIGN_IN }

internal data class BookLockerCardState(
    val line: BookLockerLine,
    val problem: BookFileProblem? = null,
    val action: BookLockerAction? = null,
    val showManageAccount: Boolean = false,
    val storageUsage: BookLockerUsage? = null,
)

/**
 * What the card shows for [view]. A failed upload says the file is not in the Book
 * Locker and offers it again; any other failure (a download, or removing it from the
 * cloud) leaves what the file is where it was, with the reason, and offers the same
 * action again.
 */
internal fun bookLockerCardState(view: BookFileView): BookLockerCardState {
    val transfer = view.transfer
    val failed = transfer as? BookTransfer.Failed
    if (failed?.upload == true && failed.problem.pause != null) {
        return BookLockerCardState(BookLockerLine.NOT_UPLOADED, failed.problem, showManageAccount = true)
    }
    val state = when {
        transfer == BookTransfer.Downloading -> BookLockerCardState(BookLockerLine.DOWNLOADING)
        view.source && view.cloudOnly -> BookLockerCardState(BookLockerLine.CLOUD_ONLY, failed?.problem)
        transfer == BookTransfer.Uploading -> BookLockerCardState(BookLockerLine.UPLOADING)
        view.cloudOnly -> BookLockerCardState(
            BookLockerLine.CLOUD_ONLY,
            failed?.problem,
            when {
                !view.syncing -> BookLockerAction.SIGN_IN
                failed != null -> BookLockerAction.RETRY_DOWNLOAD
                else -> BookLockerAction.DOWNLOAD
            },
        )
        failed != null && failed.upload && !view.inCloud -> BookLockerCardState(
            BookLockerLine.NOT_UPLOADED,
            failed.problem,
            // A file the locker can never take is not offered again.
            BookLockerAction.RETRY_UPLOAD.takeIf {
                view.syncing && view.canUpload && failed.problem != BookFileProblem.TOO_LARGE && failed.problem != BookFileProblem.BLOCKED
            },
        )
        view.inCloud -> BookLockerCardState(
            BookLockerLine.SAVED,
            failed?.takeIf { !it.upload }?.problem,
            BookLockerAction.REMOVE.takeIf { view.syncing },
        )
        view.keptLocal -> BookLockerCardState(
            BookLockerLine.KEPT_LOCAL,
            failed?.problem,
            BookLockerAction.UPLOAD.takeIf { view.syncing && view.canUpload },
        )
        else -> BookLockerCardState(BookLockerLine.WAITING, failed?.problem)
    }
    return when {
        state.problem == BookFileProblem.STORAGE_FULL -> state.copy(showManageAccount = true, storageUsage = view.storageUsage)
        state.problem?.pause != null && view.syncing -> state.copy(showManageAccount = true)
        else -> state
    }
}

/**
 * An imported book's file and the Book Locker: a book that came from sync without its
 * file can be downloaded; one here shows its upload, and why it failed.
 */
@Composable
internal fun BookLockerCard(
    view: BookFileView,
    onDownload: () -> Unit,
    onRemove: () -> Unit,
    onUploadAgain: () -> Unit,
    onSignIn: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val browser = LocalUriHandler.current
    val context = LocalContext.current
    val openManageAccount: () -> Unit = {
        try {
            browser.openUri(AccountConfig.PORTAL)
        } catch (_: IllegalArgumentException) {
            Toast.makeText(context, R.string.account_problem_no_browser, Toast.LENGTH_SHORT).show()
        }
    }
    OutlinedCard(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val state = bookLockerCardState(view)
            Line(
                stringResource(
                    state.problem?.pause?.headline ?: when (state.line) {
                        BookLockerLine.DOWNLOADING -> R.string.book_locker_downloading
                        BookLockerLine.UPLOADING -> R.string.book_locker_uploading
                        BookLockerLine.CLOUD_ONLY -> R.string.book_locker_cloud_only
                        BookLockerLine.NOT_UPLOADED -> R.string.book_locker_not_uploaded
                        BookLockerLine.SAVED -> R.string.book_locker_saved
                        BookLockerLine.KEPT_LOCAL -> R.string.book_locker_kept_local
                        BookLockerLine.WAITING -> R.string.book_locker_waiting
                    },
                ),
                icon = when {
                    state.problem != null -> AppIcons.WarningAmber
                    state.line == BookLockerLine.KEPT_LOCAL -> AppIcons.Smartphone
                    state.line == BookLockerLine.DOWNLOADING || state.line == BookLockerLine.CLOUD_ONLY -> AppIcons.CloudDownload
                    else -> AppIcons.CloudUpload
                },
                iconTint = if (state.problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
            if (view.transfer == BookTransfer.Downloading || view.transfer == BookTransfer.Uploading) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            val pause = state.problem?.pause
            if (pause != null) {
                pause.detail?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
            } else {
                state.problem?.let { Problem(it, state.storageUsage) }
            }
            if (state.showManageAccount) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilledTonalButton(onClick = openManageAccount) {
                        Text(stringResource(R.string.account_manage))
                    }
                    when (state.action) {
                        BookLockerAction.RETRY_UPLOAD ->
                            TextButton(onClick = onUploadAgain) { Text(stringResource(R.string.book_locker_retry)) }
                        BookLockerAction.UPLOAD ->
                            TextButton(onClick = onUploadAgain) { Text(stringResource(R.string.book_locker_upload)) }
                        BookLockerAction.DOWNLOAD, BookLockerAction.RETRY_DOWNLOAD ->
                            TextButton(onClick = onDownload) { Text(stringResource(R.string.book_locker_retry)) }
                        BookLockerAction.REMOVE ->
                            TextButton(onClick = onRemove) { Text(stringResource(R.string.book_locker_remove)) }
                        BookLockerAction.SIGN_IN, null -> Unit
                    }
                }
            } else {
                when (state.action) {
                    BookLockerAction.DOWNLOAD, BookLockerAction.RETRY_DOWNLOAD ->
                        Button(onClick = onDownload, modifier = Modifier.fillMaxWidth()) {
                            Icon(AppIcons.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(
                                    if (state.action == BookLockerAction.RETRY_DOWNLOAD) R.string.book_locker_retry else R.string.book_locker_download,
                                ),
                            )
                        }
                    BookLockerAction.RETRY_UPLOAD ->
                        TextButton(onClick = onUploadAgain) { Text(stringResource(R.string.book_locker_retry)) }
                    BookLockerAction.UPLOAD ->
                        TextButton(onClick = onUploadAgain) { Text(stringResource(R.string.book_locker_upload)) }
                    BookLockerAction.REMOVE ->
                        TextButton(onClick = onRemove) { Text(stringResource(R.string.book_locker_remove)) }
                    BookLockerAction.SIGN_IN ->
                        Button(onClick = onSignIn, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.novel_log_in))
                        }
                    null -> Unit
                }
            }
        }
    }
}

/** In place of the chapters of an imported book that cannot be read here: one sentence, or why the last tap failed, and what helps. */
@Composable
internal fun BookNotHereCard(
    what: BookNotHere,
    problem: String?,
    importing: Boolean,
    onSignIn: () -> Unit,
    onImport: () -> Unit,
    onDownload: () -> Unit,
    modifier: Modifier = Modifier,
) {
    OutlinedCard(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (importing) {
                Line(stringResource(R.string.book_import_reading), AppIcons.Smartphone, MaterialTheme.colorScheme.primary)
                LinearProgressIndicator(Modifier.fillMaxWidth())
                return@Column
            }
            if (problem != null) Line(problem, AppIcons.WarningAmber, MaterialTheme.colorScheme.error)
            else Line(stringResource(R.string.book_not_here), AppIcons.Smartphone, MaterialTheme.colorScheme.primary)
            val (label, action) = when (what) {
                BookNotHere.SIGN_IN -> R.string.novel_log_in to onSignIn
                BookNotHere.IMPORT -> R.string.book_import_file to onImport
                BookNotHere.DOWNLOAD -> R.string.book_locker_download to onDownload
            }
            Button(onClick = action, modifier = Modifier.fillMaxWidth()) { Text(stringResource(label)) }
            if (what == BookNotHere.SIGN_IN) {
                TextButton(onClick = onImport, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.book_import_file)) }
            }
        }
    }
}

/** Asks before the Book Locker's copy is deleted. */
@Composable
internal fun RemoveFromBookLockerDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.book_locker_remove_title)) },
        text = { Text(stringResource(R.string.book_locker_remove_text)) },
        confirmButton = {
            TextButton(onClick = { onConfirm(); onDismiss() }) { Text(stringResource(R.string.action_remove)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
private fun Line(text: String, icon: ImageVector, iconTint: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            icon,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(12.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

/** What to say about it, wherever a book's file could not be moved. */
@get:StringRes
internal val BookFileProblem.messageRes: Int
    get() = when (this) {
        BookFileProblem.PAUSED, BookFileProblem.DEVICE, BookFileProblem.PLAN_ENDED -> checkNotNull(pause).headline
        BookFileProblem.TOO_LARGE -> R.string.book_locker_error_too_large
        BookFileProblem.STORAGE_FULL -> R.string.book_locker_error_full
        BookFileProblem.BLOCKED -> R.string.book_locker_error_blocked
        BookFileProblem.UNAVAILABLE -> R.string.book_locker_error_unavailable
        BookFileProblem.NOT_FOUND -> R.string.book_locker_error_not_found
        BookFileProblem.DAMAGED -> R.string.book_locker_error_damaged
        BookFileProblem.UNREADABLE -> R.string.book_import_invalid_epub
        BookFileProblem.NO_TEXT -> R.string.book_import_no_text
        BookFileProblem.FAILED -> R.string.book_locker_error_failed
        BookFileProblem.NOT_DELETED -> R.string.library_update_error_unknown
    }

@Composable
private fun Problem(problem: BookFileProblem, storageUsage: BookLockerUsage? = null) {
    val context = LocalContext.current
    val text = if (problem == BookFileProblem.STORAGE_FULL && storageUsage != null) {
        stringResource(
            R.string.book_locker_error_full_usage,
            Formatter.formatShortFileSize(context, storageUsage.usedBytes),
            Formatter.formatShortFileSize(context, storageUsage.limitBytes),
        )
    } else {
        stringResource(problem.messageRes)
    }
    Text(
        text,
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
    )
}

/** Asks before the EPUB of a source leaves this device without proof of a copy in the Book Locker. */
@Composable
internal fun DeleteSourceDownloadDialog(warning: BookLockerSync.DeleteWarning, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.downloads_delete_download)) },
        text = {
            Text(
                stringResource(
                    when (warning) {
                        BookLockerSync.DeleteWarning.ONLY_COPY -> R.string.source_book_delete_warning
                        BookLockerSync.DeleteWarning.OTHER_EDITION -> R.string.source_book_delete_other_edition
                        BookLockerSync.DeleteWarning.UNKNOWN -> R.string.source_book_delete_unknown
                    },
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(); onDismiss() }) { Text(stringResource(R.string.downloads_delete_download)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}
