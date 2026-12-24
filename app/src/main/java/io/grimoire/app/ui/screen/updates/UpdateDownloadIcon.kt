package io.grimoire.app.ui.screen.updates

import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.ui.component.ChapterStatusTrailing
import io.grimoire.app.ui.component.ChapterTrailingIcon
import io.grimoire.app.ui.component.LogRow
import io.grimoire.app.ui.component.fadedRowColor
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.Close
import io.grimoire.ui.icon.Download
import io.grimoire.ui.icon.DownloadDone
import io.grimoire.ui.icon.ErrorOutline
import io.grimoire.ui.icon.Lock
import io.grimoire.ui.theme.premiumGold

/** What the icons at the end of the rows and chapters of Updates do. */
internal class UpdateDownloadActions(
    val download: (List<ChapterEntity>) -> Unit,
    val cancel: (List<ChapterEntity>) -> Unit,
    val delete: (ChapterEntity) -> Unit,
    val downloadAgain: (ChapterEntity) -> Unit,
    val openNovel: (FoundChapter) -> Unit,
)

@Composable
internal fun FoundChapterDownload(line: FoundChapter, selecting: Boolean, actions: UpdateDownloadActions) {
    val chapter = line.chapter
    val faded = if (line.read) fadedRowColor() else null
    if (chapter != null) {
        ChapterStatusTrailing(
            chapter = chapter,
            selectionMode = selecting,
            allowDownloadChanges = line.canDownload,
            onLockedClick = { actions.openNovel(line) },
            onDownload = { actions.download(listOf(chapter)) },
            onCancelDownload = { actions.cancel(listOf(chapter)) },
            onDeleteDownload = { actions.delete(chapter) },
            onRedownload = { actions.downloadAgain(chapter) },
            fadedTint = faded,
        )
    } else if (line.locked) {
        LockIcon(MaterialTheme.colorScheme.premiumGold)
    }
}

/** For a row with several chapters: their state together, or one tap for all that are missing. */
@Composable
internal fun GroupDownloadIcon(row: LogRow<FoundChapter>, selecting: Boolean, actions: UpdateDownloadActions) {
    val faded = if (row.read) fadedRowColor() else null
    when (val state = groupDownload(row.lines)) {
        GroupDownload.None -> Unit
        GroupDownload.Done -> ChapterTrailingIcon(
            icon = AppIcons.DownloadDone,
            description = stringResource(R.string.status_downloaded),
            tint = faded ?: MaterialTheme.colorScheme.primary,
            onClick = null,
        )
        GroupDownload.Locked -> LockIcon(faded ?: MaterialTheme.colorScheme.premiumGold)
        is GroupDownload.Running -> {
            val cancel = stringResource(R.string.chapter_cancel_download)
            val progress = stringResource(R.string.log_progress, state.progress.done, state.progress.total)
            PlainTooltipIconButton(
                onClick = { actions.cancel(state.chapters) },
                tooltip = cancel,
                enabled = !selecting,
                modifier = Modifier.semantics { stateDescription = progress },
            ) {
                CircularProgressIndicator(
                    // A sliver shows that it has begun.
                    progress = { state.progress.fraction.coerceAtLeast(0.04f) },
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(32.dp),
                )
                Icon(
                    AppIcons.Close,
                    contentDescription = cancel,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        is GroupDownload.Missing -> ChapterTrailingIcon(
            icon = if (state.failed) AppIcons.ErrorOutline else AppIcons.Download,
            description = stringResource(if (state.failed) R.string.chapter_download_failed_retry else R.string.library_download),
            tint = if (state.failed) MaterialTheme.colorScheme.error else faded ?: MaterialTheme.colorScheme.onSurfaceVariant,
            onClick = if (selecting) null else ({ actions.download(state.chapters) }),
        )
    }
}

@Composable
private fun LockIcon(tint: Color) = ChapterTrailingIcon(
    icon = AppIcons.Lock,
    description = stringResource(R.string.content_description_locked),
    tint = tint,
    onClick = null,
)
