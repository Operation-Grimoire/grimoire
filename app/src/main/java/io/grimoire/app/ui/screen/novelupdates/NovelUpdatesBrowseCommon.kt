package io.grimoire.app.ui.screen.novelupdates

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.ui.component.CatalogNovelCard
import io.grimoire.app.ui.component.FiltersButton
import io.grimoire.app.ui.component.ListEmptyState
import io.grimoire.app.ui.screen.browse.LoadMoreFooter
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.*

/** Infinite-scroll cover grid + loading/error/empty states shared by the
 *  Rankings/Latest browse screen and the Advanced Search screen. */
@Composable
internal fun NuResultsArea(
    pager: NuListingPager,
    onSeriesClick: (slug: String) -> Unit,
    modifier: Modifier = Modifier,
    gridState: LazyGridState = rememberLazyGridState(),
) {
    val results by pager.results.collectAsState()
    val isLoading by pager.isLoading.collectAsState()
    val hasMore by pager.hasMore.collectAsState()
    val error by pager.error.collectAsState()
    val loadMoreError by pager.loadMoreError.collectAsState()

    val reachedBottom by remember {
        derivedStateOf {
            val last = gridState.layoutInfo.visibleItemsInfo.lastOrNull()
            last != null && last.index >= gridState.layoutInfo.totalItemsCount - 4
        }
    }
    // Keyed on the size too: a short page can leave the end still in view.
    LaunchedEffect(reachedBottom, results.size) {
        if (reachedBottom) pager.loadMore()
    }

    val failure = error
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            isLoading -> CircularProgressIndicator()
            failure != null -> ListEmptyState(
                failure,
                actionLabel = stringResource(R.string.action_retry),
                onAction = pager::retry,
            )
            results.isEmpty() -> ListEmptyState(stringResource(R.string.global_search_no_results))
            else -> LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                state = gridState,
                contentPadding = PaddingValues(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(results, key = { it.url }) { item ->
                    CatalogNovelCard(
                        title = item.title,
                        coverUrl = item.coverUrl,
                        rating = item.rating,
                        onClick = { onSeriesClick(item.slug) },
                    )
                }
                if (hasMore) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        LoadMoreFooter(
                            error = loadMoreError,
                            actionLabel = stringResource(R.string.action_retry),
                            onAction = pager::retry,
                        )
                    }
                }
            }
        }
    }
}

/** "Filters", and "Open website" in the menu: the top-bar actions of every NovelUpdates listing. */
@Composable
internal fun NuListingActions(filtersActive: Boolean, onOpenWebsite: () -> Unit, onFilters: () -> Unit) {
    FiltersButton(active = filtersActive, onClick = onFilters)
    NuOverflowMenu(onOpenWebsite)
}

/** The menu of a NovelUpdates page. */
@Composable
internal fun NuOverflowMenu(onOpenWebsite: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val label = stringResource(R.string.action_more_actions)
    Box {
        PlainTooltipIconButton(onClick = { expanded = true }, tooltip = label) {
            Icon(AppIcons.MoreVert, contentDescription = label)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_open_in_webview)) },
                onClick = { expanded = false; onOpenWebsite() },
            )
        }
    }
}
