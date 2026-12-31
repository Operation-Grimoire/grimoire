package io.grimoire.app.ui.screen.browse

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.grimoire.app.data.download.DownloadManager
import io.grimoire.app.data.download.DownloadRemoval
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.ui.component.sheet.SheetTitle
import io.grimoire.ui.icon.*

/** Bottom sheet of the bulk download actions that apply to the current download state. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DownloadsSheet(
    chapters: List<ChapterEntity>,
    onDownloadAll: () -> Unit,
    onDownloadUnread: () -> Unit,
    onDownloadNext: () -> Unit,
    onCancelQueued: () -> Unit,
    onDeleteAll: () -> Unit,
    onDismiss: () -> Unit,
    nextCount: Int = 10,
) {
    val downloaded = chapters.count { it.downloadStatus in ChapterDownloadStatus.HAS_CONTENT_ORDINALS }
    fun undownloaded(c: ChapterEntity) =
        c.downloadStatus == ChapterDownloadStatus.NONE.ordinal ||
            c.downloadStatus == ChapterDownloadStatus.ERROR.ordinal
    val canDownloadAll = chapters.any { !it.locked && undownloaded(it) }
    val canDownloadUnread = chapters.any { !it.locked && !it.read && undownloaded(it) }
    val canCancel = chapters.any { it.downloadStatus in ChapterDownloadStatus.QUEUED_ORDINALS }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(modifier = Modifier.navigationBarsPadding().padding(bottom = 12.dp)) {
            SheetTitle(stringResource(R.string.novel_downloads_title))
            Text(
                stringResource(R.string.novel_downloads_progress, downloaded, chapters.size),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 4.dp),
            )
            if (canDownloadAll) {
                DownloadAction(AppIcons.Download, stringResource(R.string.novel_download_all)) { onDownloadAll(); onDismiss() }
            }
            if (canDownloadUnread) {
                DownloadAction(AppIcons.Download, stringResource(R.string.novel_download_unread)) { onDownloadUnread(); onDismiss() }
                DownloadAction(AppIcons.Download, stringResource(R.string.novel_download_next, nextCount)) { onDownloadNext(); onDismiss() }
            }
            if (canCancel) {
                DownloadAction(AppIcons.Close, stringResource(R.string.novel_download_cancel_queued)) { onCancelQueued(); onDismiss() }
            }
            if (downloaded > 0) {
                DownloadAction(
                    AppIcons.Delete,
                    stringResource(R.string.novel_download_delete_all),
                    color = MaterialTheme.colorScheme.error,
                ) { onDeleteAll(); onDismiss() }
            }
        }
    }
}

internal class DownloadDeletion {
    class Request(val chapters: List<ChapterEntity>, val all: Boolean)
    var pending by mutableStateOf<Request?>(null)
        private set

    fun request(chapters: List<ChapterEntity>, all: Boolean = false) {
        pending = Request(chapters, all)
    }

    fun dismiss() { pending = null }
}

/** Keep the prompt with the screen making the request, including when a hidden book locks. */
@Composable
internal fun DeleteDownloadsDialog(manager: DownloadManager): DownloadDeletion {
    val deletion = remember(manager) { DownloadDeletion() }
    val request = deletion.pending ?: return deletion
    var prompt by remember(request) { mutableStateOf<DownloadRemoval?>(null) }
    LaunchedEffect(request) {
        val plan = manager.prepareDeletion(request.chapters)
        if (plan.chapters.isEmpty()) deletion.dismiss()
        else if (request.all || plan.restricted.isNotEmpty()) prompt = plan
        else {
            manager.deleteDownloads(plan)
            deletion.dismiss()
        }
    }
    prompt?.let { plan ->
        AlertDialog(
            onDismissRequest = deletion::dismiss,
            title = { Text(stringResource(if (request.all) R.string.novel_download_delete_all_title else R.string.downloads_delete_download)) },
            text = {
                Text(if (plan.restricted.isEmpty()) stringResource(R.string.novel_download_delete_all_message)
                    else stringResource(R.string.download_delete_permanent, plan.restricted.size))
            },
            confirmButton = {
                TextButton(onClick = { manager.deleteDownloads(plan); deletion.dismiss() }) {
                    Text(stringResource(R.string.action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = deletion::dismiss) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
    return deletion
}

@Composable
private fun DownloadAction(
    icon: ImageVector,
    label: String,
    color: Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit,
) {
    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        colors = ListItemDefaults.colors(
            containerColor = Color.Transparent,
            headlineColor = color,
            leadingIconColor = color,
        ),
        leadingContent = { Icon(icon, contentDescription = null) },
        headlineContent = { Text(label) },
    )
}
