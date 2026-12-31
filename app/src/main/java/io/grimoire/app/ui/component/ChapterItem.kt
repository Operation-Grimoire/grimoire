package io.grimoire.app.ui.component

import io.grimoire.ui.component.*
import io.grimoire.ui.icon.*
import androidx.compose.foundation.ExperimentalFoundationApi
import io.grimoire.ui.component.PlainTooltipIconButton
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.ui.theme.premiumGold
import io.grimoire.app.R

/**
 * Standard chapter row used by Novel Details and Updates. Renders the chapter
 * title, optional upload date / read progress in the supporting line, and a
 * trailing icon that reflects lock + download state. In selection mode, the
 * trailing icon becomes non-interactive so a row tap toggles selection rather
 * than firing the underlying action. Without [onToggleSelection] a row can't be selected.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChapterItem(
    chapter: ChapterEntity,
    selected: Boolean,
    selectionMode: Boolean,
    allowDownloadChanges: Boolean,
    onClick: () -> Unit,
    onLockedClick: () -> Unit,
    onToggleSelection: (() -> Unit)?,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onDeleteDownload: () -> Unit,
    onRedownload: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = Color.Unspecified,
    note: String? = null,
) {
    ChapterRow(
        name = chapter.name,
        uploadDate = chapter.uploadDate,
        read = chapter.read,
        readProgress = chapter.readProgress,
        locked = chapter.locked,
        selected = selected,
        containerColor = containerColor,
        trailing = {
            ChapterStatusTrailing(
                chapter = chapter,
                selectionMode = selectionMode,
                allowDownloadChanges = allowDownloadChanges,
                onLockedClick = onLockedClick,
                onDownload = onDownload,
                onCancelDownload = onCancelDownload,
                onDeleteDownload = onDeleteDownload,
                onRedownload = onRedownload,
            )
        },
        onClick = when {
            selectionMode && onToggleSelection != null -> onToggleSelection
            chapter.locked -> onLockedClick
            else -> onClick
        },
        onLongClick = onToggleSelection,
        modifier = modifier,
        note = note,
    )
}

/**
 * Trailing affordance for a chapter row — lock badge, download button, queued
 * cancel, in-flight progress, downloaded checkmark, or a failed download with
 * its actions in a menu. Non-interactive in selection mode so the row's tap handles selection.
 */
@Composable
fun ChapterStatusTrailing(
    chapter: ChapterEntity,
    selectionMode: Boolean,
    allowDownloadChanges: Boolean,
    onLockedClick: () -> Unit,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onDeleteDownload: () -> Unit,
    onRedownload: () -> Unit,
    /** For what is settled in a row that is faded. Work in progress and failures keep their color. */
    fadedTint: Color? = null,
) {
    val dlStatus = ChapterDownloadStatus.entries.getOrElse(chapter.downloadStatus) { ChapterDownloadStatus.NONE }
    when {
        !allowDownloadChanges -> if (chapter.downloadStatus in ChapterDownloadStatus.HAS_CONTENT_ORDINALS) {
            ChapterTrailingIcon(
                icon = AppIcons.DownloadDone,
                description = stringResource(R.string.status_downloaded),
                tint = fadedTint ?: MaterialTheme.colorScheme.primary,
                onClick = null,
            )
        }
        chapter.locked -> ChapterTrailingIcon(
            icon = AppIcons.Lock,
            description = stringResource(R.string.content_description_locked),
            tint = fadedTint ?: MaterialTheme.colorScheme.premiumGold,
            onClick = if (selectionMode) null else onLockedClick,
        )
        dlStatus == ChapterDownloadStatus.NONE -> ChapterTrailingIcon(
            icon = AppIcons.Download,
            description = stringResource(R.string.library_download),
            tint = fadedTint ?: MaterialTheme.colorScheme.onSurfaceVariant,
            onClick = if (selectionMode) null else onDownload,
        )
        dlStatus == ChapterDownloadStatus.QUEUED -> ChapterTrailingIcon(
            icon = AppIcons.Close,
            description = stringResource(R.string.chapter_cancel_download),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            onClick = if (selectionMode) null else onCancelDownload,
        )
        dlStatus == ChapterDownloadStatus.DOWNLOADING ->
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                LinearProgressIndicator(modifier = Modifier.width(24.dp))
            }
        dlStatus == ChapterDownloadStatus.DOWNLOADED -> StatusMenuButton(
            description = stringResource(R.string.status_downloaded),
            tint = fadedTint ?: MaterialTheme.colorScheme.primary,
            selectionMode = selectionMode,
            menuActions = listOf(
                stringResource(R.string.downloads_redownload) to onRedownload,
                stringResource(R.string.downloads_delete_download) to onDeleteDownload,
            ),
        )
        dlStatus == ChapterDownloadStatus.REDOWNLOAD_QUEUED -> StatusMenuButton(
            description = stringResource(R.string.chapter_downloaded_refresh_queued),
            badge = { RefreshBadgeDot(color = MaterialTheme.colorScheme.onSurfaceVariant) },
            selectionMode = selectionMode,
            menuActions = listOf(
                stringResource(R.string.chapter_cancel_refresh) to onCancelDownload,
                stringResource(R.string.downloads_delete_download) to onDeleteDownload,
            ),
        )
        dlStatus == ChapterDownloadStatus.REDOWNLOADING -> StatusMenuButton(
            description = stringResource(R.string.chapter_downloaded_refreshing),
            badge = { RefreshBadgeSpinner() },
            selectionMode = selectionMode,
            menuActions = null, // non-interactive, matches plain DOWNLOADING
        )
        dlStatus == ChapterDownloadStatus.REDOWNLOAD_ERROR -> StatusMenuButton(
            description = stringResource(R.string.chapter_downloaded_refresh_failed),
            badge = { RefreshBadgeDot(color = MaterialTheme.colorScheme.error) },
            selectionMode = selectionMode,
            menuActions = listOf(
                stringResource(R.string.downloads_redownload) to onRedownload,
                stringResource(R.string.downloads_delete_download) to onDeleteDownload,
            ),
        )
        else -> StatusMenuButton(
            icon = AppIcons.ErrorOutline,
            tint = MaterialTheme.colorScheme.error,
            description = stringResource(R.string.chapter_download_failed),
            selectionMode = selectionMode,
            menuActions = listOf(
                stringResource(R.string.action_retry) to onDownload,
                stringResource(R.string.chapter_remove_failed_download) to onDeleteDownload,
            ),
        )
    }
}

// A null onClick renders a plain, non-interactive icon with the same footprint.
@Composable
fun ChapterTrailingIcon(
    icon: ImageVector,
    description: String,
    tint: Color,
    onClick: (() -> Unit)?,
    buttonSize: Dp = 48.dp,
    iconSize: Dp = 24.dp,
) {
    if (onClick != null) {
        PlainTooltipIconButton(onClick = onClick, modifier = Modifier.size(buttonSize), tooltip = description) {
            Icon(icon, contentDescription = description, tint = tint,
                modifier = Modifier.size(iconSize))
        }
    } else {
        Box(Modifier.size(buttonSize), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = description, tint = tint,
                modifier = Modifier.size(iconSize))
        }
    }
}

/**
 * Trailing button for the states with more than one possible action: saved content (DOWNLOADED
 * and the three REDOWNLOAD_* mid-refresh states) and a failed download. Optionally overlays a
 * small corner [badge], and opens a menu when tapped if [menuActions] is set.
 */
@Composable
private fun StatusMenuButton(
    description: String,
    selectionMode: Boolean,
    menuActions: List<Pair<String, () -> Unit>>?,
    icon: ImageVector = AppIcons.DownloadDone,
    tint: Color = MaterialTheme.colorScheme.primary,
    badge: (@Composable BoxScope.() -> Unit)? = null,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val tapHandler: (() -> Unit)? = when {
        selectionMode -> null
        menuActions == null -> null
        else -> ({ menuExpanded = true })
    }
    Box {
        ChapterTrailingIcon(
            icon = icon,
            description = description,
            tint = tint,
            onClick = tapHandler,
        )
        if (badge != null) badge()
        if (menuActions != null) {
            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
            ) {
                for ((label, action) in menuActions) {
                    DropdownMenuItem(
                        text = { Text(label) },
                        onClick = {
                            menuExpanded = false
                            action()
                        },
                    )
                }
            }
        }
    }
}

/** Small solid dot rendered in the corner of a 48dp icon button. */
@Composable
private fun BoxScope.RefreshBadgeDot(color: Color) {
    Box(
        modifier = Modifier
            .align(Alignment.BottomEnd)
            .padding(6.dp)
            .size(10.dp)
            .clip(CircleShape)
            .background(color),
    )
}

/** Tiny spinner rendered in the corner of a 48dp icon button. */
@Composable
private fun BoxScope.RefreshBadgeSpinner() {
    Box(
        modifier = Modifier
            .align(Alignment.BottomEnd)
            .padding(4.dp)
            .size(14.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surface),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator(modifier = Modifier.size(10.dp), strokeWidth = 1.5.dp)
    }
}
