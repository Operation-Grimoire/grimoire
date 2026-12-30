package io.grimoire.app.ui.screen.library

import io.grimoire.app.data.library.cloudKey
import io.grimoire.app.ui.component.ScrollToTopButton
import io.grimoire.app.ui.component.showScrollToTop
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.data.local.entity.NovelChapterStats
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.preferences.LibraryDisplayMode
import io.grimoire.ui.library.CloudBookState
import kotlinx.coroutines.launch

/** Room for the floating search and filter pill, under the last row and the button to the top. */
private val BottomToolbarSpace = 88.dp

/**
 * The novels of one library tab, as a grid or list. A change of [scrollToTopSignal] scrolls
 * back to the top.
 */
@Composable
internal fun LibraryNovels(
    novels: List<NovelEntity>,
    chapterStats: Map<Long, NovelChapterStats>,
    badges: LibraryBadges,
    epubSourceIds: Set<Long>,
    cloudBooks: Map<String, CloudBookState>,
    displayMode: LibraryDisplayMode,
    gridColumns: Int,
    selectedIds: Set<Long>,
    onOpen: (NovelEntity) -> Unit,
    onToggleSelection: (Long) -> Unit,
    scrollToTopSignal: Int,
) {
    val scope = rememberCoroutineScope()
    val onClick: (NovelEntity) -> Unit = { novel ->
        if (selectedIds.isNotEmpty()) onToggleSelection(novel.id) else onOpen(novel)
    }
    if (displayMode == LibraryDisplayMode.GRID) {
        val state = rememberLazyGridState()
        val showToTop by state.showScrollToTop()
        OnScrollToTopSignal(scrollToTopSignal) { state.animateScrollToItem(0) }
        Box(Modifier.fillMaxSize()) {
            LazyVerticalGrid(
                state = state,
                columns = GridCells.Fixed(gridColumns),
                contentPadding = PaddingValues(start = 8.dp, top = 8.dp, end = 8.dp, bottom = BottomToolbarSpace),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(novels, key = { it.id }) { novel ->
                    NovelCard(
                        novel = novel,
                        stats = chapterStats[novel.id],
                        badges = badges,
                        isEpub = novel.isEpubType(epubSourceIds),
                        cloud = cloudBooks[novel.cloudKey],
                        selected = novel.id in selectedIds,
                        selectionMode = selectedIds.isNotEmpty(),
                        onClick = { onClick(novel) },
                        onLongClick = { onToggleSelection(novel.id) },
                    )
                }
            }
            ScrollToTopButton(
                visible = showToTop,
                onClick = { scope.launch { state.animateScrollToItem(0) } },
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = BottomToolbarSpace),
            )
        }
    } else {
        val state = rememberLazyListState()
        val showToTop by state.showScrollToTop()
        OnScrollToTopSignal(scrollToTopSignal) { state.animateScrollToItem(0) }
        Box(Modifier.fillMaxSize()) {
            LazyColumn(
                state = state,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = BottomToolbarSpace),
            ) {
                items(novels, key = { it.id }) { novel ->
                    NovelRow(
                        novel = novel,
                        stats = chapterStats[novel.id],
                        badges = badges,
                        isEpub = novel.isEpubType(epubSourceIds),
                        cloud = cloudBooks[novel.cloudKey],
                        selected = novel.id in selectedIds,
                        selectionMode = selectedIds.isNotEmpty(),
                        onClick = { onClick(novel) },
                        onLongClick = { onToggleSelection(novel.id) },
                    )
                }
            }
            ScrollToTopButton(
                visible = showToTop,
                onClick = { scope.launch { state.animateScrollToItem(0) } },
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = BottomToolbarSpace),
            )
        }
    }
}

/** Runs [scroll] when [signal] changes, but not for the value it was first shown with. */
@Composable
private fun OnScrollToTopSignal(signal: Int, scroll: suspend () -> Unit) {
    val initial = remember { signal }
    LaunchedEffect(signal) { if (signal != initial) scroll() }
}

/** What an empty tab says, with the way out where there is one. */
@Composable
internal fun LibraryEmptyState(
    kind: LibraryEmptyKind,
    searching: Boolean,
    filterActive: Boolean,
    onClearSearch: () -> Unit,
    onClearFilters: () -> Unit,
    onBrowse: () -> Unit,
    onImportBook: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        Text(
            stringResource(
                when (kind) {
                    LibraryEmptyKind.EMPTY_LIBRARY -> R.string.library_empty_title
                    LibraryEmptyKind.EMPTY_CATEGORY -> R.string.library_category_empty
                    LibraryEmptyKind.NOTHING_TO_SHOW -> R.string.library_nothing_to_show
                    LibraryEmptyKind.NO_MATCHES -> R.string.library_no_matches
                },
            ),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        when (kind) {
            LibraryEmptyKind.EMPTY_LIBRARY -> Column(
                modifier = Modifier.width(IntrinsicSize.Max),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(onClick = onBrowse, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.library_browse_sources))
                }
                OutlinedButton(onClick = onImportBook, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.library_import_epub))
                }
            }
            LibraryEmptyKind.NO_MATCHES -> {
                if (searching) {
                    TextButton(onClick = onClearSearch) { Text(stringResource(R.string.action_clear_search)) }
                }
                if (filterActive) {
                    TextButton(onClick = onClearFilters) { Text(stringResource(R.string.library_clear_filters)) }
                }
            }
            LibraryEmptyKind.EMPTY_CATEGORY, LibraryEmptyKind.NOTHING_TO_SHOW -> Unit
        }
    }
}
