package io.grimoire.app.ui.screen.browse

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.grimoire.api.model.novel.Novel
import io.grimoire.app.R
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.ui.component.AppSearchField
import io.grimoire.app.ui.component.CatalogNovelCard
import io.grimoire.app.ui.component.LibraryRemovalHost
import io.grimoire.app.ui.component.NovelQuickViewSheet
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.component.SwipeTabRow
import io.grimoire.ui.component.SwipeTabStyle
import io.grimoire.ui.icon.*

/** Views over one search. Pinned is offered only when something is pinned. */
private enum class SearchTab { PINNED, WITH_RESULTS, ALL }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlobalSearchScreen(
    onNavigateBack: () -> Unit,
    onNovelClick: (Novel, sourcePkg: String) -> Unit = { _, _ -> },
    onChapterClick: (pkg: String, novelUrl: String, chapter: ChapterEntity) -> Unit = { _, _, _ -> },
    onNavigateToSourceSearch: (packageName: String, query: String) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
    viewModel: BrowseViewModel,
) {
    val search = viewModel.search
    val searchQuery by search.searchQuery.collectAsState()
    val searchResults by search.searchResults.collectAsState()
    val isSearching by search.isSearching.collectAsState()
    val libraryKeys by viewModel.libraryKeys.collectAsState()
    val pinned by viewModel.pinnedPackages.collectAsState()
    val submittedQuery by search.submittedQuery.collectAsState()

    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var quickView by remember { mutableStateOf<Pair<Novel, String>?>(null) }

    val tabs = if (pinned?.isEmpty() == true) SearchTab.entries - SearchTab.PINNED else SearchTab.entries
    val pagerState = key(tabs.size) { rememberPagerState(pageCount = { tabs.size }) }
    val tab = tabs[pagerState.currentPage.coerceIn(tabs.indices)]

    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    // A search submitted from the Pinned tab only queried pinned sources; the
    // first visit to a wider tab sends the query to the rest.
    LaunchedEffect(tab, submittedQuery, searchResults.isEmpty()) {
        if (tab != SearchTab.PINNED && submittedQuery != null && searchResults.isNotEmpty()) {
            search.extendSearchToAllSources()
        }
    }

    // The quick view shows its own messages. One it had no time for comes here.
    val snackbarHostState = remember { SnackbarHostState() }
    if (quickView == null) LibraryRemovalHost(snackbarHostState)

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                navigationIcon = {
                    PlainTooltipIconButton(onClick = {
                        keyboard?.hide()
                        search.clearSearch()
                        onNavigateBack()
                    }, tooltip = stringResource(R.string.action_back)) {
                        Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                title = {
                    AppSearchField(
                        value = searchQuery,
                        onValueChange = search::setQuery,
                        placeholder = stringResource(R.string.global_search_all_placeholder),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester),
                        onSearch = { search.submitSearch(pinnedOnly = pinned == null || tab == SearchTab.PINNED) },
                    )
                },
            )
        },
    ) { padding ->
        if (searchResults.isEmpty()) {
            GlobalSearchMessage(
                stringResource(
                    if (searchFoundNothing(searchQuery, submittedQuery, isSearching)) R.string.global_search_no_results_found
                    else R.string.global_search_type_all,
                ),
                Modifier.padding(padding),
            )
        } else {
            SwipeTabRow(
                tabs = tabs.map {
                    stringResource(
                        when (it) {
                            SearchTab.PINNED -> R.string.global_search_tab_pinned
                            SearchTab.WITH_RESULTS -> R.string.global_search_tab_results
                            SearchTab.ALL -> R.string.global_search_tab_all
                        },
                    )
                },
                pagerState = pagerState,
                style = SwipeTabStyle.Secondary,
                modifier = Modifier.padding(padding),
            ) { page ->
                val pageResults = when (tabs[page]) {
                    SearchTab.PINNED -> searchResults.filter { it.packageName in pinned.orEmpty() }
                    SearchTab.WITH_RESULTS -> withResultsOnly(searchResults)
                    SearchTab.ALL -> searchResults
                }
                val searching = when (tabs[page]) {
                    SearchTab.PINNED -> pageResults.any { it.isLoading }
                    else -> isSearching
                }
                if (pageResults.isEmpty() && !searching) {
                    GlobalSearchMessage(stringResource(R.string.global_search_no_results_found))
                } else {
                    GlobalSearchResults(
                        results = pageResults,
                        searching = searching,
                        libraryKeys = libraryKeys,
                        onNovelClick = onNovelClick,
                        onNovelLongClick = { novel, pkg -> quickView = novel to pkg },
                        onSeeAll = { pkg -> onNavigateToSourceSearch(pkg, submittedQuery ?: searchQuery) },
                    )
                }
            }
        }
    }

    quickView?.let { (novel, pkg) ->
        NovelQuickViewSheet(
            packageName = pkg,
            novelUrl = novel.url,
            onOpenDetails = { onNovelClick(novel, pkg) },
            onChapterClick = { chapter -> onChapterClick(pkg, novel.url, chapter) },
            onDismiss = { quickView = null },
        )
    }
}

/** Centered line for the states where there is nothing to list. */
@Composable
internal fun GlobalSearchMessage(text: String, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(
            text,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * Sources that answered, one row of covers each, in the order of [results].
 * While [searching], a single line at the end stands for all pending sources.
 */
@Composable
internal fun GlobalSearchResults(
    results: List<GlobalSearchResult>,
    searching: Boolean,
    libraryKeys: Set<Pair<Long, String>>,
    onNovelClick: (Novel, String) -> Unit,
    modifier: Modifier = Modifier,
    onNovelLongClick: ((Novel, String) -> Unit)? = null,
    onSeeAll: ((packageName: String) -> Unit)? = null,
) {
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        results.filterNot { it.isLoading }.forEach { group ->
            item(key = "header_${group.packageName}") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .padding(start = 16.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = group.sourceName,
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                    )
                    if (onSeeAll != null && group.novels.isNotEmpty()) {
                        TextButton(onClick = { onSeeAll(group.packageName) }) {
                            Text(stringResource(R.string.global_search_see_all))
                        }
                    }
                }
            }
            item(key = "row_${group.packageName}") {
                if (group.novels.isEmpty()) {
                    Text(
                        text = group.error ?: stringResource(R.string.global_search_no_results),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
                    )
                } else {
                    LazyRow(
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(group.novels.take(MAX_NOVELS_PER_SOURCE), key = { it.url }) { novel ->
                            CatalogNovelCard(
                                title = novel.title,
                                coverUrl = novel.thumbnailUrl,
                                inLibrary = (group.sourceId to novel.url) in libraryKeys,
                                onClick = { onNovelClick(novel, group.packageName) },
                                onLongClick = onNovelLongClick?.let { { it(novel, group.packageName) } },
                                modifier = Modifier.width(96.dp),
                            )
                        }
                    }
                }
            }
        }
        if (searching) {
            item(key = "searching") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(
                        stringResource(R.string.global_search_searching),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private const val MAX_NOVELS_PER_SOURCE = 10
