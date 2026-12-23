package io.grimoire.app.ui.screen.browse

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.ui.component.TooltipBottomBar
import io.grimoire.ui.icon.*

/** What can be done to a selection of chapters. */
internal enum class ChapterAction {
    MARK_READ, MARK_UNREAD, DOWNLOAD, DELETE, DOWNLOAD_AGAIN, CANCEL_DOWNLOAD, SELECT_ABOVE, SELECT_BELOW,
}

/** The actions that would change something for [selected], split between the bar and its More menu. */
internal data class ChapterActions(val bar: List<ChapterAction>, val more: List<ChapterAction>)

/** At most three actions go in the bar, so each has room for its label. */
internal fun chapterActions(selected: List<ChapterEntity>, canDownload: Boolean): ChapterActions {
    fun anyStatus(vararg statuses: ChapterDownloadStatus) =
        selected.any { c -> !c.locked && statuses.any { it.ordinal == c.downloadStatus } }

    val unread = selected.any { !it.read }
    val read = selected.any { it.read }
    val bar = buildList {
        if (unread) add(ChapterAction.MARK_READ) else if (read) add(ChapterAction.MARK_UNREAD)
        if (canDownload && anyStatus(ChapterDownloadStatus.NONE, ChapterDownloadStatus.ERROR)) add(ChapterAction.DOWNLOAD)
        if (canDownload && selected.any { it.downloadStatus == ChapterDownloadStatus.DOWNLOADED.ordinal }) add(ChapterAction.DELETE)
    }
    val more = buildList {
        if (unread && read) add(ChapterAction.MARK_UNREAD)
        if (canDownload && anyStatus(ChapterDownloadStatus.DOWNLOADED, ChapterDownloadStatus.REDOWNLOAD_ERROR)) {
            add(ChapterAction.DOWNLOAD_AGAIN)
        }
        if (selected.any { it.downloadStatus in ChapterDownloadStatus.IN_FLIGHT_ORDINALS }) add(ChapterAction.CANCEL_DOWNLOAD)
        if (selected.size == 1) {
            add(ChapterAction.SELECT_ABOVE)
            add(ChapterAction.SELECT_BELOW)
        }
    }
    return ChapterActions(bar, more)
}

/** Bottom bar of labelled actions for the selected chapters. */
@Composable
internal fun ChapterSelectionBar(
    visible: Boolean,
    actions: ChapterActions,
    markEnabled: Boolean,
    onAction: (ChapterAction) -> Unit,
) {
    fun enabled(action: ChapterAction) =
        markEnabled || (action != ChapterAction.MARK_READ && action != ChapterAction.MARK_UNREAD)

    TooltipBottomBar(visible = visible) {
        actions.bar.forEach { action ->
            LabelledAction(
                icon = action.icon,
                label = action.label(),
                enabled = enabled(action),
                onClick = { onAction(action) },
                modifier = Modifier.weight(1f),
            )
        }
        if (actions.more.isNotEmpty()) {
            var expanded by remember { mutableStateOf(false) }
            Box(Modifier.weight(1f)) {
                LabelledAction(
                    icon = AppIcons.MoreHoriz,
                    label = stringResource(R.string.action_more),
                    onClick = { expanded = true },
                )
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    actions.more.forEach { action ->
                        DropdownMenuItem(
                            text = { Text(action.label()) },
                            enabled = enabled(action),
                            onClick = {
                                expanded = false
                                onAction(action)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LabelledAction(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(icon, contentDescription = null, tint = color)
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private val ChapterAction.icon: ImageVector
    get() = when (this) {
        ChapterAction.MARK_READ -> AppIcons.DoneAll
        ChapterAction.MARK_UNREAD -> AppIcons.RemoveDone
        ChapterAction.DELETE -> AppIcons.Delete
        else -> AppIcons.Download
    }

@Composable
private fun ChapterAction.label(): String = stringResource(
    when (this) {
        ChapterAction.MARK_READ -> R.string.novel_mark_read
        ChapterAction.MARK_UNREAD -> R.string.novel_mark_unread
        ChapterAction.DOWNLOAD -> R.string.novel_download
        ChapterAction.DELETE -> R.string.action_delete
        ChapterAction.DOWNLOAD_AGAIN -> R.string.downloads_redownload
        ChapterAction.CANCEL_DOWNLOAD -> R.string.chapter_cancel_download
        ChapterAction.SELECT_ABOVE -> R.string.novel_select_above
        ChapterAction.SELECT_BELOW -> R.string.novel_select_below
    },
)
