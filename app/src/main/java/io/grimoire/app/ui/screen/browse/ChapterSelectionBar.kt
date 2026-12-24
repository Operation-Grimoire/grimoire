package io.grimoire.app.ui.screen.browse

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import io.grimoire.app.R
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.ui.component.SelectionAction
import io.grimoire.ui.component.SelectionActionBar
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

/** The selection bar of the novel page. */
@Composable
internal fun ChapterSelectionBar(
    visible: Boolean,
    actions: ChapterActions,
    markEnabled: Boolean,
    onAction: (ChapterAction) -> Unit,
) {
    @Composable
    fun ChapterAction.toSelectionAction() = SelectionAction(
        label = label(),
        icon = icon,
        enabled = markEnabled || (this != ChapterAction.MARK_READ && this != ChapterAction.MARK_UNREAD),
        destructive = this == ChapterAction.DELETE,
        onClick = { onAction(this) },
    )
    SelectionActionBar(
        visible = visible,
        actions = actions.bar.map { it.toSelectionAction() },
        overflow = actions.more.map { it.toSelectionAction() },
    )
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
