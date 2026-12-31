package io.grimoire.app.ui.screen.history

import io.grimoire.ui.icon.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.R
import io.grimoire.app.data.book.isAbsentChapter
import io.grimoire.app.ui.component.ActionsMenu
import io.grimoire.app.ui.component.LogHeading
import io.grimoire.app.ui.component.LogSelection
import io.grimoire.app.ui.component.MenuAction
import io.grimoire.app.ui.component.NovelLogList
import io.grimoire.app.ui.component.SwitchPager
import io.grimoire.app.ui.component.dayLabel
import io.grimoire.app.ui.component.rememberDelayedVisibility
import io.grimoire.app.ui.component.rememberLogGroupState
import io.grimoire.app.ui.component.rememberToday
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.component.SelectionAction
import io.grimoire.ui.component.SelectionActionBar
import io.grimoire.ui.component.SelectionTopBar
import java.time.LocalDate

private const val READING_TAB = 0

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(
    onNavigateBack: () -> Unit,
    onOpenReader: (pkg: String, novelUrl: String, chapterUrl: String, novelId: Long?, chapterId: Long) -> Unit,
    onOpenNovel: (pkg: String, novelUrl: String) -> Unit,
    viewModel: HistoryViewModel = hiltViewModel(),
) {
    val reading by viewModel.reading.collectAsState()
    val browsing by viewModel.browsing.collectAsState()
    var showClearConfirm by remember { mutableStateOf(false) }

    val pagerState = rememberPagerState(pageCount = { 2 })
    val onReadingTab = pagerState.currentPage == READING_TAB
    val shownIds = (if (onReadingTab) reading?.ids else browsing?.log?.ids).orEmpty()
    val groups = rememberLogGroupState()
    val selection = remember { LogSelection() }
    // The two pages number their entries on their own, so an id must not go from one to the other.
    LaunchedEffect(onReadingTab) { selection.clear() }
    LaunchedEffect(shownIds) { selection.keepOnly(shownIds) }
    val allSelected = selection.active && selection.containsAll(shownIds)

    BackHandler(enabled = selection.active) { selection.clear() }

    val clearLabel = stringResource(
        if (onReadingTab) R.string.history_clear_reading else R.string.history_clear_browsing,
    )

    Scaffold(
        topBar = {
            if (selection.active) {
                SelectionTopBar(
                    count = selection.ids.size,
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
                visible = selection.active,
                actions = listOf(
                    SelectionAction(
                        label = stringResource(R.string.action_delete),
                        icon = AppIcons.DeleteHistory,
                        destructive = true,
                        onClick = {
                            if (onReadingTab) viewModel.deleteReading(selection.ids)
                            else viewModel.deleteBrowsing(selection.ids)
                            selection.clear()
                        },
                    ),
                ),
                overflow = emptyList(),
            )
        },
    ) { padding ->
        val today = rememberToday()
        val heading: @Composable (LocalDate) -> Unit = { LogHeading(dayLabel(it, today)) }
        SwitchPager(
            tabs = listOf(stringResource(R.string.history_reading), stringResource(R.string.history_browsing)),
            pagerState = pagerState,
            showSwitch = !selection.active,
            modifier = Modifier.padding(padding),
        ) { page, bottomSpace ->
            if (page == READING_TAB) {
                val openChapter: (OpenedChapter) -> Unit = { (entry) ->
                    // The book's file here can be an edition without this chapter.
                    val id = entry.chapterId
                    if (isAbsentChapter(entry.chapterUrl) || id == null) onOpenNovel(entry.sourcePackage, entry.novelUrl)
                    else onOpenReader(entry.sourcePackage, entry.novelUrl, entry.chapterUrl, entry.novelId, id)
                }
                reading?.takeIf { !it.isEmpty }?.let { log ->
                    NovelLogList(
                        log = log,
                        groups = groups,
                        selection = selection,
                        onOpen = { row -> row.single?.let(openChapter) },
                        onOpenChapter = openChapter,
                        bottomSpace = bottomSpace,
                        heading = heading,
                    )
                } ?: NoHistory(loading = reading == null, stringResource(R.string.history_reading_empty))
            } else {
                browsing?.takeIf { !it.log.isEmpty }?.let { (log, novels) ->
                    NovelLogList(
                        log = log,
                        groups = groups,
                        selection = selection,
                        onOpen = { row -> novels[row.ids.first()]?.let { onOpenNovel(it.sourcePackage, it.novelUrl) } },
                        onOpenChapter = {},
                        bottomSpace = bottomSpace,
                        heading = heading,
                    )
                } ?: NoHistory(loading = browsing == null, stringResource(R.string.history_browsing_empty))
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

@Composable
private fun NoHistory(loading: Boolean, message: String) {
    val showLoader = rememberDelayedVisibility(loading)
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (!loading) {
            Text(
                message,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (showLoader) {
            CircularProgressIndicator()
        }
    }
}
