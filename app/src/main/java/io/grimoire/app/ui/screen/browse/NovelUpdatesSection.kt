package io.grimoire.app.ui.screen.browse

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.data.novelupdates.NuInfoState
import io.grimoire.app.data.novelupdates.NuSearchResult
import io.grimoire.app.ui.component.AppSearchField
import io.grimoire.app.ui.component.CatalogNovelCover
import io.grimoire.app.ui.component.ListEmptyState
import io.grimoire.app.ui.component.dialog.FullScreenDialog
import io.grimoire.ui.icon.*

/**
 * One row that leads to this novel's NovelUpdates page, or to linking it. Everything
 * NovelUpdates knows about the series is on that page.
 */
@Composable
internal fun NovelUpdatesRow(
    state: NuInfoState,
    onLoad: () -> Unit,
    onOpenSeries: (slug: String) -> Unit,
    onChooseSeries: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val action: Pair<Int, () -> Unit>? = when (state) {
        is NuInfoState.Matched -> R.string.nu_wrong_series to onChooseSeries
        is NuInfoState.Ambiguous -> R.string.nu_choose_match to onChooseSeries
        is NuInfoState.NotFound -> R.string.nu_link_manually to onChooseSeries
        else -> null
    }
    val supporting = when (state) {
        is NuInfoState.Matched -> state.series.title
        is NuInfoState.Ambiguous -> stringResource(R.string.nu_multiple_matches)
        is NuInfoState.NotFound -> stringResource(R.string.nu_no_match)
        is NuInfoState.Error -> stringResource(R.string.nu_unavailable)
        else -> null
    }
    ListItem(
        headlineContent = {
            Text(stringResource(if (state is NuInfoState.NotLoaded) R.string.nu_load else R.string.nu_title))
        },
        supportingContent = supporting?.let {
            { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        },
        leadingContent = { Icon(AppIcons.AutoStories, contentDescription = null) },
        trailingContent = when {
            state is NuInfoState.Loading -> {
                { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp) }
            }
            // A link to a series that was renamed or removed fails on every retry, so it can be replaced.
            state is NuInfoState.Error -> {
                {
                    Column(horizontalAlignment = Alignment.End) {
                        TextButton(onClick = onLoad) { Text(stringResource(R.string.action_retry)) }
                        TextButton(onClick = onChooseSeries) { Text(stringResource(R.string.nu_link_manually)) }
                    }
                }
            }
            action != null -> {
                { TextButton(onClick = action.second) { Text(stringResource(action.first)) } }
            }
            else -> null
        },
        modifier = when (state) {
            is NuInfoState.NotLoaded -> modifier.clickable(onClick = onLoad)
            is NuInfoState.Matched -> modifier.clickable { onOpenSeries(state.series.slug) }
            else -> modifier
        },
    )
}

/** Picks the NovelUpdates series for this novel: the matches already found, or a search. */
@Composable
internal fun LinkNovelUpdatesDialog(
    initialQuery: String,
    viewModel: NovelDetailViewModel,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf(initialQuery) }
    val results by viewModel.nuSearchResults.collectAsState()
    val searching by viewModel.nuSearching.collectAsState()

    LaunchedEffect(Unit) { viewModel.openNuPicker(initialQuery) }

    FullScreenDialog(title = stringResource(R.string.nu_link_title), onDismiss = onDismiss) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            AppSearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = stringResource(R.string.nu_search_label),
                onSearch = { viewModel.searchNovelUpdates(query) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
            val found = results
            when {
                searching -> Box(Modifier.fillMaxWidth().padding(24.dp), Alignment.Center) {
                    CircularProgressIndicator()
                }
                found == null -> Unit
                found.isEmpty() -> ListEmptyState(stringResource(R.string.nu_search_empty))
                else -> LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                    items(found, key = { it.url }) { result ->
                        SearchResultRow(result) {
                            viewModel.linkNovelUpdates(result.slug)
                            onDismiss()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchResultRow(result: NuSearchResult, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        CatalogNovelCover(result.coverUrl, contentDescription = null, modifier = Modifier.width(64.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                result.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            listOfNotNull(result.language, result.stats).forEach {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
