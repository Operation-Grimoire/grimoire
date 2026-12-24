package io.grimoire.app.ui.screen.updates

import io.grimoire.ui.icon.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.R
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.LibraryUpdateEntity
import io.grimoire.app.ui.component.ActionsMenu
import io.grimoire.app.ui.component.ChapterItem
import io.grimoire.app.ui.component.ChapterStatusTrailing
import io.grimoire.app.ui.component.DayHeader
import io.grimoire.app.ui.component.LogChildIndent
import io.grimoire.app.ui.component.LogSupportingText
import io.grimoire.app.ui.component.LogTime
import io.grimoire.app.ui.component.MenuAction
import io.grimoire.app.ui.component.NovelLogGroupHeader
import io.grimoire.app.ui.component.NovelLogRow
import io.grimoire.app.ui.component.ReadingCompletionErrorDialog
import io.grimoire.app.ui.component.ScrollToTopBox
import io.grimoire.app.ui.component.ShowMoreRow
import io.grimoire.app.ui.component.rememberDelayedVisibility
import io.grimoire.app.ui.component.rememberLogGroupState
import io.grimoire.app.ui.component.timeLabel
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.component.SelectionAction
import io.grimoire.ui.component.SelectionActionBar
import io.grimoire.ui.component.SelectionTopBar
import io.grimoire.ui.component.SwipeTabRow
import io.grimoire.ui.component.SwipeTabStyle
import io.grimoire.ui.component.chapterTitleColor
import io.grimoire.ui.theme.premiumGold

private const val NOTIFICATIONS_TAB = 0
private const val ALL_TAB = 1

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryUpdatesScreen(
    onNavigateBack: () -> Unit,
    onOpenReader: (pkg: String, novelUrl: String, chapterUrl: String, novelId: Long?) -> Unit,
    onOpenNovel: (pkg: String, novelUrl: String) -> Unit,
    onOpenProblems: () -> Unit,
    onOpenUpdateSettings: () -> Unit,
    viewModel: LibraryUpdatesViewModel = hiltViewModel(),
) {
    val loadedEntries by viewModel.entries.collectAsState()
    val chaptersByEntryId by viewModel.chaptersByEntryId.collectAsState()
    val loadedSubscribedIds by viewModel.subscribedNovelIds.collectAsState()
    val status by viewModel.status.collectAsState()
    val completionSaving by viewModel.bulkCompletion.saving.collectAsState()
    val completionNotice by viewModel.bulkCompletion.notice.collectAsState()
    completionNotice?.let { notice ->
        ReadingCompletionErrorDialog(notice, viewModel::retryEntriesRead, viewModel.bulkCompletion::dismiss)
    }
    LaunchedEffect(loadedEntries) { viewModel.markSeen() }

    // Each decides what the screen looks like, so nothing shows until all are known.
    val loading = loadedEntries == null || loadedSubscribedIds == null || status == null
    val showLoader = rememberDelayedVisibility(loading)
    val entries = loadedEntries.orEmpty()
    val subscribedNovelIds = loadedSubscribedIds.orEmpty()

    var showClearConfirm by remember { mutableStateOf(false) }
    val groups = rememberLogGroupState()

    // Novels with notifications on get their own tab. Each tab is its own day-grouped
    // timeline, so the day headers (Today / Yesterday / …) never bleed across the two
    // groupings. Without any such novel there is one timeline and no tab row.
    val hasSubscribed = subscribedNovelIds.isNotEmpty()
    val allDays = remember(loadedEntries) { bucketDays(entries) }
    val subscribedDays = remember(loadedEntries, loadedSubscribedIds) {
        bucketDays(entries.filter { it.novelId in subscribedNovelIds })
    }
    val pagerState = rememberPagerState(pageCount = { if (hasSubscribed) 2 else 1 })
    val currentPage = pagerState.currentPage.coerceIn(0, if (hasSubscribed) ALL_TAB else 0)
    fun daysForPage(page: Int) =
        if (hasSubscribed && page == NOTIFICATIONS_TAB) subscribedDays else allDays
    // If notifications go off everywhere while the "All" page is showing, the
    // page count drops to 1 — settle back onto the only remaining page.
    LaunchedEffect(hasSubscribed) {
        if (!hasSubscribed && pagerState.currentPage != 0) pagerState.scrollToPage(0)
    }
    val visibleEntryIds = remember(currentPage, subscribedDays, allDays) {
        daysForPage(currentPage)
            .flatMap { (_, dayGroups) -> dayGroups.flatMap { group -> group.entries.map { it.id } } }
            .toSet()
    }

    var selectedEntryIds by remember { mutableStateOf(emptySet<Long>()) }
    val selectionMode = selectedEntryIds.isNotEmpty()
    val allSelected = selectionMode && selectedEntryIds.containsAll(visibleEntryIds)
    val clearSelection: () -> Unit = { selectedEntryIds = emptySet() }
    val toggleEntry: (Long) -> Unit = { id ->
        selectedEntryIds = if (id in selectedEntryIds) selectedEntryIds - id else selectedEntryIds + id
    }
    // Selecting a novel header (long-press, or tap while in selection mode)
    // toggles every entry under it: if all are already selected, deselect them;
    // otherwise add the ones that aren't. The header's "selected" state is then
    // derived from "all its entries are selected", so unselecting any single
    // chapter automatically un-highlights the header.
    val toggleNovelEntries: (List<Long>) -> Unit = { entryIds ->
        selectedEntryIds = if (entryIds.all { it in selectedEntryIds }) {
            selectedEntryIds - entryIds.toSet()
        } else {
            selectedEntryIds + entryIds
        }
    }

    BackHandler(enabled = selectionMode) { clearSelection() }

    Scaffold(
        topBar = {
            if (selectionMode) {
                SelectionTopBar(
                    count = selectedEntryIds.size,
                    onClear = clearSelection,
                    onSelectAll = { selectedEntryIds = if (allSelected) emptySet() else visibleEntryIds },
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
                            MenuAction(stringResource(R.string.updates_clear), entries.isNotEmpty()) { showClearConfirm = true },
                        )
                    },
                )
            }
        },
        bottomBar = {
            UpdatesSelectionBar(
                visible = selectionMode,
                chapters = selectedEntryIds.mapNotNull { chaptersByEntryId[it] },
                saving = completionSaving,
                // Opening the novel only makes sense for one of them.
                novel = entries.filter { it.id in selectedEntryIds }.distinctBy { it.novelId }.singleOrNull(),
                onSetRead = { viewModel.setEntriesRead(selectedEntryIds, it); clearSelection() },
                onDownload = { viewModel.downloadEntries(selectedEntryIds); clearSelection() },
                onDelete = { viewModel.deleteEntries(selectedEntryIds); clearSelection() },
                onCancelDownload = { viewModel.cancelDownloadEntries(selectedEntryIds); clearSelection() },
                onDeleteDownload = { viewModel.deleteDownloadEntries(selectedEntryIds); clearSelection() },
                onOpenNovel = { onOpenNovel(it.sourcePackage, it.novelUrl); clearSelection() },
            )
        },
    ) { padding ->
        if (loading) {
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
            if (entries.isEmpty()) {
                EmptyUpdates(viewModel::updateLibrary, updateEnabled)
                return@Column
            }
            SwipeTabRow(
                tabs = if (hasSubscribed) listOf(
                    stringResource(R.string.novel_notifications_on),
                    stringResource(R.string.updates_tab_all),
                ) else listOf(stringResource(R.string.updates_title)),
                pagerState = pagerState,
                style = SwipeTabStyle.Primary,
                hideTabRowForSingleTab = true,
            ) { page ->
                val days = daysForPage(page)
                if (days.isEmpty()) {
                    EmptyUpdates(viewModel::updateLibrary, updateEnabled)
                    return@SwipeTabRow
                }
                ScrollToTopBox { listState ->
                    LazyColumn(state = listState) {
                        days.forEach { (dayKeyValue, dayGroups) ->
                            item(key = "day-$dayKeyValue") { DayHeader(dayGroups.first().first.foundAt) }
                            dayGroups.forEach { group ->
                                val single = group.entries.singleOrNull()
                                if (single != null) {
                                    item(key = "single-${single.id}") {
                                        val chapter = chaptersByEntryId[single.id]
                                        UpdateRow(
                                            entry = single,
                                            chapter = chapter ?: stubChapterFromEntry(single),
                                            selected = single.id in selectedEntryIds,
                                            selectionMode = selectionMode,
                                            onClick = {
                                                when {
                                                    selectionMode -> toggleEntry(single.id)
                                                    chapter?.locked == true ->
                                                        onOpenNovel(single.sourcePackage, single.novelUrl)
                                                    else -> onOpenReader(
                                                        single.sourcePackage, single.novelUrl, single.chapterUrl, single.novelId,
                                                    )
                                                }
                                            },
                                            onLongClick = { toggleEntry(single.id) },
                                            onDownload = { chapter?.let(viewModel::downloadChapter) },
                                            onCancelDownload = { chapter?.let(viewModel::cancelDownload) },
                                            onDeleteDownload = { chapter?.let(viewModel::deleteDownload) },
                                            onRedownload = { chapter?.let(viewModel::redownloadChapter) },
                                        )
                                    }
                                    return@forEach
                                }
                                val expanded = groups.isExpanded(group.key)
                                item(key = "group-${group.key}") {
                                    val ids = group.entries.map { it.id }
                                    NovelLogGroupHeader(
                                        coverUrl = group.first.novelThumbnailUrl,
                                        title = group.first.novelTitle,
                                        summary = pluralStringResource(
                                            R.plurals.library_update_new_chapters, ids.size, ids.size,
                                        ),
                                        expanded = expanded,
                                        selected = ids.all { it in selectedEntryIds },
                                        onClick = {
                                            if (selectionMode) toggleNovelEntries(ids) else groups.toggle(group.key)
                                        },
                                        onLongClick = {
                                            if (selectionMode) groups.toggle(group.key) else toggleNovelEntries(ids)
                                        },
                                        onToggleExpanded = { groups.toggle(group.key) },
                                        details = {
                                            LogTime(timeLabel(group.first.foundAt))
                                            if (group.entries.any { it.unlockedFromLocked }) UnlockedTag()
                                        },
                                    )
                                }
                                if (!expanded) return@forEach
                                val shown = groups.visibleRows(group.key, group.entries.size)
                                items(count = shown, key = { "chapter-${group.entries[it].id}" }) { index ->
                                    val entry = group.entries[index]
                                    val chapter = chaptersByEntryId[entry.id]
                                    ChapterItem(
                                        chapter = chapter ?: stubChapterFromEntry(entry),
                                        allowDownloadChanges = entry.sourcePackage != LOCAL_PKG,
                                        selected = entry.id in selectedEntryIds,
                                        selectionMode = selectionMode,
                                        onClick = {
                                            onOpenReader(entry.sourcePackage, entry.novelUrl, entry.chapterUrl, entry.novelId)
                                        },
                                        onLockedClick = { onOpenNovel(entry.sourcePackage, entry.novelUrl) },
                                        onToggleSelection = { toggleEntry(entry.id) },
                                        onDownload = { chapter?.let(viewModel::downloadChapter) },
                                        onCancelDownload = { chapter?.let(viewModel::cancelDownload) },
                                        onDeleteDownload = { chapter?.let(viewModel::deleteDownload) },
                                        onRedownload = { chapter?.let(viewModel::redownloadChapter) },
                                        modifier = Modifier.padding(start = LogChildIndent),
                                    )
                                }
                                if (shown < group.entries.size) {
                                    item(key = "more-${group.key}") {
                                        ShowMoreRow(onClick = { groups.showAll(group.key) })
                                    }
                                }
                            }
                        }
                    }
                }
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
    novel: LibraryUpdateEntity?,
    onSetRead: (Boolean) -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit,
    onCancelDownload: () -> Unit,
    onDeleteDownload: () -> Unit,
    onOpenNovel: (LibraryUpdateEntity) -> Unit,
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

/**
 * Fallback ChapterEntity built from the log snapshot when the real row has been
 * replaced by a later refresh. Keeps the locked badge visible at least.
 */
private fun stubChapterFromEntry(entry: LibraryUpdateEntity): ChapterEntity = ChapterEntity(
    id = entry.id,
    novelId = entry.novelId,
    url = entry.chapterUrl,
    name = entry.chapterName,
    chapterNumber = entry.chapterNumber,
    locked = entry.locked,
)

@Composable
private fun UpdateRow(
    entry: LibraryUpdateEntity,
    chapter: ChapterEntity,
    selected: Boolean,
    selectionMode: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onDeleteDownload: () -> Unit,
    onRedownload: () -> Unit,
) {
    val stateColor = if (chapter.read || chapter.locked) {
        chapterTitleColor(read = chapter.read, locked = chapter.locked)
    } else Color.Unspecified
    NovelLogRow(
        coverUrl = entry.novelThumbnailUrl,
        title = entry.novelTitle,
        titleColor = if (chapter.locked) Color.Unspecified else stateColor,
        selected = selected,
        onClick = onClick,
        onLongClick = onLongClick,
        supporting = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LogSupportingText(entry.chapterName, Modifier.weight(1f, fill = false), stateColor)
                LogTime(timeLabel(entry.foundAt))
                if (entry.unlockedFromLocked) UnlockedTag()
            }
        },
        trailing = {
            ChapterStatusTrailing(
                chapter = chapter,
                allowDownloadChanges = entry.sourcePackage != LOCAL_PKG,
                selectionMode = selectionMode,
                onLockedClick = onClick,
                onDownload = onDownload,
                onCancelDownload = onCancelDownload,
                onDeleteDownload = onDeleteDownload,
                onRedownload = onRedownload,
            )
        },
    )
}

/** Marks chapters the source has just unlocked. */
@Composable
private fun UnlockedTag() {
    Text(
        text = stringResource(R.string.updates_unlocked),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.premiumGold,
        modifier = Modifier
            .clip(MaterialTheme.shapes.extraSmall)
            .background(MaterialTheme.colorScheme.premiumGold.copy(alpha = 0.15f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}
