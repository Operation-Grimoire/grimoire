package io.grimoire.app.ui.screen.migrate

import io.grimoire.ui.icon.*
import io.grimoire.ui.component.PlainTooltipIconButton
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.ui.component.AppSearchField
import io.grimoire.app.ui.screen.browse.GlobalSearchMessage
import io.grimoire.app.ui.screen.browse.GlobalSearchResults
import io.grimoire.app.ui.screen.browse.searchFoundNothing
import io.grimoire.app.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MigrateScreen(
    onNavigateBack: () -> Unit,
    onPreviewNovel: (pkg: String, url: String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: MigrateViewModel = hiltViewModel(),
) {
    val visible by viewModel.visible.collectAsState()
    if (visible != true) {
        if (visible == false) androidx.compose.runtime.LaunchedEffect(Unit) { onNavigateBack() }
        return
    }
    val searchQuery by viewModel.searchQuery.collectAsState()
    val searchResults by viewModel.searchResults.collectAsState()
    val isSearching by viewModel.isSearching.collectAsState()
    val submittedQuery by viewModel.submittedQuery.collectAsState()
    val keyboard = LocalSoftwareKeyboardController.current

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    PlainTooltipIconButton(onClick = {
                        keyboard?.hide()
                        onNavigateBack()
                    }, tooltip = stringResource(R.string.action_back)) {
                        Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                title = {
                    AppSearchField(
                        value = searchQuery,
                        onValueChange = viewModel::setQuery,
                        placeholder = stringResource(R.string.global_search_all_placeholder),
                        modifier = Modifier.fillMaxWidth(),
                        onSearch = { viewModel.submitSearch() },
                    )
                },
            )
        },
    ) { padding ->
        when {
            isSearching || searchResults.any { !it.isLoading } -> GlobalSearchResults(
                results = searchResults,
                searching = isSearching,
                libraryKeys = emptySet(),
                onNovelClick = { novel, pkg -> onPreviewNovel(pkg, novel.url) },
                modifier = Modifier.padding(padding),
            )
            else -> GlobalSearchMessage(
                stringResource(
                    if (searchFoundNothing(searchQuery, submittedQuery, isSearching)) R.string.global_search_no_results_found
                    else R.string.global_search_type_all,
                ),
                Modifier.padding(padding),
            )
        }
    }
}
