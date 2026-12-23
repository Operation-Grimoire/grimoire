package io.grimoire.app.ui.screen.novelupdates

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.R
import io.grimoire.app.data.novelupdates.NuBrowseFilter
import io.grimoire.app.ui.component.AppSearchField
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NovelUpdatesSearchScreen(
    onNavigateBack: () -> Unit,
    onSeriesClick: (slug: String) -> Unit,
    onOpenWebView: (url: String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: NovelUpdatesSearchViewModel = hiltViewModel(),
) {
    val query by viewModel.query.collectAsState()
    val filter by viewModel.filter.collectAsState()
    val tags by viewModel.tags.collectAsState()
    val tagsLoading by viewModel.tagsLoading.collectAsState()

    var showFilters by remember { mutableStateOf(false) }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                        Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                title = {
                    AppSearchField(
                        value = query,
                        onValueChange = viewModel::setQuery,
                        placeholder = stringResource(R.string.nu_search_label),
                        modifier = Modifier.fillMaxWidth(),
                        onSearch = { viewModel.submitSearch() },
                    )
                },
                actions = {
                    NuListingActions(
                        filtersActive = filter.copy(query = null) != NuBrowseFilter(),
                        onOpenWebsite = { onOpenWebView(viewModel.currentPageUrl()) },
                        onFilters = {
                            viewModel.loadTags()
                            showFilters = true
                        },
                    )
                },
            )
        },
    ) { padding ->
        NuResultsArea(viewModel.pager, onSeriesClick, Modifier.padding(padding))
    }

    if (showFilters) {
        NuSearchFilterDialog(
            current = filter,
            tags = tags,
            tagsLoading = tagsLoading,
            onDismiss = { showFilters = false },
            onApply = {
                showFilters = false
                viewModel.applyFilter(it)
            },
        )
    }
}
