package io.grimoire.app.ui.screen.library

import io.grimoire.app.ui.component.shownName
import io.grimoire.app.ui.component.launchPicker
import io.grimoire.app.ui.tour.tourTarget
import io.grimoire.app.ui.tour.TourKey
import io.grimoire.ui.icon.*
import android.net.Uri
import io.grimoire.app.data.book.BOOK_MIME_TYPES
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.R
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.local.entity.NovelChapterStats
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.preferences.ALL_TAB_CATEGORY_ID
import io.grimoire.app.data.preferences.AdultFilter
import io.grimoire.app.data.preferences.LibraryDisplayMode
import io.grimoire.app.data.preferences.NovelTypeFilter
import io.grimoire.ui.library.CloudBookState
import io.grimoire.app.ui.component.LibraryRemovalHost
import io.grimoire.app.ui.component.LibraryRemovalViewModel
import io.grimoire.app.ui.component.MoveToCategorySheet
import io.grimoire.app.ui.component.ReadingCompletionErrorDialog
import io.grimoire.ui.component.SelectionTopBar
import io.grimoire.ui.component.SwipeTabRow
import io.grimoire.ui.component.SwipeTabStyle
import io.grimoire.app.ui.component.rememberDelayedVisibility
import io.grimoire.app.ui.screen.browse.messageRes
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import io.grimoire.ui.component.SelectionAction
import io.grimoire.ui.component.SelectionActionBar

private val EmptyExternalBookUri: StateFlow<Uri?> = MutableStateFlow(null).asStateFlow()

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun LibraryScreen(
    onNovelClick: (pkg: String, url: String, sourceId: Long) -> Unit,
    onBrowse: () -> Unit,
    onManageCategories: () -> Unit,
    modifier: Modifier = Modifier,
    onSelectionActiveChange: (Boolean) -> Unit = {},
    pendingBookUri: StateFlow<Uri?> = EmptyExternalBookUri,
    onBookUriHandled: () -> Unit = {},
    onOverlayActiveChange: (Boolean) -> Unit = {},
    /** Changes when the Library tab is tapped again; scrolls the open category to the top. */
    scrollToTopSignal: Int = 0,
    viewModel: LibraryViewModel = hiltViewModel(),
    removal: LibraryRemovalViewModel = hiltViewModel(),
) {
    // Keep observing the lock while stopped. A retained unlocked projection cannot be reused on return.
    val isUnlocked by viewModel.isUnlocked.collectAsState()
    val allCategories by viewModel.allCategories.collectAsState()
    val categoriesLoaded = allCategories != null
    val categories = allCategories.orEmpty().filter { isUnlocked || !it.isHidden }
    val chapterStats by viewModel.chapterStats.collectAsStateWithLifecycle()
    val displayMode by viewModel.displayMode.collectAsStateWithLifecycle()
    val gridColumns by viewModel.gridColumns.collectAsStateWithLifecycle()
    val sortField by viewModel.sortField.collectAsStateWithLifecycle()
    val sortDirection by viewModel.sortDirection.collectAsStateWithLifecycle()
    val filterStatuses by viewModel.filterStatuses.collectAsStateWithLifecycle()
    val filterStatusesExclude by viewModel.filterStatusesExclude.collectAsStateWithLifecycle()
    val filterUnreadOnly by viewModel.filterUnreadOnly.collectAsStateWithLifecycle()
    val filterDownloadedOnly by viewModel.filterDownloadedOnly.collectAsStateWithLifecycle()
    val filterNotifyEnabled by viewModel.filterNotifyEnabled.collectAsStateWithLifecycle()
    val filterAutoDownloadEnabled by viewModel.filterAutoDownloadEnabled.collectAsStateWithLifecycle()
    val filterMinUserRating by viewModel.filterMinUserRating.collectAsStateWithLifecycle()
    val filterMaxUserRating by viewModel.filterMaxUserRating.collectAsStateWithLifecycle()
    val filterType by viewModel.filterType.collectAsStateWithLifecycle()
    val filterAdult by viewModel.filterAdult.collectAsStateWithLifecycle()
    val filterSourceIds by viewModel.filterSourceIds.collectAsStateWithLifecycle()
    val librarySourceOptions by viewModel.librarySources.collectAsState()
    val canUnlockHidden by viewModel.canUnlockHidden.collectAsStateWithLifecycle()
    val biometricEnabled by viewModel.biometricEnabled.collectAsStateWithLifecycle()
    val badges by viewModel.badges.collectAsStateWithLifecycle()
    val epubSourceIds by viewModel.epubSourceIds.collectAsStateWithLifecycle()
    val staging by viewModel.staging.collectAsStateWithLifecycle()
    val importing by viewModel.importing.collectAsStateWithLifecycle()
    val writingImport by viewModel.writingImport.collectAsStateWithLifecycle()
    val pendingImport by viewModel.pendingImport.collectAsStateWithLifecycle()
    val importMessage by viewModel.importMessage.collectAsStateWithLifecycle()
    val cloudBooks by viewModel.cloudBooks.collectAsStateWithLifecycle()
    val queuedDownloads by viewModel.downloads.pending.collectAsStateWithLifecycle()
    val cloudProblem by viewModel.cloudProblem.collectAsStateWithLifecycle()
    val completionSaving by viewModel.bulkCompletion.saving.collectAsStateWithLifecycle()
    val completionNotice by viewModel.bulkCompletion.notice.collectAsState()
    val persistedCategoryId by viewModel.persistedCategoryId.collectAsStateWithLifecycle()
    val projection by viewModel.displayedTabs.collectAsState()
    val displayedTabs = projection.second.takeIf { isUnlocked || !projection.first }.orEmpty()
    // Collect through STOP alongside isUnlocked so a relock while backgrounded never leaves stale private text.
    val searchState by viewModel.searchState.collectAsState()
    val visibleSearch = searchState.visible(isUnlocked)
    val snapshot by viewModel.favoriteSnapshot.collectAsState()
    val favorites = snapshot?.books(isUnlocked)

    var showFilterSheet by remember { mutableStateOf(false) }
    var showUnlock by remember { mutableStateOf(false) }
    var sawPrivateSearch by remember { mutableStateOf(false) }
    if (visibleSearch.isPrivate) sawPrivateSearch = true
    else if (!isUnlocked && visibleSearch.active) sawPrivateSearch = false
    val exitSearchImmediately = !isUnlocked && sawPrivateSearch
    val keyboard = LocalSoftwareKeyboardController.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val filterSheetState = rememberModalBottomSheetState()

    LaunchedEffect(isUnlocked) {
        if (!isUnlocked) {
            if (sawPrivateSearch) keyboard?.hide()
            snackbarHostState.currentSnackbarData
                ?.takeIf { it.visuals.isPrivateSnackbar() }
                ?.dismiss()
        }
    }

    var selection by remember { mutableStateOf(emptySet<Long>()) }
    val selectedIds = remember(selection, favorites, allCategories, isUnlocked) {
        if (selection.isEmpty()) emptySet() else visibleSelection(selection, favorites, allCategories, isUnlocked)
    }
    val selectionMode = selectedIds.isNotEmpty()
    var showBulkMove by remember { mutableStateOf(false) }
    LaunchedEffect(selection, selectedIds) {
        if (selectedIds != selection) {
            showBulkMove = false
            selection = selectedIds
        }
    }
    val libraryUpdateMessage = stringResource(R.string.library_update_running)
    val localSourceLabel = stringResource(R.string.library_local_source)
    val librarySources = librarySourceOptions.map { source ->
        source.id to when {
            source.id == LOCAL_SOURCE_ID -> localSourceLabel
            source.name != null -> source.name
            else -> stringResource(R.string.library_unknown_source, source.id)
        }
    }
    val toggleSelect: (Long) -> Unit = { id ->
        selection = if (id in selectedIds) selectedIds - id else selectedIds + id
    }
    val clearSelection = { selection = emptySet() }

    val closeSearch = {
        viewModel.closeSearch()
        keyboard?.hide()
        Unit
    }

    LibraryRemovalHost(snackbarHostState, onRemoved = { selection = selectedIds - it }, viewModel = removal)

    BackHandler(enabled = visibleSearch.active && !selectionMode) { closeSearch() }
    BackHandler(enabled = selectionMode) { clearSelection() }

    completionNotice?.let { notice ->
        ReadingCompletionErrorDialog(notice, viewModel::retryNovelsRead, viewModel.bulkCompletion::dismiss)
    }

    // Let the app nav hide while selecting so the selection bar can replace it.
    LaunchedEffect(selectionMode) { onSelectionActiveChange(selectionMode) }

    val removalQuestion by removal.question.collectAsStateWithLifecycle()
    val hasOverlay = showFilterSheet || showUnlock || staging || pendingImport != null ||
        showBulkMove || completionNotice != null || removalQuestion != null || selectionMode
    LaunchedEffect(hasOverlay) { onOverlayActiveChange(hasOverlay) }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { onOverlayActiveChange(false) }
    }

    val bookPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) viewModel.stageBook(uri)
    }

    val externalBookUri by pendingBookUri.collectAsStateWithLifecycle()
    LaunchedEffect(externalBookUri) {
        val uri = externalBookUri ?: return@LaunchedEffect
        viewModel.stageBook(uri)
        onBookUriHandled()
    }

    val resources = LocalResources.current
    val currentOnNovelClick by rememberUpdatedState(onNovelClick)
    LaunchedEffect(importMessage) {
        when (val message = importMessage) {
            is LibraryImportMessage.Imported -> {
                val result = snackbarHostState.showSnackbar(
                    when {
                        message.alreadyInLibrary -> resources.getString(R.string.library_import_already_added)
                        message.title == null -> resources.getString(R.string.content_description_in_library)
                        else -> resources.getString(R.string.library_import_added, message.title)
                    },
                    actionLabel = resources.getString(R.string.action_open),
                    duration = SnackbarDuration.Short,
                )
                viewModel.consumeImportMessage()
                if (result == SnackbarResult.ActionPerformed) currentOnNovelClick(LOCAL_PKG, message.url, LOCAL_SOURCE_ID)
            }
            is LibraryImportMessage.Failed -> {
                snackbarHostState.showSnackbar(message.text)
                viewModel.consumeImportMessage()
            }
            null -> Unit
        }
    }

    val batch = queuedDownloads.firstOrNull { isUnlocked || !it.sensitive }
    LaunchedEffect(batch, isUnlocked) {
        if (batch == null || (batch.sensitive && !isUnlocked)) return@LaunchedEffect
        showBatch(
            snackbarHostState,
            viewModel.downloads,
            batch,
            resources.getQuantityString(R.plurals.library_downloads_queued, batch.count, batch.count),
        )
    }

    LaunchedEffect(cloudProblem) {
        val problem = cloudProblem ?: return@LaunchedEffect
        // "Queued downloads" is still up when the first book fails at once.
        snackbarHostState.currentSnackbarData?.takeIf { it.visuals.actionLabel == null }?.dismiss()
        snackbarHostState.showSnackbar(resources.getString(problem.messageRes))
        viewModel.consumeCloudProblem()
    }

    val isFilterActive = filterStatuses.isNotEmpty() || filterStatusesExclude.isNotEmpty() || filterUnreadOnly || filterDownloadedOnly ||
        filterNotifyEnabled || filterAutoDownloadEnabled ||
        filterMinUserRating > 1 || filterMaxUserRating < 10 ||
        filterType != NovelTypeFilter.ALL || filterSourceIds.isNotEmpty() ||
        filterAdult != AdultFilter.ANY

    val allCategoryLabel = stringResource(R.string.library_all)
    val tabs = displayedTabs.map {
        it.category?.shownName() ?: allCategoryLabel
    }
    // Parallel to `tabs`: the category id behind each tab, or ALL_TAB_CATEGORY_ID for "All".
    val tabCategoryIds = displayedTabs.map { it.categoryId }

    val pageCount = tabs.size.coerceAtLeast(1)

    // The restore target is null until the persisted id, the category list, AND the built
    // tabs are all available — the tabbed content stays behind a loader until then. Keying
    // the pager on "target known" means it is first created already on the saved category's
    // page, instead of painting tab 0 and then visibly scrolling to it. A remembered
    // category that is now hidden (the app starts locked) is absent from `tabCategoryIds`,
    // so it resolves to the first tab and stays hidden.
    val restoreTarget: Int? = resolveRestoreTargetPage(categoriesLoaded, persistedCategoryId, tabCategoryIds)
    val restored = restoreTarget != null
    val pagerState = key(restored) {
        rememberPagerState(
            initialPage = (restoreTarget ?: 0).coerceIn(0, pageCount - 1),
            pageCount = { pageCount },
        )
    }
    val currentTab = pagerState.currentPage.coerceIn(0, pageCount - 1)

    LaunchedEffect(pageCount) {
        if (pagerState.currentPage >= pageCount) {
            pagerState.scrollToPage(pageCount - 1)
        }
    }

    // Persist the category the user settles on. `drop(1)` skips the initial settle emitted
    // by creating the pager on the restored page, so a remembered-but-hidden category isn't
    // overwritten with the fallback tab and is restored again on a later unlocked reopen.
    val latestTabCategoryIds by rememberUpdatedState(tabCategoryIds)
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }
            .drop(1)
            .collect { page ->
                viewModel.setSelectedCategoryId(
                    latestTabCategoryIds.getOrNull(page) ?: ALL_TAB_CATEGORY_ID
                )
            }
    }

    val displayedNovels: List<NovelEntity>? = displayedTabs.getOrNull(currentTab)?.novels
    val displayedIds = remember(displayedNovels) { displayedNovels.orEmpty().map { it.id }.toSet() }
    val allDisplayedSelected = displayedIds.isNotEmpty() && selectedIds.containsAll(displayedIds)
    val currentCategoryId = tabCategoryIds.getOrNull(currentTab) ?: ALL_TAB_CATEGORY_ID
    val currentCategory = tabs.getOrNull(currentTab)?.takeIf { currentCategoryId != ALL_TAB_CATEGORY_ID }
    val currentCategoryHidden = displayedTabs.getOrNull(currentTab)?.category?.isHidden == true
    val updatingCategoryMessage = stringResource(R.string.library_updating_category, currentCategory.orEmpty())
    val showMessage: (String, Boolean) -> Unit = { message, sensitive ->
        scope.launch {
            // The latest action is the one worth reading; don't queue behind older notices.
            snackbarHostState.currentSnackbarData?.takeIf { it.visuals.actionLabel == null }?.dismiss()
            if (sensitive) snackbarHostState.showSnackbar(PrivateSnackbar(message))
            else snackbarHostState.showSnackbar(message)
        }
    }
    val pickerMissingMessage = stringResource(R.string.file_picker_missing)
    val importBook = { bookPicker.launchPicker(BOOK_MIME_TYPES) { showMessage(pickerMissingMessage, false) } }

    Scaffold(
        modifier = modifier,
        // The parent AppNavigation Scaffold already handles system bar insets
        // (its NavigationBar / our selection bar cover the bottom area), so
        // don't double-apply them here - that's what caused the dark gap
        // between the last row and the app nav.
        contentWindowInsets = WindowInsets(0),
        snackbarHost = {
            LibrarySnackbarHost(snackbarHostState, isUnlocked = isUnlocked)
        },
        topBar = {
            if (selectionMode) {
                SelectionTopBar(
                    count = selectedIds.size,
                    onClear = clearSelection,
                    // Toggles just the current tab's novels within the (possibly
                    // cross-category) selection.
                    onSelectAll = {
                        selection = if (allDisplayedSelected) selectedIds - displayedIds else selectedIds + displayedIds
                    },
                    allSelected = allDisplayedSelected,
                )
            } else {
                LibraryTopBar(
                    isUnlocked = isUnlocked,
                    currentCategory = currentCategory,
                    searchActive = visibleSearch.active,
                    searchQuery = visibleSearch.query,
                    onSearchQueryChange = { viewModel.setSearchQuery(it) },
                    onCloseSearch = closeSearch,
                    onTitleLongPress = { if (canUnlockHidden) showUnlock = true },
                    onLock = viewModel::lock,
                    onUpdateLibrary = {
                        viewModel.updateLibrary()
                        showMessage(libraryUpdateMessage, false)
                    },
                    onUpdateCategory = {
                        viewModel.updateCategory(currentCategoryId)
                        showMessage(updatingCategoryMessage, currentCategoryHidden)
                    },
                    onImportBook = importBook,
                    onManageCategories = onManageCategories,
                    saveSearchState = !isUnlocked && !visibleSearch.isPrivate,
                    exitSearchImmediately = exitSearchImmediately,
                    privateSearchEpoch = visibleSearch.privateEpoch,
                    onPrivateSearchQueryChange = { value, epoch -> viewModel.setSearchQuery(value, epoch) },
                )
            }
        },
        bottomBar = {
            // Library keeps its no-fade slide so the bar feels glued to the app nav.
            SelectionActionBar(
                visible = selectionMode,
                enter = expandVertically(expandFrom = Alignment.Bottom),
                exit = shrinkVertically(shrinkTowards = Alignment.Bottom),
                actions = listOf(
                    SelectionAction(
                        label = stringResource(R.string.library_mark_read),
                        icon = AppIcons.DoneAll,
                        enabled = !completionSaving,
                        onClick = {
                            viewModel.setNovelsRead(selectedIds, true)
                            clearSelection()
                        },
                    ),
                    SelectionAction(
                        label = stringResource(R.string.library_download),
                        icon = AppIcons.Download,
                        onClick = {
                            viewModel.downloadNovels(selectedIds)
                            clearSelection()
                        },
                    ),
                    SelectionAction(
                        label = stringResource(R.string.move_to_category_title),
                        icon = AppIcons.Label,
                        onClick = { showBulkMove = true },
                    ),
                ),
                overflow = listOf(
                    SelectionAction(
                        label = stringResource(R.string.library_mark_unread),
                        enabled = !completionSaving,
                        onClick = {
                            viewModel.setNovelsRead(selectedIds, false)
                            clearSelection()
                        },
                    ),
                    SelectionAction(
                        label = stringResource(R.string.library_remove_from_library),
                        destructive = true,
                        onClick = { removal.remove(selectedIds) },
                    ),
                ),
            )
        },
    ) { padding ->
        val onNovelClickWrapped: (NovelEntity) -> Unit = { novel ->
            // Navigate even when the extension is uninstalled (pkg blank): the
            // detail screen opens the novel read-only from the DB, keyed by its
            // sourceId, and flags the missing source.
            onNovelClick(viewModel.pkgForNovel(novel), novel.url, novel.sourceId)
        }
        LibraryContent(
            padding = padding,
            restored = restored,
            favoritesLoaded = snapshot != null,
            libraryHasNovels = !snapshot?.all.isNullOrEmpty(),
            tabs = tabs,
            displayedTabs = displayedTabs,
            displayedNovels = displayedNovels,
            pagerState = pagerState,
            chapterStats = chapterStats,
            badges = badges,
            epubSourceIds = epubSourceIds,
            cloudBooks = cloudBooks,
            displayMode = displayMode,
            gridColumns = gridColumns,
            selectedIds = selectedIds,
            selectionMode = selectionMode,
            searchActive = visibleSearch.active,
            searchQuery = visibleSearch.query,
            isFilterActive = isFilterActive,
            scrollToTopSignal = scrollToTopSignal,
            onOpenNovel = onNovelClickWrapped,
            onToggleSelection = toggleSelect,
            onClearSearch = { viewModel.setSearchQuery("") },
            onClearFilters = { viewModel.clearFilters() },
            onBrowse = onBrowse,
            onImportBook = importBook,
            onOpenSearch = { viewModel.openSearch() },
            onOpenFilter = { showFilterSheet = true },
        )
    }

    if (showFilterSheet) {
        ModalBottomSheet(
            onDismissRequest = { showFilterSheet = false },
            sheetState = filterSheetState,
        ) {
            FilterSortContent(
                sortField = sortField,
                sortDirection = sortDirection,
                filterStatuses = filterStatuses,
                filterStatusesExclude = filterStatusesExclude,
                filterUnreadOnly = filterUnreadOnly,
                filterDownloadedOnly = filterDownloadedOnly,
                filterNotifyEnabled = filterNotifyEnabled,
                filterAutoDownloadEnabled = filterAutoDownloadEnabled,
                filterMinUserRating = filterMinUserRating,
                filterMaxUserRating = filterMaxUserRating,
                filterType = filterType,
                filterAdult = filterAdult,
                filterSourceIds = filterSourceIds,
                librarySources = librarySources,
                filterActive = isFilterActive,
                onClearFilters = { viewModel.clearFilters() },
                onSortFieldChange = viewModel::setSortField,
                onToggleSortDirection = viewModel::toggleSortDirection,
                onStatusStateChange = viewModel::setFilterStatusState,
                onUnreadOnlyChange = viewModel::setFilterUnreadOnly,
                onDownloadedOnlyChange = viewModel::setFilterDownloadedOnly,
                onNotifyEnabledChange = viewModel::setFilterNotifyEnabled,
                onAutoDownloadEnabledChange = viewModel::setFilterAutoDownloadEnabled,
                onUserRatingRangeChange = viewModel::setFilterUserRatingRange,
                onFilterTypeChange = viewModel::setFilterType,
                onFilterAdultChange = viewModel::setFilterAdult,
                onToggleFilterSource = viewModel::toggleFilterSource,
            )
        }
    }

    if (showUnlock && canUnlockHidden) {
        HiddenCategoriesUnlockDialog(
            biometricEnabled = biometricEnabled,
            onVerifyPin = { pin -> viewModel.verifyAndUnlock(pin) },
            onUnlockedByBiometric = { viewModel.unlockFromBiometric() },
            onDismiss = { showUnlock = false },
        )
    }

    if (staging || pendingImport != null) {
        BookImportPreviewDialog(
            staged = pendingImport,
            importing = importing,
            canLeave = !writingImport,
            onConfirm = viewModel::confirmImport,
            onDismiss = { if (staging) viewModel.cancelStaging() else viewModel.cancelImport() },
        )
    }

    if (showBulkMove && selectedIds == selection && selectionMode) {
        MoveToCategorySheet(
            categories = categories,
            count = selectedIds.size,
            onSelect = { catId ->
                viewModel.moveNovels(selectedIds, catId)
                showBulkMove = false
                clearSelection()
            },
            onCreateCategory = { name ->
                viewModel.createCategoryAndMoveNovels(selectedIds, name)
                showBulkMove = false
                clearSelection()
            },
            onDismiss = { showBulkMove = false },
            unlock = if (canUnlockHidden) {
                HiddenCategoriesUnlock(
                    biometricEnabled = biometricEnabled,
                    onVerifyPin = viewModel::verifyAndUnlock,
                    onUnlockedByBiometric = viewModel::unlockFromBiometric,
                )
            } else null,
        )
    }
}

internal fun isLibraryLoading(
    restored: Boolean,
    favoritesLoaded: Boolean,
    displayedNovels: List<NovelEntity>?,
): Boolean = !restored || !favoritesLoaded || displayedNovels == null

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LibraryContent(
    padding: PaddingValues,
    restored: Boolean,
    favoritesLoaded: Boolean,
    libraryHasNovels: Boolean,
    tabs: List<String>,
    displayedTabs: List<LibraryTab>,
    displayedNovels: List<NovelEntity>?,
    pagerState: PagerState,
    chapterStats: Map<Long, NovelChapterStats>,
    badges: LibraryBadges,
    epubSourceIds: Set<Long>,
    cloudBooks: Map<String, CloudBookState>,
    displayMode: LibraryDisplayMode,
    gridColumns: Int,
    selectedIds: Set<Long>,
    selectionMode: Boolean,
    searchActive: Boolean,
    searchQuery: String,
    isFilterActive: Boolean,
    scrollToTopSignal: Int,
    onOpenNovel: (NovelEntity) -> Unit,
    onToggleSelection: (Long) -> Unit,
    onClearSearch: () -> Unit,
    onClearFilters: () -> Unit,
    onBrowse: () -> Unit,
    onImportBook: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenFilter: () -> Unit,
    loaderDelayMillis: Long = 200L,
) {
    Box(Modifier.fillMaxSize()) {
        // The pager waits until the saved-category restore resolves, so it is revealed
        // already on the correct tab instead of painting tab 0 and then visibly
        // scrolling to the remembered category. One loader covers that wait and the
        // first database answer, and stays away while both are quick.
        val loading = isLibraryLoading(restored, favoritesLoaded, displayedNovels)
        val showLoader = rememberDelayedVisibility(loading, delayMillis = loaderDelayMillis)
        if (restored) {
            SwipeTabRow(
                tabs = tabs,
                modifier = Modifier.padding(padding),
                pagerState = pagerState,
                style = SwipeTabStyle.PrimaryScrollable,
                // A lone "All" category shows no tab strip, just its page.
                hideTabRowForSingleTab = true,
            ) { page ->
                val tab = displayedTabs.getOrNull(page)
                val pageNovels = tab?.novels
                when {
                    !favoritesLoaded || pageNovels == null -> Box(Modifier.fillMaxSize())
                    pageNovels.isEmpty() -> LibraryEmptyState(
                        kind = libraryEmptyKind(tab, libraryHasNovels = libraryHasNovels),
                        searching = searchQuery.isNotBlank(),
                        filterActive = isFilterActive,
                        onClearSearch = onClearSearch,
                        onClearFilters = onClearFilters,
                        onBrowse = onBrowse,
                        onImportBook = onImportBook,
                    )
                    else -> LibraryNovels(
                        novels = pageNovels,
                        chapterStats = chapterStats,
                        badges = badges,
                        epubSourceIds = epubSourceIds,
                        cloudBooks = cloudBooks,
                        displayMode = displayMode,
                        gridColumns = gridColumns,
                        selectedIds = selectedIds,
                        onOpen = onOpenNovel,
                        onToggleSelection = onToggleSelection,
                        scrollToTopSignal = scrollToTopSignal,
                    )
                }
            }
        }
        if (showLoader) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        }

        // Floating pill mirroring Browse: Filter + Search anchored bottom-centre.
        if (!loading && !selectionMode && !searchActive) {
            LibraryBottomToolbar(
                onSearch = onOpenSearch,
                onFilter = onOpenFilter,
                filterActive = isFilterActive,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                    .tourTarget(TourKey.LibraryToolbar),
            )
        }
    }
}

internal class PrivateSnackbar(override val message: String) : SnackbarVisuals {
    override val actionLabel: String? = null
    override val withDismissAction = false
    override val duration = SnackbarDuration.Short
}

internal class DownloadSnackbar(
    override val message: String,
    val sensitive: Boolean = false,
) : SnackbarVisuals {
    override val actionLabel: String? = null
    override val withDismissAction = false
    override val duration = SnackbarDuration.Short
    var shown = false
}

internal fun SnackbarVisuals.isPrivateSnackbar(): Boolean =
    this is PrivateSnackbar || (this is DownloadSnackbar && sensitive)

@Composable
internal fun LibrarySnackbarHost(
    hostState: SnackbarHostState,
    isUnlocked: Boolean,
    modifier: Modifier = Modifier,
) {
    SnackbarHost(hostState, modifier = modifier) { data ->
        // Suppress private notices immediately on lock, even during exit fade-out.
        if (!isUnlocked && data.visuals.isPrivateSnackbar()) return@SnackbarHost
        val confirmation = data.visuals as? DownloadSnackbar
        Snackbar(data, Modifier.onPlaced { confirmation?.shown = true })
    }
}

/** Wait in the host's queue. A rotation can cancel us before this message reaches the screen. */
internal suspend fun showBatch(
    snackbarHostState: SnackbarHostState,
    downloads: DownloadConfirmations,
    batch: DownloadConfirmations.Batch,
    message: String,
) {
    val snackbar = DownloadSnackbar(message, sensitive = batch.sensitive)
    try {
        coroutineScope {
            val remaining = downloads.remainingMillis(batch)
            if (remaining <= 0) return@coroutineScope
            val display = launch(start = CoroutineStart.UNDISPATCHED) {
                // Undo can interrupt a message even before its first frame.
                while (!snackbar.shown) {
                    snapshotFlow { snackbarHostState.currentSnackbarData }.first { it == null }
                    // Elapsed time includes deep sleep, whereas the posted timeout does not.
                    if (downloads.remainingMillis(batch) <= 0) break
                    snackbarHostState.showSnackbar(snackbar)
                }
            }
            // Only expire messages that are still waiting. Let visible messages finish normally.
            if (withTimeoutOrNull(remaining) { display.join() } == null && !snackbar.shown) display.cancel()
        }
    } finally {
        if (snackbar.shown || downloads.remainingMillis(batch) <= 0) downloads.finish(batch)
    }
}
