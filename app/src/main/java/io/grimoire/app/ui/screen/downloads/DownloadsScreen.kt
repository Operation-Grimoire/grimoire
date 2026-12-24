package io.grimoire.app.ui.screen.downloads

import androidx.compose.material3.TextButton
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import io.grimoire.ui.icon.*
import androidx.activity.compose.BackHandler
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.component.SelectionAction
import io.grimoire.ui.component.SelectionActionBar
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import coil.compose.AsyncImage
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.download.canManageDownloads
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.ui.settings.LocalSettingHighlight
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.settingAnchor
import io.grimoire.app.ui.settings.titleText
import io.grimoire.ui.component.SelectionTopBar
import io.grimoire.app.R

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun DownloadsScreen(
    viewModel: DownloadsViewModel = hiltViewModel(),
    onNavigateBack: () -> Unit,
    onOpenReader: (route: String) -> Unit,
) {
    // `downloads` is already grouped, sorted, and narrowed to the active filter off the
    // main thread by the ViewModel — the screen renders sections as-is, no per-frame work.
    val uiState by viewModel.downloads.collectAsState()
    val currentDownloads = uiState?.novels
    val selectedStatusFilters by viewModel.activeStatusFilters.collectAsState()
    val isPaused by viewModel.isPaused.collectAsState()
    val concurrency by viewModel.concurrency.collectAsState()
    var expandedNovels by remember { mutableStateOf(setOf<Long>()) }
    var showSettings by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState()
    // Search asks for a setting that is in the sheet, so the sheet opens for it.
    val requestedSetting = LocalSettingHighlight.current?.requested
    LaunchedEffect(requestedSetting) {
        if (requestedSetting == SettingEntry.ParallelDownloads) showSettings = true
    }

    var selectedChapterIds by remember { mutableStateOf(emptySet<Long>()) }
    val selectionMode = selectedChapterIds.isNotEmpty()
    val clearSelection: () -> Unit = { selectedChapterIds = emptySet() }
    val toggleChapter: (Long) -> Unit = { id ->
        selectedChapterIds = if (id in selectedChapterIds) selectedChapterIds - id else selectedChapterIds + id
    }
    // Header tap toggles every visible (filtered) chapter under the novel:
    // if all of them are already selected the whole novel deselects, otherwise
    // any unselected ones are added. The header's "selected" highlight is then
    // derived from "all my visible chapters are selected".
    val toggleNovelChapters: (List<Long>) -> Unit = { chapterIds ->
        selectedChapterIds = if (chapterIds.all { it in selectedChapterIds }) {
            selectedChapterIds - chapterIds.toSet()
        } else {
            selectedChapterIds + chapterIds
        }
    }

    BackHandler(enabled = selectionMode) { clearSelection() }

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
            if (selectionMode) {
                SelectionTopBar(
                    count = selectedChapterIds.size,
                    onClear = clearSelection,
                    onSelectAll = {
                        val visibleChapterIds = (currentDownloads ?: emptyList())
                            .flatMap { nd -> nd.chapters }
                            .map { it.id }
                            .toSet()
                        selectedChapterIds = if (selectedChapterIds.containsAll(visibleChapterIds)) {
                            emptySet()
                        } else {
                            visibleChapterIds
                        }
                    },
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
                        if (!currentDownloads.isNullOrEmpty()) {
                            TextButton(onClick = viewModel::togglePause) {
                                Text(stringResource(if (isPaused) R.string.action_resume else R.string.action_pause))
                            }
                        }
                        PlainTooltipIconButton(onClick = { showSettings = true }, tooltip = stringResource(R.string.action_settings)) {
                            Icon(AppIcons.Settings, contentDescription = stringResource(R.string.action_settings))
                        }
                    },
                )
            }
        },
        bottomBar = {
            val target = resolveTargets(currentDownloads, selectedChapterIds)
            val actions = downloadActions(target)
            SelectionActionBar(
                visible = selectionMode,
                actions = listOf(
                    SelectionAction(
                        icon = AppIcons.Close,
                        label = stringResource(R.string.action_cancel),
                        enabled = actions.cancel.isNotEmpty(),
                        onClick = {
                            actions.cancel.forEach { viewModel.cancel(it) }
                            clearSelection()
                        },
                    ),
                    SelectionAction(
                        icon = AppIcons.Refresh,
                        label = stringResource(R.string.action_retry),
                        enabled = actions.retry.isNotEmpty(),
                        onClick = {
                            actions.retry.forEach { viewModel.retryChapter(it) }
                            clearSelection()
                        },
                    ),
                    SelectionAction(
                        icon = AppIcons.Delete,
                        label = stringResource(R.string.action_delete),
                        enabled = actions.delete.isNotEmpty(),
                        destructive = true,
                        onClick = {
                            actions.delete.forEach { viewModel.deleteDownload(it) }
                            clearSelection()
                        },
                    ),
                ),
                overflow = listOf(
                    SelectionAction(
                        label = stringResource(R.string.downloads_move_to_top),
                        enabled = actions.queued,
                        onClick = {
                            target.novelIds.forEach { viewModel.moveToTopOfQueue(it) }
                            clearSelection()
                        },
                    ),
                    SelectionAction(
                        label = stringResource(R.string.downloads_redownload),
                        enabled = actions.downloadAgain.isNotEmpty(),
                        onClick = {
                            viewModel.redownloadChapters(actions.downloadAgain)
                            clearSelection()
                        },
                    ),
                    SelectionAction(
                        label = stringResource(R.string.downloads_cancel_failed),
                        enabled = actions.retry.isNotEmpty(),
                        onClick = {
                            target.novelIds.forEach { viewModel.cancelAllFailed(it) }
                            clearSelection()
                        },
                    ),
                ),
            )
        },
    ) { padding ->
        val state = uiState
        when {
            state == null -> Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
            // Nothing downloading or downloaded at all — no filter to show.
            !state.hasAnyDownloads -> Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    stringResource(R.string.downloads_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            else -> Column(modifier = Modifier.fillMaxSize().padding(padding)) {
                // The filter stays visible even when the active selection matches
                // nothing — hiding it left no way to un-filter (#317).
                val filters = visibleStatusFilters(state.statusCounts, selectedStatusFilters)
                if (filters.isNotEmpty()) StatusFilterChips(
                    filters = filters,
                    counts = state.statusCounts,
                    selected = selectedStatusFilters,
                    onToggle = viewModel::toggleStatusFilter,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
                if (state.novels.isEmpty()) {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            stringResource(R.string.downloads_no_filter_matches),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(onClick = viewModel::clearStatusFilters) {
                            Text(stringResource(R.string.downloads_clear_filters))
                        }
                    }
                } else io.grimoire.app.ui.component.ScrollToTopBox { listState ->
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {

                state.novels.forEach { novelDownloads ->
                    // Already filtered by the ViewModel — novels with no matching chapters
                    // were dropped, so chapters is non-empty here.
                    val visibleChapters = novelDownloads.chapters
                    val novelId = novelDownloads.novel.id
                    val isCollapsed = novelId !in expandedNovels

                    item(key = "header_$novelId") {
                        val toggleCollapse = {
                            expandedNovels = if (isCollapsed) {
                                expandedNovels + novelId
                            } else {
                                expandedNovels - novelId
                            }
                        }
                        val filteredIds = visibleChapters.map { it.id }
                        NovelDownloadHeader(
                            novelDownloads = novelDownloads,
                            collapsed = isCollapsed,
                            selected = filteredIds.all { it in selectedChapterIds },
                            onClick = {
                                if (selectionMode) toggleNovelChapters(filteredIds)
                                else toggleCollapse()
                            },
                            onLongClick = {
                                if (selectionMode) toggleCollapse()
                                else toggleNovelChapters(filteredIds)
                            },
                            selectionMode = selectionMode,
                        )
                    }

                    if (!isCollapsed) {
                        items(items = visibleChapters, key = { it.id }) { chapter ->
                            ChildRail {
                            ChapterDownloadItem(
                                chapter = chapter,
                                allowDownloadChanges = canManageDownloads(novelDownloads.novel.sourceId),
                                selected = chapter.id in selectedChapterIds,
                                selectionMode = selectionMode,
                                onClick = {
                                    if (selectionMode) {
                                        toggleChapter(chapter.id)
                                    } else {
                                        onOpenReader(viewModel.readerRoute(novelDownloads.novel, chapter))
                                    }
                                },
                                onLongClick = { toggleChapter(chapter.id) },
                                onCancel = { viewModel.cancel(chapter) },
                                onRetry = { viewModel.retryChapter(chapter) },
                                onDelete = { viewModel.deleteDownload(chapter) },
                                onRedownload = { viewModel.redownloadChapter(chapter) },
                            )
                            }
                        }
                    }

                    item(key = "divider_$novelId") {
                        HorizontalDivider(modifier = Modifier.padding(top = 4.dp))
                    }
                }
                }
            }
            }
        }
    }
}

/**
 * Wraps a chapter row belonging to an expanded novel group, drawing a vertical
 * rail down its left edge so the nesting under the group header reads at a
 * glance — the same idiom as the updates page. The rail is centered under the
 * header's 48dp cover (16dp padding + 24dp half-cover = 40dp).
 */
@Composable
private fun ChildRail(content: @Composable () -> Unit) {
    val railColor = MaterialTheme.colorScheme.outlineVariant
    Row(modifier = Modifier.height(IntrinsicSize.Min)) {
        Box(
            modifier = Modifier
                .width(48.dp)
                .fillMaxHeight()
                .drawBehind {
                    val x = 40.dp.toPx()
                    drawLine(
                        color = railColor,
                        start = Offset(x, 0f),
                        end = Offset(x, size.height),
                        strokeWidth = 2.dp.toPx(),
                    )
                },
        )
        Box(modifier = Modifier.weight(1f)) { content() }
    }
}

/** One chip per download status, with how many chapters have it. */
@Composable
private fun StatusFilterChips(
    filters: List<DownloadStatusFilter>,
    counts: Map<DownloadStatusFilter, Int>,
    selected: Set<DownloadStatusFilter>,
    onToggle: (DownloadStatusFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        filters.forEach { filter ->
            FilterChip(
                selected = filter in selected,
                onClick = { onToggle(filter) },
                label = { Text("${stringResource(filter.labelRes)} ${counts[filter] ?: 0}") },
            )
        }
    }
}

/**
 * The chapters an action should touch, plus the set of novels they belong to —
 * needed for novel-scoped operations like "Clear failed downloads" and "Move to top".
 */
internal data class SelectionTargets(
    val novelIds: Set<Long>,
    val chapters: List<ChapterEntity>,
    val editableChapters: List<ChapterEntity>,
)

internal fun resolveTargets(
    downloads: List<NovelDownloads>?,
    selectedChapterIds: Set<Long>,
): SelectionTargets {
    if (downloads == null) return SelectionTargets(emptySet(), emptyList(), emptyList())
    val chapters = mutableListOf<ChapterEntity>()
    val novels = mutableSetOf<Long>()
    val editableChapters = mutableListOf<ChapterEntity>()
    downloads.forEach { nd ->
        nd.chapters.forEach { ch ->
            if (ch.id in selectedChapterIds) {
                chapters.add(ch)
                if (canManageDownloads(nd.novel.sourceId)) editableChapters.add(ch)
                novels.add(nd.novel.id)
            }
        }
    }
    return SelectionTargets(novels, chapters, editableChapters)
}

/** What each action of the selection bar would touch. An empty one is off. */
internal data class DownloadActions(
    val queued: Boolean,
    val cancel: List<ChapterEntity>,
    val retry: List<ChapterEntity>,
    val delete: List<ChapterEntity>,
    val downloadAgain: List<ChapterEntity>,
)

internal fun downloadActions(target: SelectionTargets) = DownloadActions(
    queued = target.chapters.any { it.downloadStatus in ChapterDownloadStatus.QUEUED_ORDINALS },
    cancel = target.chapters.filter { it.downloadStatus in ChapterDownloadStatus.IN_FLIGHT_ORDINALS },
    retry = target.editableChapters.filter { it.downloadStatus in ChapterDownloadStatus.ERROR_ORDINALS },
    delete = target.editableChapters.filter { it.downloadStatus == ChapterDownloadStatus.DOWNLOADED.ordinal },
    downloadAgain = target.editableChapters.filter {
        !it.locked && (
            it.downloadStatus == ChapterDownloadStatus.DOWNLOADED.ordinal ||
                it.downloadStatus == ChapterDownloadStatus.REDOWNLOAD_ERROR.ordinal
            )
    },
)

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun NovelDownloadHeader(
    novelDownloads: NovelDownloads,
    collapsed: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    selectionMode: Boolean,
) {
    // Counts are precomputed off the main thread in the ViewModel (over the full, unfiltered
    // chapter set) so the header shows the complete tally even while a filter is active.
    val counts = novelDownloads.counts
    val stats = buildList {
        if (counts.downloaded > 0) add(pluralStringResource(R.plurals.downloads_count_downloaded, counts.downloaded, counts.downloaded))
        if (counts.queued > 0) add(pluralStringResource(R.plurals.downloads_count_queued, counts.queued, counts.queued))
        if (counts.downloading > 0) add(pluralStringResource(R.plurals.downloads_count_downloading, counts.downloading, counts.downloading))
        if (counts.error > 0) add(pluralStringResource(R.plurals.downloads_count_failed, counts.error, counts.error))
    }

    val collapseLabel = stringResource(if (collapsed) R.string.action_expand else R.string.action_collapse)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else Color.Transparent)
            .combinedClickable(
                onClickLabel = if (selectionMode) null else collapseLabel,
                onClick = onClick,
                onLongClickLabel = if (selectionMode) collapseLabel else null,
                onLongClick = onLongClick,
            )
            .padding(start = 16.dp, end = 20.dp, top = 12.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AsyncImage(
            model = novelDownloads.novel.thumbnailUrl,
            contentDescription = null,
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(6.dp)),
            contentScale = ContentScale.Crop,
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = novelDownloads.novel.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                stats.forEach { stat ->
                    Text(
                        text = stat,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        // Only shows the state: the row itself opens and closes the group.
        Icon(
            if (collapsed) AppIcons.ExpandMore else AppIcons.ExpandLess,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun ChapterDownloadItem(
    chapter: ChapterEntity,
    allowDownloadChanges: Boolean,
    selected: Boolean,
    selectionMode: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onDelete: () -> Unit,
    onRedownload: () -> Unit,
) {
    val status = ChapterDownloadStatus.entries.getOrElse(chapter.downloadStatus) { ChapterDownloadStatus.NONE }

    ListItem(
        modifier = Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick),
        colors = if (selected) {
            ListItemDefaults.colors(
                containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
            )
        } else ListItemDefaults.colors(),
        headlineContent = {
            Text(chapter.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        leadingContent = {
            when (status) {
                ChapterDownloadStatus.QUEUED,
                ChapterDownloadStatus.REDOWNLOAD_QUEUED -> Icon(
                    AppIcons.HourglassEmpty,
                    contentDescription = stringResource(R.string.status_queued),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
                ChapterDownloadStatus.DOWNLOADING,
                ChapterDownloadStatus.REDOWNLOADING -> CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                )
                ChapterDownloadStatus.DOWNLOADED -> Icon(
                    AppIcons.DownloadDone,
                    contentDescription = stringResource(R.string.status_downloaded),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                ChapterDownloadStatus.ERROR,
                ChapterDownloadStatus.REDOWNLOAD_ERROR -> Icon(
                    AppIcons.ErrorOutline,
                    contentDescription = stringResource(R.string.status_error),
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(20.dp),
                )
                ChapterDownloadStatus.NONE -> Spacer(modifier = Modifier.size(20.dp))
            }
        },
        trailingContent = if (selectionMode || !allowDownloadChanges) {
            null
        } else {
            {
                when (status) {
                    ChapterDownloadStatus.QUEUED,
                    ChapterDownloadStatus.REDOWNLOAD_QUEUED -> TextButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) }
                    ChapterDownloadStatus.ERROR,
                    ChapterDownloadStatus.REDOWNLOAD_ERROR -> TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
                    ChapterDownloadStatus.DOWNLOADED -> {
                        var menuExpanded by remember { mutableStateOf(false) }
                        Box {
                            PlainTooltipIconButton(onClick = { menuExpanded = true }, tooltip = stringResource(R.string.downloads_delete_options)) {
                                Icon(AppIcons.MoreVert, contentDescription = stringResource(R.string.downloads_delete_options))
                            }
                            DropdownMenu(
                                expanded = menuExpanded,
                                onDismissRequest = { menuExpanded = false },
                            ) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.downloads_redownload)) },
                                    onClick = {
                                        menuExpanded = false
                                        onRedownload()
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.downloads_delete_download)) },
                                    onClick = {
                                        menuExpanded = false
                                        onDelete()
                                    },
                                )
                            }
                        }
                    }
                    else -> Spacer(modifier = Modifier.width(48.dp))
                }
            }
        },
    )
}
