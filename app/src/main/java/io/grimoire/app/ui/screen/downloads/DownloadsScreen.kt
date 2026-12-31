package io.grimoire.app.ui.screen.downloads

import io.grimoire.app.ui.screen.browse.DeleteDownloadsDialog
import io.grimoire.app.ui.screen.browse.DownloadDeletion
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.ui.component.MenuAction
import io.grimoire.app.ui.component.ActionsMenu
import io.grimoire.app.ui.component.ChapterTrailingIcon
import io.grimoire.app.ui.component.LogHeading
import io.grimoire.app.ui.component.LogSelection
import io.grimoire.app.ui.component.NovelLogList
import io.grimoire.app.ui.component.rememberDelayedVisibility
import io.grimoire.app.ui.component.rememberLogGroupState
import io.grimoire.ui.icon.*
import androidx.activity.compose.BackHandler
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.component.SelectionAction
import io.grimoire.ui.component.SelectionActionBar
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.ui.settings.LocalSettingHighlight
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.settingAnchor
import io.grimoire.app.ui.settings.titleText
import io.grimoire.ui.component.SelectionTopBar
import io.grimoire.app.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsScreen(
    viewModel: DownloadsViewModel = hiltViewModel(),
    onNavigateBack: () -> Unit,
    onOpenReader: (route: android.os.Bundle) -> Unit,
) {
    val deletion = DeleteDownloadsDialog(viewModel.downloadManager)
    val downloads by viewModel.downloads.collectAsState()
    val storageFull by viewModel.storageFull.collectAsState()
    val isPaused by viewModel.isPaused.collectAsState()
    val concurrency by viewModel.concurrency.collectAsState()
    val groups = rememberLogGroupState()
    val selection = remember { LogSelection() }
    var showSettings by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState()
    // Search asks for a setting that is in the sheet, so the sheet opens for it.
    val requestedSetting = LocalSettingHighlight.current?.requested
    LaunchedEffect(requestedSetting) {
        if (requestedSetting == SettingEntry.ParallelDownloads) showSettings = true
    }

    LaunchedEffect(downloads) { downloads?.let { selection.keepOnly(it.ids) } }
    BackHandler(enabled = selection.active) { selection.clear() }

    if (showSettings) {
        ModalBottomSheet(
            onDismissRequest = { showSettings = false },
            sheetState = sheetState,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(bottom = 16.dp),
            ) {
                io.grimoire.ui.component.sheet.SheetTitle(
                    stringResource(R.string.downloads_settings),
                )
                io.grimoire.ui.component.sheet.StepperRow(
                    label = SettingEntry.ParallelDownloads.titleText,
                    hint = stringResource(R.string.downloads_parallel_summary),
                    value = concurrency.toString(),
                    onDecrement = { viewModel.setConcurrency(concurrency - 1) },
                    onIncrement = { viewModel.setConcurrency(concurrency + 1) },
                    decrementEnabled = concurrency > 1,
                    incrementEnabled = concurrency < 5,
                    modifier = Modifier
                        .settingAnchor(SettingEntry.ParallelDownloads)
                        .padding(start = 16.dp, end = 4.dp, top = 8.dp),
                )
            }
        }
    }

    Scaffold(
        topBar = {
            if (selection.active) {
                val shownIds = downloads?.ids.orEmpty()
                val allSelected = selection.containsAll(shownIds)
                SelectionTopBar(
                    count = selection.ids.size,
                    onClear = selection::clear,
                    onSelectAll = { selection.set(if (allSelected) emptySet() else shownIds) },
                    allSelected = allSelected,
                )
            } else {
                TopAppBar(
                    title = { Text(stringResource(R.string.downloads_title)) },
                    navigationIcon = {
                        PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                            Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                        }
                    },
                    actions = {
                        PlainTooltipIconButton(onClick = { showSettings = true }, tooltip = stringResource(R.string.action_settings)) {
                            Icon(AppIcons.Settings, contentDescription = stringResource(R.string.action_settings))
                        }
                    },
                )
            }
        },
        bottomBar = {
            if (storageFull && !selection.active) {
                Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp)) {
                    Text(stringResource(R.string.downloads_storage_full), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = viewModel::togglePause, modifier = Modifier.align(Alignment.End)) {
                        Text(stringResource(R.string.action_resume))
                    }
                }
            }
            val target = remember(downloads, selection.ids) { resolveTargets(downloads, selection.ids) }
            val actions = remember(target) { downloadActions(target) }
            SelectionActionBar(
                visible = selection.active,
                actions = listOf(
                    SelectionAction(
                        icon = AppIcons.Close,
                        label = stringResource(R.string.action_cancel),
                        enabled = actions.cancel.isNotEmpty(),
                        onClick = {
                            viewModel.cancel(actions.cancel)
                            selection.clear()
                        },
                    ),
                    SelectionAction(
                        icon = AppIcons.Refresh,
                        label = stringResource(R.string.action_retry),
                        enabled = actions.retry.isNotEmpty(),
                        onClick = {
                            actions.retry.forEach { viewModel.retryChapter(it) }
                            selection.clear()
                        },
                    ),
                    SelectionAction(
                        icon = AppIcons.Delete,
                        label = stringResource(R.string.action_delete),
                        enabled = actions.delete.isNotEmpty(),
                        destructive = true,
                        onClick = {
                            deletion.request(actions.delete)
                            selection.clear()
                        },
                    ),
                ),
                overflow = listOf(
                    SelectionAction(
                        label = stringResource(R.string.downloads_move_to_top),
                        enabled = actions.queued,
                        onClick = {
                            target.novelIds.forEach { viewModel.moveToTopOfQueue(it) }
                            selection.clear()
                        },
                    ),
                    SelectionAction(
                        label = stringResource(R.string.downloads_redownload),
                        enabled = actions.downloadAgain.isNotEmpty(),
                        onClick = {
                            viewModel.redownloadChapters(actions.downloadAgain)
                            selection.clear()
                        },
                    ),
                    SelectionAction(
                        label = stringResource(R.string.downloads_cancel_failed),
                        enabled = target.editableChapters.any {
                            it.downloadStatus in ChapterDownloadStatus.ERROR_ORDINALS
                        },
                        onClick = {
                            target.novelIds.forEach { viewModel.cancelAllFailed(it) }
                            selection.clear()
                        },
                    ),
                ),
            )
        },
    ) { padding ->
        val shown = downloads
        val showLoader = rememberDelayedVisibility(shown == null)
        when {
            shown == null -> if (showLoader) Centered(padding) { CircularProgressIndicator() }
            shown.isEmpty -> Centered(padding) {
                Text(
                    stringResource(R.string.downloads_empty),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            else -> {
                val openChapter: (DownloadedChapter) -> Unit = { onOpenReader(viewModel.readerRoute(it.novel, it.chapter)) }
                NovelLogList(
                    log = shown,
                    groups = groups,
                    selection = selection,
                    onOpen = { row -> row.single?.let(openChapter) },
                    onOpenChapter = openChapter,
                    modifier = Modifier.padding(padding),
                    trailing = { row -> if (!selection.active) DownloadIcon(row.lines, viewModel, deletion) },
                    lineTrailing = { if (!selection.active) DownloadIcon(listOf(it), viewModel, deletion) },
                    heading = { part ->
                        val title = stringResource(part.title)
                        when (part) {
                            DownloadPart.DOWNLOADING -> LogHeading(
                                title,
                                action = if (storageFull) null else stringResource(if (isPaused) R.string.action_resume else R.string.action_pause),
                                onAction = viewModel::togglePause,
                            )
                            DownloadPart.FAILED -> {
                                val retry = shown.sections.first { it.heading == part }.rows
                                    .filter { row -> row.lines.any { it.editable && !it.chapter.locked } }
                                LogHeading(
                                    title,
                                    action = if (retry.isEmpty()) null else stringResource(R.string.action_retry),
                                    onAction = { retry.forEach { viewModel.retryAll(it.lines.first().novel.id) } },
                                )
                            }
                            DownloadPart.DOWNLOADED -> LogHeading(title)
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun Centered(padding: PaddingValues, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { content() }
}

/** What can be done with [lines], which are one chapter, or all those of one row. */
@Composable
private fun DownloadIcon(lines: List<DownloadedChapter>, viewModel: DownloadsViewModel, deletion: DownloadDeletion) {
    val first = lines.first()
    if (!first.editable) return
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    when (first.part) {
        DownloadPart.DOWNLOADING -> ChapterTrailingIcon(
            icon = AppIcons.Close,
            description = stringResource(R.string.chapter_cancel_download),
            tint = tint,
            onClick = { viewModel.cancel(lines.map { it.chapter }) },
        )
        DownloadPart.FAILED -> if (lines.any { !it.chapter.locked }) ChapterTrailingIcon(
            icon = AppIcons.Refresh,
            description = stringResource(R.string.action_retry),
            tint = tint,
            onClick = { if (lines.size > 1) viewModel.retryAll(first.novel.id) else viewModel.retryChapter(first.chapter) },
        )
        // For several at once there is the selection, which asks for a second tap before it deletes.
        DownloadPart.DOWNLOADED -> if (lines.size == 1) ActionsMenu(
            MenuAction(stringResource(R.string.downloads_redownload)) { viewModel.redownloadChapters(listOf(first.chapter)) }
                .takeIf { first.chapter.canDownloadAgain },
            MenuAction(stringResource(R.string.downloads_delete_download)) { deletion.request(listOf(first.chapter)) },
        )
    }
}
