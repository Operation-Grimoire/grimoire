package io.grimoire.app.ui.screen.history

import io.grimoire.ui.icon.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.R
import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import io.grimoire.app.ui.component.ActionsMenu
import io.grimoire.app.ui.component.DayHeader
import io.grimoire.app.ui.component.LogChildIndent
import io.grimoire.app.ui.component.LogSupportingText
import io.grimoire.app.ui.component.LogTime
import io.grimoire.app.ui.component.MenuAction
import io.grimoire.app.ui.component.NovelLogGroupHeader
import io.grimoire.app.ui.component.NovelLogRow
import io.grimoire.app.ui.component.ScrollToTopBox
import io.grimoire.app.ui.component.ShowMoreRow
import io.grimoire.app.ui.component.logRowColors
import io.grimoire.app.ui.component.rememberDelayedVisibility
import io.grimoire.app.ui.component.rememberLogGroupState
import io.grimoire.app.ui.component.timeLabel
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.component.SelectionAction
import io.grimoire.ui.component.SelectionActionBar
import io.grimoire.ui.component.SelectionTopBar
import io.grimoire.ui.component.SwipeTabRow
import io.grimoire.ui.component.SwipeTabStyle
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.material3.ListItem

private const val READING_TAB = 0
private const val BROWSING_TAB = 1

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(
    onNavigateBack: () -> Unit,
    onOpenReader: (pkg: String, novelUrl: String, chapterUrl: String, novelId: Long?) -> Unit,
    onOpenNovel: (pkg: String, novelUrl: String) -> Unit,
    viewModel: HistoryViewModel = hiltViewModel(),
) {
    val loadedReading by viewModel.readingEntries.collectAsState()
    val loadedBrowsing by viewModel.browsingEntries.collectAsState()
    val reading = loadedReading.orEmpty()
    val browsing = loadedBrowsing.orEmpty()
    var showClearConfirm by remember { mutableStateOf(false) }

    val pagerState = rememberPagerState(pageCount = { 2 })
    val currentPage = pagerState.currentPage.coerceIn(0, BROWSING_TAB)
    val onReadingTab = currentPage == READING_TAB

    val visibleIds = remember(currentPage, loadedReading, loadedBrowsing) {
        if (onReadingTab) reading.map { it.id }.toSet() else browsing.map { it.id }.toSet()
    }
    var pickedIds by remember { mutableStateOf(emptySet<Long>()) }
    // Entries can leave the page while they are selected, as when hidden categories are locked.
    val selectedIds = remember(pickedIds, visibleIds) { pickedIds intersect visibleIds }
    val selectionMode = selectedIds.isNotEmpty()
    val clearSelection: () -> Unit = { pickedIds = emptySet() }
    // Reading and browsing ids are distinct PK spaces; reset selection when the tab
    // changes so an id can't leak across the two lists.
    LaunchedEffect(currentPage) { clearSelection() }

    val readingDays = remember(loadedReading) {
        bucketByDay(reading) { it.openedAt }.map { (day, entries) -> day to groupConsecutiveByNovel(entries) }
    }
    val browsingDays = remember(loadedBrowsing) { bucketByDay(browsing) { it.openedAt } }

    val allSelected = selectionMode && selectedIds.containsAll(visibleIds)

    val toggle: (Long) -> Unit = { id ->
        pickedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
    }
    // Selecting a reading group's header toggles every chapter under it.
    val toggleAll: (List<Long>) -> Unit = { ids ->
        pickedIds = if (ids.all { it in selectedIds }) selectedIds - ids.toSet() else selectedIds + ids
    }
    val groups = rememberLogGroupState()
    val openEntry: (ReadingHistoryEntity) -> Unit = { entry ->
        if (selectionMode) toggle(entry.id)
        else onOpenReader(entry.sourcePackage, entry.novelUrl, entry.chapterUrl, entry.novelId)
    }

    BackHandler(enabled = selectionMode) { clearSelection() }

    val clearLabel = stringResource(
        if (onReadingTab) R.string.history_clear_reading else R.string.history_clear_browsing,
    )

    Scaffold(
        topBar = {
            if (selectionMode) {
                SelectionTopBar(
                    count = selectedIds.size,
                    onClear = clearSelection,
                    onSelectAll = { pickedIds = if (allSelected) emptySet() else visibleIds },
                    allSelected = allSelected,
                )
            } else {
                TopAppBar(
                    navigationIcon = {
                        PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                            Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                        }
                    },
                    title = { Text(stringResource(R.string.history_title)) },
                    actions = {
                        // Never disabled: with entries left out, that would tell whether there are any.
                        ActionsMenu(MenuAction(clearLabel) { showClearConfirm = true })
                    },
                )
            }
        },
        bottomBar = {
            SelectionActionBar(
                visible = selectionMode,
                actions = listOf(
                    SelectionAction(
                        label = stringResource(R.string.action_delete),
                        icon = AppIcons.DeleteHistory,
                        destructive = true,
                        onClick = {
                            if (onReadingTab) viewModel.deleteReading(selectedIds)
                            else viewModel.deleteBrowsing(selectedIds)
                            clearSelection()
                        },
                    ),
                ),
                overflow = emptyList(),
            )
        },
    ) { padding ->
        SwipeTabRow(
            tabs = listOf(
                stringResource(R.string.history_reading),
                stringResource(R.string.history_browsing),
            ),
            modifier = Modifier.padding(padding),
            pagerState = pagerState,
            style = SwipeTabStyle.Primary,
        ) { page ->
            if (page == READING_TAB) {
                HistoryList(loadedReading?.isEmpty(), stringResource(R.string.history_reading_empty)) {
                    readingDays.forEach { (day, dayGroups) ->
                        item(key = "r-day-$day") { DayHeader(dayGroups.first().first.openedAt) }
                        // Consecutive chapters of the same novel within a day collapse into
                        // one expandable group (newest-first), so a reading session reads as
                        // a single entry rather than a stack of near-identical rows.
                        dayGroups.forEach { group ->
                            val single = group.entries.singleOrNull()
                            if (single != null) {
                                item(key = "r-${single.id}") {
                                    HistoryRow(
                                        coverUrl = single.novelThumbnailUrl,
                                        title = single.novelTitle,
                                        chapterName = single.chapterName,
                                        openedAt = single.openedAt,
                                        selected = single.id in selectedIds,
                                        onClick = { openEntry(single) },
                                        onLongClick = { toggle(single.id) },
                                    )
                                }
                                return@forEach
                            }
                            val expanded = groups.isExpanded(group.key)
                            item(key = "r-group-${group.key}") {
                                val ids = group.entries.map { it.id }
                                NovelLogGroupHeader(
                                    coverUrl = group.first.novelThumbnailUrl,
                                    title = group.first.novelTitle,
                                    summary = pluralStringResource(R.plurals.history_chapter_count, ids.size, ids.size),
                                    time = timeLabel(group.first.openedAt),
                                    expanded = expanded,
                                    selected = ids.all { it in selectedIds },
                                    onClick = { if (selectionMode) toggleAll(ids) else groups.toggle(group.key) },
                                    onLongClick = { if (selectionMode) groups.toggle(group.key) else toggleAll(ids) },
                                    onToggleExpanded = { groups.toggle(group.key) },
                                )
                            }
                            if (!expanded) return@forEach
                            val shown = groups.visibleRows(group.key, group.entries.size)
                            items(shown, key = { "r-ch-${group.entries[it].id}" }) { index ->
                                val entry = group.entries[index]
                                ReadingChildRow(
                                    chapterName = entry.chapterName,
                                    selected = entry.id in selectedIds,
                                    onClick = { openEntry(entry) },
                                    onLongClick = { toggle(entry.id) },
                                )
                            }
                            if (shown < group.entries.size) {
                                item(key = "r-more-${group.key}") {
                                    ShowMoreRow(onClick = { groups.showAll(group.key) })
                                }
                            }
                        }
                    }
                }
            } else {
                HistoryList(loadedBrowsing?.isEmpty(), stringResource(R.string.history_browsing_empty)) {
                    browsingDays.forEach { (day, entries) ->
                        item(key = "b-day-$day") { DayHeader(entries.first().openedAt) }
                        items(entries, key = { "b-${it.id}" }) { entry ->
                            HistoryRow(
                                coverUrl = entry.novelThumbnailUrl,
                                title = entry.novelTitle,
                                chapterName = null,
                                openedAt = entry.openedAt,
                                selected = entry.id in selectedIds,
                                onClick = {
                                    if (selectionMode) toggle(entry.id)
                                    else onOpenNovel(entry.sourcePackage, entry.novelUrl)
                                },
                                onLongClick = { toggle(entry.id) },
                            )
                        }
                    }
                }
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = {
                Text(
                    stringResource(
                        if (onReadingTab) R.string.history_clear_reading_title
                        else R.string.history_clear_browsing_title,
                    ),
                )
            },
            text = {
                val warning = stringResource(R.string.action_cannot_be_undone)
                Text(if (onReadingTab) stringResource(R.string.history_clear_reading_chart) + "\n" + warning else warning)
            },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    if (onReadingTab) viewModel.clearReading() else viewModel.clearBrowsing()
                }) { Text(clearLabel, color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

/** One tab. [isEmpty] is null while its entries load. */
@Composable
private fun HistoryList(isEmpty: Boolean?, emptyMessage: String, content: LazyListScope.() -> Unit) {
    val showLoader = rememberDelayedVisibility(isEmpty == null)
    if (isEmpty == false) {
        ScrollToTopBox { listState -> LazyColumn(state = listState, content = content) }
        return
    }
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (isEmpty == true) {
            Text(
                emptyMessage,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (showLoader) {
            CircularProgressIndicator()
        }
    }
}

@Composable
private fun HistoryRow(
    coverUrl: String?,
    title: String,
    chapterName: String?,
    openedAt: Long,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    NovelLogRow(
        coverUrl = coverUrl,
        title = title,
        selected = selected,
        onClick = onClick,
        onLongClick = onLongClick,
        supporting = chapterName?.let { { LogSupportingText(it) } },
        trailing = { LogTime(timeLabel(openedAt)) },
    )
}

/** A chapter row nested under a group header. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ReadingChildRow(
    chapterName: String,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    ListItem(
        colors = logRowColors(selected),
        headlineContent = {
            Text(
                text = chapterName,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        modifier = Modifier
            .padding(start = LogChildIndent)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
    )
}
