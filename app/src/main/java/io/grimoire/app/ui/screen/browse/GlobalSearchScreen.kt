package io.grimoire.app.ui.screen.browse

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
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
import androidx.lifecycle.SavedStateHandle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
import io.grimoire.ui.icon.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlobalSearchScreen(
    onNavigateBack: () -> Unit,
    onNovelClick: (Novel, sourcePkg: String) -> Unit = { _, _ -> },
    onChapterClick: (pkg: String, novelUrl: String, chapter: ChapterEntity) -> Unit = { _, _, _ -> },
    onNavigateToSourceSearch: (packageName: String, query: String) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
    savedStateHandle: SavedStateHandle? = null,
    allowDraftSave: Boolean = true,
    viewModel: BrowseViewModel,
) {
    val search = viewModel.search
    val libraryKeys by viewModel.libraryKeys.collectAsState()
    val pinned by viewModel.pinnedPackages.collectAsState()
    var quickView by remember { mutableStateOf<Pair<Novel, String>?>(null) }

    // The quick view shows its own messages. One it had no time for comes here.
    val snackbarHostState = remember { SnackbarHostState() }
    if (quickView == null) LibraryRemovalHost(snackbarHostState)

    GlobalSearchContent(
        search = search,
        libraryKeys = libraryKeys,
        pinned = pinned,
        snackbarHostState = snackbarHostState,
        onNavigateBack = onNavigateBack,
        onNovelClick = onNovelClick,
        onNovelLongClick = { novel, pkg -> quickView = novel to pkg },
        onNavigateToSourceSearch = onNavigateToSourceSearch,
        savedStateHandle = savedStateHandle,
        allowDraftSave = allowDraftSave,
        modifier = modifier,
    )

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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GlobalSearchContent(
    search: GlobalSearch,
    libraryKeys: Set<Pair<Long, String>>,
    pinned: Set<String>?,
    snackbarHostState: SnackbarHostState,
    onNavigateBack: () -> Unit,
    onNovelClick: (Novel, sourcePkg: String) -> Unit = { _, _ -> },
    onNovelLongClick: ((Novel, String) -> Unit)? = null,
    onNavigateToSourceSearch: (packageName: String, query: String) -> Unit = { _, _ -> },
    savedStateHandle: SavedStateHandle? = null,
    allowDraftSave: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val searchQuery by search.searchQuery.collectAsState()
    val searchResults by search.searchResults.collectAsState()
    val isSearching by search.isSearching.collectAsState()
    val submittedQuery by search.submittedQuery.collectAsState()
    val searchedAllSources by search.searchedAllSources.collectAsState()
    val selectedTab by search.selectedTab.collectAsState()

    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current

    val tabs = if (pinned?.isEmpty() == true) SearchTab.entries - SearchTab.PINNED else SearchTab.entries
    val tab = selectedTab.takeIf { it in tabs } ?: tabs.first()
    val selectedIndex = tabs.indexOf(tab).coerceAtLeast(0)

    val exitSearch = {
        keyboard?.hide()
        savedStateHandle?.remove<String>(KEY_GLOBAL_SEARCH_DRAFT)
        search.clearSearch()
        onNavigateBack()
    }
    BackHandler(onBack = exitSearch)

    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                navigationIcon = {
                    PlainTooltipIconButton(onClick = exitSearch, tooltip = stringResource(R.string.action_back)) {
                        Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                title = {
                    AppSearchField(
                        value = searchQuery,
                        onValueChange = { search.updateDraft(it, savedStateHandle, allowDraftSave) },
                        placeholder = stringResource(R.string.global_search_all_placeholder),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester),
                        onSearch = { search.submitSearch(pinnedOnly = pinned == null || tab == SearchTab.PINNED) },
                        saveState = allowDraftSave,
                    )
                },
            )
        },
    ) { padding ->
        val matchesSubmission = queryMatchesSubmission(searchQuery, submittedQuery)
        when {
            !matchesSubmission -> GlobalSearchMessage(
                stringResource(R.string.global_search_type_all),
                Modifier.padding(padding),
            )
            searchResults.isEmpty() && isSearching -> Box(
                Modifier.fillMaxSize().padding(padding).imePadding(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
            searchResults.isEmpty() && searchedAllSources -> GlobalSearchMessage(
                stringResource(
                    if (searchFoundNothing(searchQuery, submittedQuery, isSearching)) R.string.global_search_no_results_found
                    else R.string.global_search_type_all,
                ),
                Modifier.padding(padding),
            )
            else -> Column(Modifier.fillMaxSize().padding(padding)) {
                // Explicit tab taps only — no horizontal swipe that could widen a pinned search mid-drag.
                SecondaryTabRow(selectedTabIndex = selectedIndex) {
                    tabs.forEach { entry ->
                        Tab(
                            selected = entry == tab,
                            onClick = { search.selectTab(entry) },
                            text = {
                                Text(
                                    stringResource(
                                        when (entry) {
                                            SearchTab.PINNED -> R.string.global_search_tab_pinned
                                            SearchTab.WITH_RESULTS -> R.string.global_search_tab_results
                                            SearchTab.ALL -> R.string.global_search_tab_all
                                        },
                                    ),
                                )
                            },
                        )
                    }
                }
                val pageResults = when (tab) {
                    SearchTab.PINNED -> searchResults.filter { it.packageName in pinned.orEmpty() }
                    SearchTab.WITH_RESULTS -> withResultsOnly(searchResults)
                    SearchTab.ALL -> searchResults
                }
                val searching = when (tab) {
                    SearchTab.PINNED -> pageResults.any { it.isLoading }
                    else -> isSearching || !searchedAllSources
                }
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    key(tab) {
                        when (val content = resolveGlobalSearchTab(pageResults, searchResults, tab == SearchTab.WITH_RESULTS, searching)) {
                            GlobalSearchTabContent.NoResults ->
                                GlobalSearchMessage(stringResource(R.string.global_search_no_results_found))
                            is GlobalSearchTabContent.ListContent -> GlobalSearchResults(
                                results = content.results,
                                searching = content.searching,
                                libraryKeys = libraryKeys,
                                onNovelClick = onNovelClick,
                                onNovelLongClick = onNovelLongClick,
                                onSeeAll = { pkg -> onNavigateToSourceSearch(pkg, submittedQuery ?: searchQuery) },
                                onRetrySource = search::retrySource,
                                listState = search.listStates.getValue(tab),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Centered line for the states where there is nothing to list. */
@Composable
internal fun GlobalSearchMessage(text: String, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().imePadding().padding(24.dp), contentAlignment = Alignment.Center) {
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
    onRetrySource: ((packageName: String) -> Unit)? = null,
    listState: LazyListState = rememberLazyListState(),
) {
    val retryLabel = stringResource(R.string.action_retry)
    LazyColumn(modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(bottom = 16.dp)) {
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
                    } else if (onRetrySource != null && group.error != null) {
                        val retryDescription = stringResource(R.string.global_search_retry_source_a11y, group.sourceName)
                        TextButton(
                            onClick = { onRetrySource(group.packageName) },
                            modifier = Modifier
                                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                .semantics { contentDescription = retryDescription },
                        ) {
                            Text(retryLabel)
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
