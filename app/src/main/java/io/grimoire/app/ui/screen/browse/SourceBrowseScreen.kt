package io.grimoire.app.ui.screen.browse

import io.grimoire.ui.icon.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import io.grimoire.ui.component.PlainTooltipIconButton
import androidx.compose.foundation.layout.Box
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import io.grimoire.app.ui.component.AppSearchField
import io.grimoire.app.ui.component.ScrollToTopButton
import io.grimoire.app.ui.component.showScrollToTop
import io.grimoire.app.ui.component.AutoRetryOnReturn
import io.grimoire.app.ui.component.CatalogNovelCard
import io.grimoire.app.ui.component.CloudflareBlockedCard
import io.grimoire.app.ui.component.NovelQuickViewSheet
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.api.model.novel.Novel
import io.grimoire.app.data.preferences.BrowseDisplayMode
import io.grimoire.app.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SourceBrowseScreen(
    onNavigateBack: () -> Unit,
    onNovelClick: (Novel) -> Unit = {},
    onChapterClick: (pkg: String, novelUrl: String, chapterUrl: String) -> Unit = { _, _, _ -> },
    onOpenWebView: (url: String) -> Unit = {},
    onOpenSourceSettings: () -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: SourceBrowseViewModel = hiltViewModel(),
) {
    val novels by viewModel.novels.collectAsState()
    val libraryUrls by viewModel.libraryUrls.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val isLoadingMore by viewModel.isLoadingMore.collectAsState()
    val hasMore by viewModel.hasMore.collectAsState()
    val hasLoaded by viewModel.hasLoaded.collectAsState()
    val error by viewModel.error.collectAsState()
    val cloudflareBlocked by viewModel.cloudflareBlocked.collectAsState()
    val mode by viewModel.mode.collectAsState()
    val query by viewModel.query.collectAsState()
    val displayMode by viewModel.displayMode.collectAsState()
    val gridColumns by viewModel.gridColumns.collectAsState()

    val loadMoreError by viewModel.loadMoreError.collectAsState()

    // Start in active-search mode when opened with a preset query (deep link),
    // so the query bar is shown instead of the Popular tab. A query in the VM
    // always keeps the field visible, so results never look unfiltered.
    var searchOpen by rememberSaveable {
        mutableStateOf(viewModel.openedWithSearch || viewModel.defaultsToSearch)
    }
    val searchActive = searchOpen || query.isNotBlank()
    var showFilters by remember { mutableStateOf(false) }
    var quickView by remember { mutableStateOf<Novel?>(null) }
    val focusRequester = remember { FocusRequester() }
    val scope = rememberCoroutineScope()

    // Coming back from the WebView after a Cloudflare block retries without
    // waiting for the user to press Retry.
    AutoRetryOnReturn(blocked = { viewModel.cloudflareBlocked.value }) { viewModel.retry() }

    // Held in the VM so scroll survives navigating to a novel and back; the VM
    // also resets it to the top on real mode changes (Popular / Latest / Search).
    val gridState = viewModel.gridState
    val reachedBottom by remember {
        derivedStateOf {
            val last = gridState.layoutInfo.visibleItemsInfo.lastOrNull()
            last != null && last.index >= gridState.layoutInfo.totalItemsCount - 4
        }
    }
    // Keyed on the size too: a short page can leave the end still in view.
    LaunchedEffect(reachedBottom, novels.size) {
        if (reachedBottom) viewModel.loadMore()
    }
    LaunchedEffect(searchActive) {
        // Focus (and raise the keyboard) only when opening an empty search to
        // type. When we arrive with a preset query the results are already
        // shown, so don't pop the keyboard over them.
        if (searchActive && query.isBlank()) focusRequester.requestFocus()
    }

    val filters by viewModel.filters.collectAsState()
    val filterLoadState by viewModel.filterLoadState.collectAsState()
    val activeFilters by viewModel.activeFilters.collectAsState()

    val closeSearch = {
        searchOpen = false
        viewModel.closeSearch()
    }
    // A search-only source has nothing behind its search, so Back leaves it.
    BackHandler(enabled = searchActive && !viewModel.defaultsToSearch) { closeSearch() }

    val filterAction: @Composable () -> Unit = {
        if (filterLoadState != FilterLoadState.None) {
            val label = stringResource(R.string.source_browse_filters)
            PlainTooltipIconButton(onClick = { showFilters = true }, tooltip = label) {
                Icon(
                    AppIcons.FilterList,
                    contentDescription = label,
                    tint = if (activeFilters.isNotEmpty()) MaterialTheme.colorScheme.primary
                    else LocalContentColor.current,
                )
            }
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            Box {
                TopAppBar(
                    navigationIcon = {
                        PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                            Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                        }
                    },
                    title = {
                        Text(viewModel.sourceName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    actions = {
                        if (viewModel.supportsSearch) {
                            val label = stringResource(R.string.action_search)
                            PlainTooltipIconButton(onClick = { searchOpen = true }, tooltip = label) {
                                Icon(AppIcons.Search, contentDescription = label)
                            }
                        }
                        filterAction()
                        SourceOverflowMenu(
                            onOpenWebsite = { onOpenWebView(viewModel.sourceBaseUrl) },
                            onOpenSettings = onOpenSourceSettings.takeIf { viewModel.isConfigurable },
                        )
                    },
                )
                // A second search toolbar slides in over the main one when Search is tapped.
                AnimatedVisibility(
                    visible = searchActive,
                    enter = slideInVertically { -it } + fadeIn(),
                    exit = slideOutVertically { -it } + fadeOut(),
                ) {
                    TopAppBar(
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ),
                        navigationIcon = {
                            val label = stringResource(
                                if (viewModel.defaultsToSearch) R.string.action_back else R.string.novel_close_search,
                            )
                            PlainTooltipIconButton(
                                onClick = if (viewModel.defaultsToSearch) onNavigateBack else closeSearch,
                                tooltip = label,
                            ) {
                                Icon(AppIcons.ArrowBack, contentDescription = label)
                            }
                        },
                        title = {
                            AppSearchField(
                                value = query,
                                onValueChange = viewModel::setQuery,
                                placeholder = stringResource(R.string.source_browse_search_placeholder, viewModel.sourceName),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(focusRequester),
                                onSearch = { viewModel.submitSearch() },
                                showLeadingIcon = false,
                            )
                        },
                        actions = { filterAction() },
                    )
                }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding)) {
            // Only the modes the source actually offers.
            if (viewModel.supportsPopular || viewModel.supportsLatest) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (viewModel.supportsPopular) {
                        FilterChip(
                            selected = mode == BrowseMode.POPULAR,
                            onClick = { searchOpen = false; viewModel.setMode(BrowseMode.POPULAR) },
                            label = { Text(stringResource(R.string.source_browse_popular)) },
                        )
                    }
                    if (viewModel.supportsLatest) {
                        FilterChip(
                            selected = mode == BrowseMode.LATEST,
                            onClick = { searchOpen = false; viewModel.setMode(BrowseMode.LATEST) },
                            label = { Text(stringResource(R.string.source_browse_latest)) },
                        )
                    }
                }
            }

            val contentState = resolveSourceBrowseContent(
                isLoading = isLoading,
                cloudflareBlocked = cloudflareBlocked,
                error = error,
                mode = mode,
                query = query,
                hasActiveFilters = activeFilters.isNotEmpty(),
                hasLoaded = hasLoaded,
                hasNovels = novels.isNotEmpty(),
            )
            when (contentState) {
                SourceBrowseContent.LOADING -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                SourceBrowseContent.CLOUDFLARE_BLOCKED -> Box(
                    Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CloudflareBlockedCard(
                        sourceName = viewModel.sourceName,
                        onOpenWebView = { onOpenWebView(viewModel.sourceBaseUrl) },
                    )
                }
                SourceBrowseContent.ERROR -> Box(
                    Modifier.fillMaxSize().padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            error!!,
                            style = MaterialTheme.typography.bodyLarge,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(8.dp))
                        TextButton(onClick = { viewModel.retry() }) { Text(stringResource(R.string.action_retry)) }
                    }
                }
                SourceBrowseContent.SEARCH_PROMPT -> Box(
                    Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        stringResource(R.string.source_browse_type_to_search, viewModel.sourceName),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                SourceBrowseContent.EMPTY_RESULTS -> EmptySourceResults(
                    onRefresh = { viewModel.retry() },
                )
                SourceBrowseContent.RESULTS -> Box(Modifier.fillMaxSize()) {
                    val showToTop by gridState.showScrollToTop()
                    LazyVerticalGrid(
                        columns = if (displayMode == BrowseDisplayMode.GRID) GridCells.Fixed(gridColumns) else GridCells.Fixed(1),
                        state = gridState,
                        contentPadding = PaddingValues(8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(novels, key = { it.url }) { novel ->
                            if (displayMode == BrowseDisplayMode.GRID) {
                                CatalogNovelCard(
                                    title = novel.title,
                                    coverUrl = novel.thumbnailUrl,
                                    inLibrary = novel.url in libraryUrls,
                                    onClick = { onNovelClick(novel) },
                                    onLongClick = { quickView = novel },
                                )
                            } else {
                                NovelListItem(
                                    novel = novel,
                                    inLibrary = novel.url in libraryUrls,
                                    onClick = { onNovelClick(novel) },
                                    onLongClick = { quickView = novel },
                                )
                            }
                        }
                        if (isLoadingMore || (hasMore && novels.isNotEmpty())) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                LoadMoreFooter(
                                    error = loadMoreError,
                                    actionLabel = stringResource(
                                        if (cloudflareBlocked) R.string.action_open_in_webview else R.string.action_retry,
                                    ),
                                    onAction = {
                                        if (cloudflareBlocked) onOpenWebView(viewModel.sourceBaseUrl) else viewModel.retry()
                                    },
                                )
                            }
                        }
                    }
                    ScrollToTopButton(
                        visible = showToTop,
                        onClick = { scope.launch { gridState.animateScrollToItem(0) } },
                        modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                    )
                }
            }
        }
    }

    quickView?.let { novel ->
        NovelQuickViewSheet(
            packageName = viewModel.packageName,
            novelUrl = novel.url,
            onOpenDetails = { onNovelClick(novel) },
            onChapterClick = { chapterUrl ->
                onChapterClick(viewModel.packageName, novel.url, chapterUrl)
            },
            onDismiss = { quickView = null },
        )
    }

    if (showFilters) {
        FilterSheet(
            filters = filters,
            loadState = filterLoadState,
            showSearchField = viewModel.supportsSearchWithFilters,
            initialQuery = query,
            onLoad = { viewModel.loadFilterOptions() },
            onApply = { applied, sheetQuery ->
                viewModel.applyFilters(applied, sheetQuery)
                searchOpen = false
                showFilters = false
            },
            onDismiss = { showFilters = false },
        )
    }
}

@Composable
private fun SourceOverflowMenu(onOpenWebsite: () -> Unit, onOpenSettings: (() -> Unit)?) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        val label = stringResource(R.string.action_more_actions)
        PlainTooltipIconButton(onClick = { expanded = true }, tooltip = label) {
            Icon(AppIcons.MoreVert, contentDescription = label)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_open_in_webview)) },
                onClick = { expanded = false; onOpenWebsite() },
            )
            if (onOpenSettings != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.source_browse_source_settings)) },
                    onClick = { expanded = false; onOpenSettings() },
                )
            }
        }
    }
}

internal enum class SourceBrowseContent {
    LOADING,
    CLOUDFLARE_BLOCKED,
    ERROR,
    SEARCH_PROMPT,
    EMPTY_RESULTS,
    RESULTS,
}

/** Chooses the primary content body for [SourceBrowseScreen] from view-model state. */
internal fun resolveSourceBrowseContent(
    isLoading: Boolean,
    cloudflareBlocked: Boolean,
    error: String?,
    mode: BrowseMode,
    query: String,
    hasActiveFilters: Boolean,
    hasLoaded: Boolean,
    hasNovels: Boolean,
): SourceBrowseContent = when {
    isLoading -> SourceBrowseContent.LOADING
    cloudflareBlocked && !hasNovels -> SourceBrowseContent.CLOUDFLARE_BLOCKED
    error != null && !hasNovels -> SourceBrowseContent.ERROR
    mode == BrowseMode.SEARCH && query.isBlank() && !hasActiveFilters && !hasNovels ->
        SourceBrowseContent.SEARCH_PROMPT
    hasLoaded && !hasNovels -> SourceBrowseContent.EMPTY_RESULTS
    else -> SourceBrowseContent.RESULTS
}

@Composable
private fun EmptySourceResults(
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                AppIcons.SearchOff,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(48.dp),
            )
            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(R.string.global_search_no_results_found),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
            FilledTonalButton(onClick = onRefresh) {
                Icon(
                    AppIcons.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.action_refresh))
            }
        }
    }
}
