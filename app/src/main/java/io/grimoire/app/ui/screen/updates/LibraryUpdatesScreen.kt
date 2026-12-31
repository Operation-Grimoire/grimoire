package io.grimoire.app.ui.screen.updates

import io.grimoire.app.ui.screen.browse.DeleteDownloadsDialog
import io.grimoire.ui.icon.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import io.grimoire.app.R
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.ui.component.ActionsMenu
import io.grimoire.app.ui.component.LogHeading
import io.grimoire.app.ui.component.LogSelection
import io.grimoire.app.ui.component.MenuAction
import io.grimoire.app.ui.component.NovelLogList
import io.grimoire.app.ui.component.ReadingCompletionErrorDialog
import io.grimoire.app.ui.component.SwitchPager
import io.grimoire.app.ui.component.dayLabel
import io.grimoire.app.ui.component.rememberDelayedVisibility
import io.grimoire.app.ui.component.rememberLogGroupState
import io.grimoire.app.ui.component.rememberToday
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.component.SelectionAction
import io.grimoire.ui.component.SelectionActionBar
import io.grimoire.ui.component.SelectionTopBar

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryUpdatesScreen(
    onNavigateBack: () -> Unit,
    onOpenReader: (pkg: String, novelUrl: String, chapterUrl: String, novelId: Long?, chapterId: Long) -> Unit,
    onOpenNovel: (pkg: String, novelUrl: String) -> Unit,
    onOpenProblems: () -> Unit,
    onOpenUpdateSettings: () -> Unit,
    viewModel: LibraryUpdatesViewModel = hiltViewModel(),
) {
    val deletion = DeleteDownloadsDialog(viewModel.downloadManager)
    val loaded by viewModel.log.collectAsState()
    val status by viewModel.status.collectAsState()
    val completionSaving by viewModel.bulkCompletion.saving.collectAsState()
    val completionNotice by viewModel.bulkCompletion.notice.collectAsState()
    completionNotice?.let { notice ->
        ReadingCompletionErrorDialog(notice, viewModel::retryEntriesRead, viewModel.bulkCompletion::dismiss)
    }
    LaunchedEffect(loaded) { viewModel.markSeen() }

    // Both decide what the screen looks like, so nothing shows until both are known.
    val log = loaded?.takeIf { status != null }
    val showLoader = rememberDelayedVisibility(log == null)

    var showClearConfirm by remember { mutableStateOf(false) }
    val groups = rememberLogGroupState()
    val selection = remember { LogSelection() }

    // Novels with notifications on get a page of their own. Without any there is one page and no
    // switch.
    val pages = log?.let { listOfNotNull(it.notified, it.all) }.orEmpty()
    val pagerState = rememberPagerState(pageCount = { pages.size.coerceAtLeast(1) })
    // If notifications go off everywhere while "All" shows, settle on the only page that is left.
    LaunchedEffect(pages.size) {
        if (pages.size == 1 && pagerState.currentPage != 0) pagerState.scrollToPage(0)
    }
    val shownIds = pages.getOrNull(pagerState.currentPage.coerceAtMost(pages.lastIndex))?.ids.orEmpty()
    val allSelected = selection.active && selection.containsAll(shownIds)
    LaunchedEffect(log) { if (log != null) selection.keepOnly(log.all.ids) }

    // The log can have a chapter twice, and it still is one.
    val selected = remember(log, selection.ids) { log?.all?.linesOf(selection.ids).orEmpty() }

    BackHandler(enabled = selection.active) { selection.clear() }

    val actions = remember(viewModel, onOpenNovel, deletion) {
        UpdateDownloadActions(
            download = viewModel::download,
            cancel = viewModel::cancelDownloads,
            delete = { deletion.request(listOf(it)) },
            downloadAgain = viewModel::downloadAgain,
            openNovel = { onOpenNovel(it.entry.sourcePackage, it.entry.novelUrl) },
        )
    }
    val openChapter: (FoundChapter) -> Unit = {
        val entry = it.entry
        if (it.chapter == null || it.locked) actions.openNovel(it)
        else onOpenReader(entry.sourcePackage, entry.novelUrl, entry.chapterUrl, entry.novelId, it.chapter.id)
    }

    Scaffold(
        topBar = {
            if (selection.active) {
                SelectionTopBar(
                    count = selected.size,
                    onClear = selection::clear,
                    onSelectAll = { selection.set(if (allSelected) emptySet() else shownIds) },
                    allSelected = allSelected,
                )
            } else {
                TopAppBar(
                    navigationIcon = {
                        PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                            Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                        }
                    },
                    title = { Text(stringResource(R.string.updates_title)) },
                    actions = {
                        val settingsLabel = stringResource(R.string.action_settings)
                        PlainTooltipIconButton(onClick = onOpenUpdateSettings, tooltip = settingsLabel) {
                            Icon(AppIcons.Settings, contentDescription = settingsLabel)
                        }
                        ActionsMenu(
                            MenuAction(stringResource(R.string.updates_clear), log?.all?.isEmpty == false) { showClearConfirm = true },
                        )
                    },
                )
            }
        },
        bottomBar = {
            val chapters = selected.mapNotNull { it.chapter }
            fun act(action: () -> Unit): () -> Unit = { action(); selection.clear() }
            UpdatesSelectionBar(
                visible = selection.active,
                chapters = chapters,
                saving = completionSaving,
                // Opening the novel only makes sense for one of them.
                novel = selected.distinctBy { it.entry.novelId }.singleOrNull(),
                onSetRead = { read -> act { viewModel.setEntriesRead(selection.ids, read) }() },
                onDownload = act { viewModel.download(chapters) },
                onDelete = act { viewModel.deleteEntries(selection.ids) },
                onCancelDownload = act { viewModel.cancelDownloads(chapters) },
                onDeleteDownload = act { deletion.request(chapters) },
                onOpenNovel = { act { actions.openNovel(it) }() },
            )
        },
    ) { padding ->
        if (log == null) {
            if (showLoader) {
                Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            return@Scaffold
        }
        Column(Modifier.fillMaxSize().padding(padding)) {
            UpdatesStatusLine(status, onCancel = viewModel::cancelUpdate, onOpenProblems = onOpenProblems)
            val updateEnabled = status !is UpdatesStatus.Updating
            val today = rememberToday()
            SwitchPager(
                tabs = listOf(stringResource(R.string.novel_notifications_on), stringResource(R.string.updates_tab_all))
                    .takeLast(if (log.all.isEmpty) 1 else pages.size),
                pagerState = pagerState,
                showSwitch = !selection.active,
            ) { page, bottomSpace ->
                val shown = pages.getOrNull(page) ?: return@SwitchPager
                if (shown.isEmpty) {
                    EmptyUpdates(viewModel::updateLibrary, updateEnabled)
                    return@SwitchPager
                }
                NovelLogList(
                    log = shown,
                    groups = groups,
                    selection = selection,
                    onOpen = { row -> row.single?.let(openChapter) },
                    onOpenChapter = openChapter,
                    bottomSpace = bottomSpace,
                    trailing = { row ->
                        val single = row.single
                        if (single != null) FoundChapterDownload(single, selection.active, actions)
                        else GroupDownloadIcon(row, selection.active, actions)
                    },
                    lineTrailing = { FoundChapterDownload(it, selection.active, actions) },
                    heading = { LogHeading(dayLabel(it, today)) },
                )
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text(stringResource(R.string.updates_clear_title)) },
            text = { Text(stringResource(R.string.action_cannot_be_undone)) },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    viewModel.clearLog()
                }) { Text(stringResource(R.string.updates_clear), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

@Composable
private fun EmptyUpdates(onUpdateLibrary: () -> Unit, enabled: Boolean) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        Text(
            stringResource(R.string.updates_empty),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(onClick = onUpdateLibrary, enabled = enabled) { Text(stringResource(R.string.library_update)) }
    }
}

/** Actions keep their places; what does not apply to [chapters] is disabled. */
@Composable
private fun UpdatesSelectionBar(
    visible: Boolean,
    chapters: List<ChapterEntity>,
    saving: Boolean,
    novel: FoundChapter?,
    onSetRead: (Boolean) -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit,
    onCancelDownload: () -> Unit,
    onDeleteDownload: () -> Unit,
    onOpenNovel: (FoundChapter) -> Unit,
) {
    SelectionActionBar(
        visible = visible,
        actions = listOf(
            SelectionAction(
                label = stringResource(R.string.library_mark_read),
                icon = AppIcons.DoneAll,
                enabled = !saving && chapters.any { !it.read },
                onClick = { onSetRead(true) },
            ),
            SelectionAction(
                label = stringResource(R.string.library_download),
                icon = AppIcons.Download,
                enabled = chapters.any {
                    !it.locked &&
                        (it.downloadStatus == ChapterDownloadStatus.NONE.ordinal ||
                            it.downloadStatus == ChapterDownloadStatus.ERROR.ordinal)
                },
                onClick = onDownload,
            ),
            SelectionAction(
                label = stringResource(R.string.updates_delete_from_log),
                icon = AppIcons.DeleteHistory,
                destructive = true,
                onClick = onDelete,
            ),
        ),
        overflow = listOf(
            SelectionAction(
                label = stringResource(R.string.library_mark_unread),
                enabled = !saving && chapters.any { it.read },
                onClick = { onSetRead(false) },
            ),
            SelectionAction(
                label = stringResource(R.string.updates_open_novel),
                enabled = novel != null,
                onClick = { novel?.let(onOpenNovel) },
            ),
            SelectionAction(
                label = stringResource(R.string.chapter_cancel_download),
                enabled = chapters.any { it.downloadStatus in ChapterDownloadStatus.QUEUED_ORDINALS },
                onClick = onCancelDownload,
            ),
            SelectionAction(
                label = stringResource(R.string.downloads_delete_download),
                enabled = chapters.any { it.downloadStatus == ChapterDownloadStatus.DOWNLOADED.ordinal },
                destructive = true,
                onClick = onDeleteDownload,
            ),
        ),
    )
}
