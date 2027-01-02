package io.grimoire.app.ui.screen.browse

import io.grimoire.app.ui.component.shownName
import io.grimoire.app.ui.component.MenuAction
import io.grimoire.app.ui.component.ActionsMenu
import io.grimoire.app.ui.component.launchPicker
import io.grimoire.app.ui.component.rememberBookPicker
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import io.grimoire.app.ui.screen.settings.hidden.HiddenBookDialog
import io.grimoire.app.data.reading.selectContinueChapter
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.grimoire.app.R
import io.grimoire.app.ui.screen.extensions.LocalInstallDialogOpen
import io.grimoire.app.data.book.BOOK_MIME_TYPES
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.sync.BookFileView
import io.grimoire.app.data.sync.BookLockerSync
import io.grimoire.app.data.sync.BookTransfer
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.novelupdates.NuInfoState
import io.grimoire.app.domain.migration.MigrationState
import io.grimoire.app.ui.component.AutoRetryOnReturn
import io.grimoire.app.ui.component.ChapterItem
import io.grimoire.app.ui.component.CloudflareBlockedCard
import io.grimoire.app.ui.component.FastScroller
import io.grimoire.app.ui.component.GenreChips
import io.grimoire.app.ui.component.LibraryRemovalHost
import io.grimoire.app.ui.component.LibraryRemovalViewModel
import io.grimoire.app.ui.component.MoveToCategorySheet
import io.grimoire.app.ui.component.ReadingCompletionErrorDialog
import io.grimoire.app.ui.component.ScrollToTopButton
import io.grimoire.app.ui.component.rememberDelayedVisibility
import io.grimoire.app.ui.component.rememberShimmerAlpha
import io.grimoire.app.ui.component.showScrollToTop
import io.grimoire.app.ui.screen.library.BookImportMessage
import io.grimoire.app.ui.screen.library.BookImportPreviewDialog
import io.grimoire.app.ui.screen.library.HiddenCategoriesUnlock
import io.grimoire.app.ui.tour.TourKey
import io.grimoire.app.ui.tour.tourTarget
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.ui.component.ExpandableText
import io.grimoire.ui.component.SelectionTopBar
import io.grimoire.ui.icon.*
import io.grimoire.ui.novel.NovelActionRow
import io.grimoire.ui.novel.OverrideIndicator
import kotlinx.coroutines.launch

/**
 * [onOpenAccount] opens the account screen, for a book that has to be downloaded from the
 * Book Locker while signed out.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NovelDetailScreen(
    onNavigateBack: () -> Unit,
    onChapterClick: (pkg: String, novelUrl: String, chapter: ChapterEntity) -> Unit = { _, _, _ -> },
    onContinue: (pkg: String, novelUrl: String, chapter: ChapterEntity) -> Unit,
    onOpenWebView: (url: String) -> Unit = {},
    onOpenNuSeries: (slug: String) -> Unit = {},
    onNavigateToLogin: (pkg: String) -> Unit = {},
    onOpenSourceSettings: (pkg: String) -> Unit = {},
    onOpenExtensions: (query: String) -> Unit = {},
    onMigrate: (novelId: Long) -> Unit = {},
    onMigrationComplete: (pkg: String, url: String) -> Unit = { _, _ -> },
    onOpenAccount: () -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: NovelDetailViewModel = hiltViewModel(),
    bookLocker: BookLockerViewModel = hiltViewModel(),
    removal: LibraryRemovalViewModel = hiltViewModel(),
) {
    val book by viewModel.book.collectAsState()
    val unlocked by viewModel.isUnlocked.collectAsState()
    val locked = book?.locked(unlocked) == true
    var prompt by remember(locked) { mutableStateOf(false) }
    if (locked && (prompt || viewModel.isLocal)) {
        HiddenBookDialog(book?.hidden, onDismiss = {
            prompt = false
            if (viewModel.isLocal && !viewModel.isUnlocked.value) onNavigateBack()
        })
    }
    // Before the lock: leaving for the picker can lock the book, and the file is still for it.
    val bookPicker = rememberBookPicker(viewModel.bookImport::stage)
    // An import has no public catalog page. Never retain a private preview, selection,
    // scroll position or open editor when switching to the public page.
    if (locked && viewModel.isLocal) return
    key(locked) {
        NovelDetailContent(
            book, locked, { prompt = true },
            onNavigateBack, onChapterClick, onContinue, onOpenWebView, onOpenNuSeries,
            onNavigateToLogin, onOpenSourceSettings, onOpenExtensions, onMigrate,
            onMigrationComplete, onOpenAccount, bookPicker, modifier, viewModel, bookLocker, removal,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NovelDetailContent(
    book: io.grimoire.app.data.local.dao.CatalogBook?,
    locked: Boolean,
    askUnlock: () -> Unit,
    onNavigateBack: () -> Unit,
    onChapterClick: (pkg: String, novelUrl: String, chapter: ChapterEntity) -> Unit,
    onContinue: (pkg: String, novelUrl: String, chapter: ChapterEntity) -> Unit,
    onOpenWebView: (url: String) -> Unit,
    onOpenNuSeries: (slug: String) -> Unit,
    onNavigateToLogin: (pkg: String) -> Unit,
    onOpenSourceSettings: (pkg: String) -> Unit,
    onOpenExtensions: (query: String) -> Unit,
    onMigrate: (novelId: Long) -> Unit,
    onMigrationComplete: (pkg: String, url: String) -> Unit,
    onOpenAccount: () -> Unit,
    bookPicker: ActivityResultLauncher<Array<String>>,
    modifier: Modifier,
    viewModel: NovelDetailViewModel,
    bookLocker: BookLockerViewModel,
    removal: LibraryRemovalViewModel,
) {
    val sourceNovel by viewModel.sourceNovel.collectAsState()
    val effectiveNovel by viewModel.novel.collectAsState()
    val novel = if (locked) sourceNovel else effectiveNovel
    val fileState by bookLocker.view.collectAsState()
    val fileLookupReady by bookLocker.lookupReady.collectAsState()
    val canUploadSourceBook by bookLocker.canUploadSourceBook.collectAsState()
    val fileNotHere by bookLocker.notHere.collectAsState()
    val bookFile = fileState.takeUnless { locked || book == null }
    val showBookLocker = bookFile?.let(::bookLockerCardVisible) == true
    val storedChapters by viewModel.chapters.collectAsState()
    val chapters = remember(storedChapters, locked, viewModel.isEpubSource, fileState?.source) {
        when {
            !locked -> storedChapters
            viewModel.isEpubSource || fileState?.source == true -> emptyList()
            else -> storedChapters.map { it.catalogChapter() }
        }
    }
    val shared = remember(chapters) {
        chapters.groupingBy { it.url }.eachCount().filterValues { it > 1 }.keys
    }
    fun withAccess(action: () -> Unit) {
        when {
            !viewModel.canAccess -> askUnlock()
            viewModel.canUseSavedBook -> action()
        }
    }
    val chaptersRead by viewModel.chaptersRead.collectAsState()
    val isLoadingNovel by viewModel.isLoadingNovel.collectAsState()
    val isLoadingChapters by viewModel.isLoadingChapters.collectAsState()
    val novelError by viewModel.novelError.collectAsState()
    val novelErrorNeedsSource by viewModel.novelErrorNeedsSource.collectAsState()
    val chaptersError by viewModel.chaptersError.collectAsState()
    val listRefused by viewModel.listRefused.collectAsState()
    val cloudflareBlocked by viewModel.cloudflareBlocked.collectAsState()

    // Coming back from the WebView after a Cloudflare block retries the
    // interrupted fetch without waiting for the user to press Retry.
    AutoRetryOnReturn(blocked = { viewModel.cloudflareBlocked.value }) {
        viewModel.retryAfterCloudflare()
    }
    val isFavorite = !locked && book?.novel?.favorite == true
    val novelId by viewModel.novelId.collectAsState()
    val heldLinks by viewModel.heldLinks.collectAsState()
    val savedCopies by viewModel.reviewCopies.collectAsState()
    val copies = if (locked) emptyList() else savedCopies
    var reviewing by remember(novelId, locked, copies.isEmpty()) { mutableStateOf(false) }
    if (reviewing && copies.isNotEmpty()) {
        ChapterReview(copies, { viewModel.openCopy(novelId, it) }, { viewModel.deleteCopies(novelId, it) }) {
            reviewing = false
        }
    }
    val chapterPage by viewModel.chapterPage.collectAsState()
    val chapterPageTotal by viewModel.chapterPageTotal.collectAsState()
    val savedChapterSort by viewModel.chapterSort.collectAsState()
    var catalogSort by remember { mutableStateOf(ChapterSort.NUMBER_ASC) }
    val chapterSort = if (locked) catalogSort else savedChapterSort
    val categoryId = book?.novel?.categoryId.takeIf { isFavorite }
    val categories by viewModel.categories.collectAsState()
    val savedBookDownload by viewModel.bookDownload.collectAsState()
    val bookDownload = if (locked) BookDownloadState.Idle else savedBookDownload
    val savedNuState by viewModel.nuState.collectAsState()
    val nuState = if (locked && savedNuState !is NuInfoState.Disabled && savedNuState !is NuInfoState.Idle) {
        NuInfoState.NotLoaded
    } else savedNuState
    val loginState by viewModel.loginState.collectAsState()
    val savedOverrides by viewModel.overrides.collectAsState()
    val overrides = if (locked) NovelOverrides() else savedOverrides
    val savedCoverModel by viewModel.coverModel.collectAsState()
    val coverModel = if (locked) novel.thumbnailUrl?.takeIf { it.startsWith("http") } else savedCoverModel
    val hasLockedChapters by viewModel.hasLockedChapters.collectAsState()
    val includeLockedInTotals by viewModel.includeLockedInTotals.collectAsState()
    val notifyOnNewChapters by viewModel.notifyOnNewChapters.collectAsState()
    val notifyOnNewLockedChapters by viewModel.notifyOnNewLockedChapters.collectAsState()
    val autoDownloadNewChapters by viewModel.autoDownloadNewChapters.collectAsState()
    val migrationState by viewModel.migrationState.collectAsState()
    val sourceMissing by viewModel.sourceMissing.collectAsState()
    val missingSourceName by viewModel.missingSourceName.collectAsState()
    val missingSourceAvailable by viewModel.missingSourceAvailable.collectAsState()
    val missingSourceInstallState by viewModel.missingSourceInstallState.collectAsState()
    val detailContext = LocalContext.current
    val migrateFromTitle by viewModel.migrateFromTitle.collectAsState()
    val savedRefreshSummary by viewModel.refreshSummary.collectAsState()
    val refreshSummary = if (locked) null else savedRefreshSummary

    // Re-check sign-in on every resume. Returning from the login WebView fires a
    // resume reliably, whereas the nav saved-state result is easy to miss — so
    // this is what clears the locked-chapters banner after a fresh login. Mirrors
    // SourceSettingsScreen. recheckLoginState polls + de-dupes itself.
    if (viewModel.supportsWebViewLogin) {
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) viewModel.recheckLoginState()
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
    }

    var showCategoryDialog by remember { mutableStateOf(false) }
    val biometricEnabled by viewModel.biometricEnabled.collectAsState()
    val canUnlockHidden by viewModel.canUnlockHidden.collectAsState()
    var showMigrateConfirm by remember { mutableStateOf(false) }
    var migrateMatchCount by remember { mutableIntStateOf(0) }
    var showNotifSheet by remember { mutableStateOf(false) }
    var lockedDialogChapter by remember { mutableStateOf<ChapterEntity?>(null) }
    var editingField by remember { mutableStateOf<EditableField?>(null) }
    var showEditDetails by remember { mutableStateOf(false) }
    val savedSearchQuery by viewModel.searchQuery.collectAsState()
    var catalogQuery by remember { mutableStateOf("") }
    val searchQuery = if (locked) catalogQuery else savedSearchQuery
    fun search(query: String) {
        if (locked) catalogQuery = query else viewModel.setSearchQuery(query)
    }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    val searchActive = searchOpen || searchQuery.isNotBlank()
    val closeSearch = {
        searchOpen = false
        search("")
    }
    BackHandler(enabled = searchActive) { closeSearch() }
    var showJumpDialog by remember { mutableStateOf(false) }
    var showDownloadsSheet by remember { mutableStateOf(false) }
    val deletion = DeleteDownloadsDialog(viewModel.downloadManager)
    var removeEdition by remember { mutableStateOf<BookFileView?>(null) }
    var deleteLocal by remember { mutableStateOf<Pair<BookLockerSync.DeleteWarning, () -> Unit>?>(null) }
    var openJob by remember { mutableStateOf<Job?>(null) }
    var openingAction by remember { mutableStateOf<SourceBookAction?>(null) }
    var openingBook by remember { mutableStateOf(false) }
    LifecycleResumeEffect(bookLocker) {
        onPauseOrDispose {
            openJob?.cancel()
            openingBook = false
            openingAction = null
        }
    }
    var showLinkNovelUpdates by remember { mutableStateOf(false) }
    var showShareSheet by remember { mutableStateOf(false) }
    var showRateDialog by remember { mutableStateOf(false) }
    var showMissingSourceDialog by remember { mutableStateOf(false) }
    val savedUserRating by viewModel.userRating.collectAsState()
    val userRating = if (locked) null else savedUserRating

    val bulkSaving by viewModel.bulkCompletion.saving.collectAsState()
    val bulkNotice by viewModel.bulkCompletion.notice.collectAsState()
    if (!locked) bulkNotice?.let { notice ->
        ReadingCompletionErrorDialog(notice, viewModel.bulkCompletion::retry, viewModel.bulkCompletion::dismiss)
    }

    val snackbarHostState = remember { SnackbarHostState() }
    LibraryRemovalHost(snackbarHostState, viewModel = removal)
    val isExporting by viewModel.isExporting.collectAsState()
    val exportEvent by viewModel.exportEvent.collectAsState()
    LaunchedEffect(exportEvent) {
        if (!locked) exportEvent?.let {
            snackbarHostState.showSnackbar(it.message)
            viewModel.consumeExportEvent()
        }
    }
    val staging by viewModel.bookImport.staging.collectAsState()
    val pendingImport by viewModel.bookImport.pending.collectAsState()
    val importing by viewModel.bookImport.importing.collectAsState()
    val writingImport by viewModel.bookImport.writing.collectAsState()
    val importMessage by viewModel.bookImport.message.collectAsState()
    // Why this book was not stored, or a file that could not be read, is told on the card that asked for it.
    val importProblem = (importMessage as? BookImportMessage.Failed)?.takeIf { it.url == null || it.url == viewModel.novelUrl }
    val importResources = LocalResources.current
    LaunchedEffect(importMessage) {
        val text = when (val message = importMessage) {
            is BookImportMessage.Imported -> message.text(importResources)
            is BookImportMessage.Failed -> message.text.takeIf { importProblem == null }
            null -> null
        } ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(text)
        viewModel.bookImport.consumeMessage()
    }
    val anotherBook = pendingImport?.takeIf { it.url != viewModel.novelUrl }
    if (anotherBook != null) {
        BookImportPreviewDialog(
            staged = anotherBook,
            importing = importing,
            canLeave = !writingImport,
            onConfirm = viewModel.bookImport::confirm,
            onDismiss = viewModel.bookImport::cancel,
        )
    }
    val pickerMissingMessage = stringResource(R.string.file_picker_missing)
    val epubExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/epub+zip"),
    ) { uri -> if (uri != null) viewModel.exportEpub(uri) }

    var selectedIds by remember { mutableStateOf(emptySet<Long>()) }
    val selectionMode = selectedIds.isNotEmpty()
    val clearSelection = { selectedIds = emptySet() }
    val toggleSelect: (Long) -> Unit = { id ->
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
    }
    BackHandler(enabled = selectionMode) { clearSelection() }
    val selectedChapters = chapters.filter { it.id in selectedIds }

    val hasUploadDates by remember(chapters) {
        derivedStateOf { chapters.any { it.uploadDate > 0L } }
    }

    val savedContinue by viewModel.continueChapter.collectAsState()
    val continueChapter = if (locked) remember(chapters) { selectContinueChapter(chapters, null) } else savedContinue
    val savedShowContinueLabel by viewModel.showContinueLabel.collectAsState()
    val showContinueLabel = if (locked) false else savedShowContinueLabel

    // Nudge the user to sign in only when it would actually help: there are
    // locked chapters and the source supports login but isn't signed in.
    val showLoginBanner = loginState == LoginState.SIGNED_OUT && hasLockedChapters

    val sortedChapters by viewModel.displayedChapters.collectAsState()
    val displayedChapters = if (locked) remember(chapters, chapterSort, searchQuery) {
        projectChapters(chapters, chapterSort, searchQuery)
    } else sortedChapters

    val sourceBook = viewModel.isEpubSource || bookFile?.source == true
    val isBook = viewModel.isLocal || sourceBook
    val chaptersWithPart = remember(chapters, novel.title, isBook) {
        if (isBook) chaptersNeedingPartNumber(chapters, novel.title) else emptySet()
    }
    val savedChapters = chapters.any { it.downloadStatus in ChapterDownloadStatus.HAS_CONTENT_ORDINALS }
    val damagedEdition by viewModel.damagedEdition.collectAsState()
    // An import has no text until its file is here. It may have its chapters already, when it was deleted here.
    val importGone = viewModel.isLocal && bookFile?.local == false && !savedChapters
    val notHere = fileNotHere.takeIf { importGone && chaptersRead }
    val action = when {
        sourceBook -> sourceBookAction(
            continueChapter?.downloadStatus in ChapterDownloadStatus.HAS_CONTENT_ORDINALS,
            bookFile, viewModel.isEpubSource, isFavorite, damagedEdition,
        )
        importGone && notHere != BookNotHere.IMPORT && isFavorite && bookFile?.cloudOnly == true && bookFile?.syncing == true -> SourceBookAction.FETCH
        else -> null
    }
    val cloudBook = bookFile?.takeIf { action == SourceBookAction.FETCH }
    val canRead = when (action) {
        null -> continueChapter != null && !importGone && (!sourceMissing || savedChapters || viewModel.isLocal)
        SourceBookAction.READ, SourceBookAction.RESTORE, SourceBookAction.FETCH -> true
        else -> false
    }
    val hasNovel = book != null && (novel.title.isNotBlank() || (!isLoadingNovel && novelError == null))
    // Without its source there is no way to a chapter list this device does not have yet.
    val noListWithoutSource = sourceMissing && chapters.isEmpty() && chaptersRead && !sourceBook
    val detailItems = detailItems(
        hasNovel = hasNovel,
        hasError = novelError != null && !isLoadingNovel,
        hasGenres = novel.genres.isNotEmpty() || overrides.genres != null,
        hasDescription = !novel.description.isNullOrBlank(),
        showBookLocker = showBookLocker || notHere != null,
        showEpubDownload = showEpubDownload(action, bookFile, viewModel.isEpubSource, showBookLocker, bookDownload),
        showNovelUpdates = nuState !is NuInfoState.Idle && nuState !is NuInfoState.Disabled,
        showChapterControls = showsChapterCount(sourceBook || viewModel.isLocal, chapters.isNotEmpty(), noListWithoutSource),
        showSourceMissing = noListWithoutSource,
        hasChaptersError = chaptersError != null,
        quietChaptersError = !listRefused && !(cloudflareBlocked && novelError == null),
        showLockedBanner = showLoginBanner,
    )

    val savedAccountChapters by viewModel.accountChapters.collectAsState()
    val accountChapters = if (noListWithoutSource && !locked) savedAccountChapters else emptyList()
    var allAccountChapters by rememberSaveable { mutableStateOf(false) }

    val listState = rememberLazyListState()
    RefreshFailureSnackbar(viewModel.refreshFailures, listState, snackbarHostState)
    // Show the title in the bar (and make the bar prominent) once the header title scrolls under it.
    val density = LocalDensity.current
    val showBarTitle by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex > 0 ||
                listState.firstVisibleItemScrollOffset > with(density) { 48.dp.toPx() }
        }
    }
    // Delay chapter loaders so a fast Room read doesn't flash a loader.
    val showChapterSkeleton = rememberDelayedVisibility(isLoadingChapters && chapters.isEmpty())
    val updatingChapters = rememberDelayedVisibility(isLoadingChapters && chapters.isNotEmpty())
    val coroutineScope = rememberCoroutineScope()

    val scrollToChapter: (Int) -> Boolean = { index ->
        if (index >= 0) coroutineScope.launch { listState.scrollToItem(detailItems.size + index) }
        index >= 0
    }

    // The snackbar outlives recompositions; read the list as it is when "Show" is tapped.
    val currentChapters by rememberUpdatedState(displayedChapters)
    val currentScrollToChapter by rememberUpdatedState(scrollToChapter)
    val resources = LocalResources.current
    LaunchedEffect(refreshSummary) {
        val summary = refreshSummary ?: return@LaunchedEffect
        val result = snackbarHostState.showSnackbar(
            resources.getQuantityString(R.plurals.novel_refresh_new_chapters, summary.count, summary.count),
            actionLabel = resources.getString(R.string.action_show),
        )
        if (result == SnackbarResult.ActionPerformed) {
            currentScrollToChapter(currentChapters.indexOfFirst { it.id == summary.firstChapterId })
        }
        viewModel.acknowledgeRefreshSummary()
    }

    if (showCategoryDialog && categories.isNotEmpty()) {
        MoveToCategorySheet(
            categories = categories,
            count = 1,
            onSelect = { targetId ->
                viewModel.setCategory(targetId)
                showCategoryDialog = false
            },
            onCreateCategory = { name ->
                viewModel.createCategoryAndMove(name)
                showCategoryDialog = false
            },
            onDismiss = { showCategoryDialog = false },
            currentCategoryId = categoryId,
            showCurrent = true,
            unlock = if (canUnlockHidden) {
                HiddenCategoriesUnlock(
                    biometricEnabled = biometricEnabled,
                    onVerifyPin = viewModel::verifyAndUnlock,
                    onUnlockedByBiometric = viewModel::unlockFromBiometric,
                )
            } else null,
        )
    }

    if (showNotifSheet) {
        NewChaptersSheet(
            notifyNew = notifyOnNewChapters,
            onNotifyNew = viewModel::setNotifyOnNewChapters,
            notifyLocked = notifyOnNewLockedChapters,
            onNotifyLocked = viewModel::setNotifyOnNewLockedChapters,
            autoDownload = autoDownloadNewChapters,
            onAutoDownload = viewModel::setAutoDownloadNewChapters,
            onDismiss = { showNotifSheet = false },
        )
    }

    if (showRateDialog) {
        RateNovelDialog(
            current = userRating,
            onSetRating = viewModel::setUserRating,
            onDismiss = { showRateDialog = false },
        )
    }

    LaunchedEffect(sourceMissing) {
        if (!sourceMissing) showMissingSourceDialog = false
    }

    // One dialog at a time: the trust question takes over until it is answered.
    if (!LocalInstallDialogOpen.current && showMissingSourceDialog) {
        MissingSourceDialog(
            sourceName = missingSourceName,
            canInstall = missingSourceAvailable != null,
            installState = missingSourceInstallState,
            onInstall = viewModel::installMissingSource,
            onOpenExtensions = {
                showMissingSourceDialog = false
                onOpenExtensions(missingSourceName.orEmpty())
            },
            onDismiss = { showMissingSourceDialog = false },
        )
    }

    if (showShareSheet) {
        // Snapshot the stats once as the sheet opens so the card renders a single time.
        val shareData = remember { shareData(novel, coverModel, userRating, chapters, includeLockedInTotals) }
        ShareNovelDialog(
            data = shareData,
            novelUrl = viewModel.novelWebUrl,
            showCopyLink = !viewModel.isLocal,
            canShare = { locked || viewModel.canUseSavedBook },
            onDismiss = { showShareSheet = false },
        )
    }

    if (showDownloadsSheet && !viewModel.isLocal) {
        DownloadsSheet(
            chapters = chapters,
            onDownloadAll = viewModel::downloadAll,
            onDownloadUnread = viewModel::downloadUnread,
            onDownloadNext = { viewModel.downloadNext(10) },
            onCancelQueued = viewModel::cancelAllDownloads,
            onDeleteAll = { deletion.request(chapters.filter { it.downloadStatus in ChapterDownloadStatus.HAS_CONTENT_ORDINALS }, all = true) },
            onDismiss = { showDownloadsSheet = false },
        )
    }

    deleteLocal?.let { (warning, confirmed) ->
        DeleteSourceDownloadDialog(
            warning = warning,
            onConfirm = confirmed,
            onDismiss = { deleteLocal = null },
        )
    }
    removeEdition?.let { shown ->
        RemoveFromBookLockerDialog(
            onConfirm = { bookLocker.removeFromCloud(shown) },
            onDismiss = { removeEdition = null },
        )
    }

    if (showLinkNovelUpdates) {
        LinkNovelUpdatesDialog(
            initialQuery = novel.title,
            viewModel = viewModel,
            onDismiss = { showLinkNovelUpdates = false },
        )
    }

    if (showJumpDialog) {
        val nextUnread = continueChapter?.takeIf { !it.read }
        JumpDialog(
            nextUnreadLabel = nextUnread?.let { ch ->
                ch.name.ifBlank {
                    val n = ch.chapterNumber
                    if (n > 0f) {
                        val pretty = if (n % 1f == 0f) n.toInt().toString() else n.toString()
                        stringResource(R.string.novel_chapter_number, pretty)
                    } else stringResource(R.string.novel_next_chapter)
                }
            },
            onJumpToNextUnread = {
                scrollToChapter(displayedChapters.indexOfFirst { it.url == nextUnread?.url })
                showJumpDialog = false
            },
            onDismiss = { showJumpDialog = false },
            onJump = { target ->
                scrollToChapter(findJumpIndex(displayedChapters, target)).also { found ->
                    if (found) showJumpDialog = false
                }
            },
        )
    }

    lockedDialogChapter?.let { locked ->
        LockedChapterDialog(
            sourceName = viewModel.sourceName,
            signedIn = loginState == LoginState.SIGNED_IN,
            onSignIn = {
                lockedDialogChapter = null
                onNavigateToLogin(viewModel.pkg)
            },
            onOpenWebsite = {
                lockedDialogChapter = null
                onOpenWebView(viewModel.absoluteWebUrl(locked.url))
            },
            onDismiss = { lockedDialogChapter = null },
        )
    }

    if (showEditDetails) {
        EditDetailsSheet(
            onPick = { field ->
                showEditDetails = false
                editingField = field
            },
            onDismiss = { showEditDetails = false },
        )
    }

    editingField?.let { field ->
        MetadataFieldEditSheet(
            field = field,
            source = sourceNovel,
            overrides = overrides,
            onSave = viewModel::saveMetadataOverrides,
            onDismiss = { editingField = null },
        )
    }

    LaunchedEffect(migrationState) {
        if (migrationState == MigrationState.Success) onMigrationComplete(viewModel.pkg, novel.url)
    }

    if (showMigrateConfirm) {
        ConfirmMigrationDialog(
            matchCount = migrateMatchCount,
            fromTitle = migrateFromTitle,
            onConfirm = {
                showMigrateConfirm = false
                viewModel.confirmMigration()
            },
            onDismiss = { showMigrateConfirm = false },
        )
    }

    (migrationState as? MigrationState.Error)?.let { error ->
        MigrationFailedDialog(error.message, viewModel::dismissMigrationError)
    }

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            if (selectionMode) {
                val displayedIds = displayedChapters.mapTo(mutableSetOf()) { it.id }
                val allSelected = selectedIds.containsAll(displayedIds)
                SelectionTopBar(
                    count = selectedIds.size,
                    onClear = clearSelection,
                    onSelectAll = { selectedIds = if (allSelected) emptySet() else displayedIds },
                    allSelected = allSelected,
                )
            } else if (searchActive) {
                ChapterSearchTopBar(
                    query = searchQuery,
                    onQueryChange = ::search,
                    // Coming back to a page that was already searching shouldn't raise the keyboard.
                    requestFocus = searchQuery.isBlank(),
                    onClose = closeSearch,
                )
            } else {
                NovelDetailTopBar(
                    title = novel.title,
                    showTitle = showBarTitle,
                    onNavigateBack = onNavigateBack,
                ) {
                    // A whole book has no new chapters to fetch.
                    val newChapters = isFavorite && novelId > 0L && !viewModel.isLocal && !sourceBook && !sourceMissing
                    val newChaptersLabel = newChaptersLabel(
                        notificationsOn = notifyOnNewChapters || notifyOnNewLockedChapters,
                        autoDownloadOn = autoDownloadNewChapters,
                    )
                    ActionsMenu(
                        modifier = if (newChapters) Modifier.tourTarget(TourKey.NovelNotifications) else Modifier,
                        groups = listOf(
                            buildList {
                                if (chapters.any { !it.read }) {
                                    add(MenuAction(stringResource(R.string.novel_mark_all_read), !bulkSaving) { withAccess { viewModel.markAllRead(true) } })
                                }
                                if (chapters.any { it.read }) {
                                    add(MenuAction(stringResource(R.string.novel_mark_all_unread), !bulkSaving) { viewModel.markAllRead(false) })
                                }
                            },
                            buildList {
                                if (newChapters) {
                                    add(MenuAction(stringResource(newChaptersLabel)) { showNotifSheet = true })
                                }
                                if (hasNovel && novel.title.isNotBlank()) {
                                    add(MenuAction(stringResource(R.string.action_share)) { showShareSheet = true })
                                }
                                if (novelId > 0L) {
                                    add(MenuAction(stringResource(R.string.novel_edit_details)) { withAccess { showEditDetails = true } })
                                }
                                if (isFavorite && novelId > 0L) {
                                    add(MenuAction(stringResource(R.string.novel_migrate_action)) { onMigrate(novelId) })
                                }
                                // Exporting reads chapter text straight from the local download
                                // store, so it's offered whenever at least one chapter is saved
                                // on-device — including books that were themselves imported.
                                if (novelId > 0L && chapters.any { it.downloadStatus in ChapterDownloadStatus.HAS_CONTENT_ORDINALS }) {
                                    add(
                                        MenuAction(stringResource(R.string.novel_export_epub), !isExporting) {
                                            epubExportLauncher.launchPicker(viewModel.suggestedExportFileName()) {
                                                coroutineScope.launch { snackbarHostState.showSnackbar(pickerMissingMessage) }
                                            }
                                        },
                                    )
                                }
                                if (canRedownloadBook(bookFile, viewModel.isEpubSource)) {
                                    val moving = bookFile?.transfer == BookTransfer.Uploading || bookFile?.transfer == BookTransfer.Downloading
                                    add(
                                        MenuAction(
                                            stringResource(R.string.novel_redownload_epub),
                                            !moving && bookDownload !is BookDownloadState.Downloading,
                                            viewModel::downloadBook,
                                        ),
                                    )
                                }
                                if (sourceBook && (savedChapters || bookFile?.local == true) && bookFile?.transfer !is BookTransfer.Uploading) {
                                    add(MenuAction(stringResource(R.string.downloads_delete_download)) {
                                        val shown = bookFile
                                        coroutineScope.launch {
                                            val hash = shown?.localHash
                                            val account = shown?.account
                                            viewModel.deleteSourceDownload(hash, account)?.let { question ->
                                                deleteLocal = question.warning to {
                                                    coroutineScope.launch { viewModel.deleteSourceDownload(hash, account, question) }
                                                }
                                            }
                                        }
                                    })
                                }
                                bookFile?.let { file ->
                                    if (isFavorite && canRemoveFromBookLocker(file)) {
                                        add(MenuAction(stringResource(R.string.downloads_delete_download)) { viewModel.deleteImportDownload(file.account) })
                                    }
                                    if (canUploadToBookLocker(file)) {
                                        add(MenuAction(stringResource(R.string.book_locker_upload), onClick = bookLocker::uploadAgain))
                                    }
                                    if (canRemoveFromBookLocker(file)) {
                                        add(MenuAction(stringResource(R.string.book_locker_remove)) { removeEdition = file })
                                    }
                                }
                                if (viewModel.hasSourceSettings) {
                                    add(MenuAction(stringResource(R.string.novel_source_settings)) { onOpenSourceSettings(viewModel.pkg) })
                                }
                            },
                        ),
                    )
                }
            }
        },
        bottomBar = {
            Column {
                val chapter = continueChapter
                if (canRead && !viewModel.isMigrationTarget && !selectionMode) {
                    val label = when {
                        cloudBook != null && (cloudBook.hasResume || chapter == null) -> cloudReadLabel(cloudBook, novel.title)
                        chapter != null -> readButtonLabel(chapter, showContinueLabel, isBook, novel.title)
                        else -> ReadButtonLabel(R.string.novel_continue)
                    }
                    val continueDownloading = !locked &&
                        waitsForDownload(cloudBook, tapped = openingBook && openingAction == SourceBookAction.FETCH)
                    val continueBusy = !locked && (openingBook || continueDownloading)
                    val missingSourceTarget = continueNeedsMissingSource(action, viewModel.isLocal, sourceMissing, chapter)
                    NovelContinueButton(
                        label = label,
                        busy = continueBusy,
                        downloading = continueDownloading,
                        onClick = {
                            if (locked) askUnlock()
                            else if (missingSourceTarget) showMissingSourceDialog = true
                            else if (!continueBusy && openJob?.isActive != true) {
                                openingBook = true
                                openingAction = action
                                openJob = coroutineScope.launch(Dispatchers.Main.immediate) {
                                    try {
                                        val next = when (action) {
                                            SourceBookAction.RESTORE -> viewModel.restoreOriginal(bookFile?.localHash)
                                            SourceBookAction.FETCH -> if (bookLocker.fetchToRead()) viewModel.afterDownload() else null
                                            else -> viewModel.continueAfterImport(chapter, readableBook = isBook && savedChapters)
                                        }
                                        if (next != null) onContinue(viewModel.pkg, viewModel.novelUrl, next)
                                    } finally {
                                        openingBook = false
                                        openingAction = null
                                    }
                                }
                            }
                        },
                        buttonModifier = Modifier.tourTarget(TourKey.NovelRead),
                    )
                }
                if (!locked && !selectionMode && viewModel.isMigrationTarget && novelId > 0L &&
                    novelId != viewModel.migrateFromId
                ) {
                    Surface(shadowElevation = 8.dp) {
                        Button(
                            onClick = {
                                coroutineScope.launch {
                                    migrateMatchCount = viewModel.migrationMatchCount()
                                    showMigrateConfirm = true
                                }
                            },
                            enabled = migrationState != MigrationState.Running && chapters.isNotEmpty(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                        ) {
                            Text(
                                stringResource(
                                    if (migrationState == MigrationState.Running) R.string.novel_migrating
                                    else R.string.novel_migrate_here,
                                ),
                            )
                        }
                    }
                }
                ChapterSelectionBar(
                    visible = selectionMode,
                    actions = chapterActions(selectedChapters, canDownload = !viewModel.isLocal && !sourceBook),
                    markEnabled = !bulkSaving,
                    onAction = { action ->
                        val index = displayedChapters.indexOfFirst { it.id in selectedIds }
                        when (action) {
                            ChapterAction.MARK_READ -> viewModel.markChaptersRead(selectedIds.toList(), true)
                            ChapterAction.MARK_UNREAD -> viewModel.markChaptersRead(selectedIds.toList(), false)
                            ChapterAction.DOWNLOAD -> viewModel.downloadChapters(selectedChapters)
                            ChapterAction.DELETE -> deletion.request(selectedChapters)
                            ChapterAction.DOWNLOAD_AGAIN -> viewModel.redownloadChapters(selectedChapters)
                            ChapterAction.CANCEL_DOWNLOAD -> viewModel.cancelDownloads(selectedChapters)
                            ChapterAction.SELECT_ABOVE ->
                                selectedIds = selectedIds + displayedChapters.take(index + 1).map { it.id }
                            ChapterAction.SELECT_BELOW ->
                                if (index >= 0) selectedIds = selectedIds + displayedChapters.drop(index).map { it.id }
                        }
                        if (action != ChapterAction.SELECT_ABOVE && action != ChapterAction.SELECT_BELOW) clearSelection()
                    },
                )
            }
        },
    ) { padding ->
        val detailBody = @Composable {
            val showToTop by listState.showScrollToTop()
            Box(Modifier.fillMaxSize()) {
                FastScroller(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    thumbLabel = { fraction ->
                        val index = (fraction * listState.layoutInfo.totalItemsCount).toInt() - detailItems.size
                        displayedChapters.getOrNull(index.coerceIn(0, displayedChapters.lastIndex.coerceAtLeast(0)))?.name
                    },
                ) {
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(bottom = 16.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        if (!hasNovel && isLoadingNovel) {
                            item(key = "skeleton") { NovelDetailSkeleton() }
                        }
                        items(detailItems, key = { it.name }) { item ->
                            when (item) {
                                DetailItem.ERROR -> when {
                                    cloudflareBlocked -> CloudflareBlockedCard(
                                        sourceName = viewModel.sourceName,
                                        onOpenWebView = { onOpenWebView(viewModel.novelWebUrl) },
                                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                                    )
                                    novelErrorNeedsSource -> DetailLoadError(
                                        novelError.orEmpty(),
                                        stringResource(R.string.action_open_extensions),
                                        onAction = { onOpenExtensions(missingSourceName.orEmpty()) },
                                    )
                                    else -> DetailLoadError(
                                        novelError.orEmpty(),
                                        stringResource(R.string.action_retry),
                                        onAction = viewModel::retryNovel,
                                    )
                                }

                                DetailItem.HEADER -> NovelHeader(
                                    novel = novel,
                                    overrides = overrides,
                                    coverModel = coverModel,
                                    sourceName = viewModel.sourceName,
                                    formatLabel = localFormatLabel(viewModel.pkg, viewModel.novelUrl),
                                    sourceMissing = sourceMissing,
                                    missingSourceName = missingSourceName,
                                    onSourceMissingClick = { showMissingSourceDialog = true },
                                    onEditField = { withAccess { editingField = it } },
                                    onSetCoverUri = { withAccess { viewModel.setCustomCoverFromUri(it) } },
                                    onSetCoverUrl = { withAccess { viewModel.setCustomCoverUrl(it) } },
                                    onResetCover = viewModel::resetCustomCover,
                                )

                                DetailItem.ACTIONS -> NovelActionRow(
                                    inLibrary = isFavorite,
                                    onToggleLibrary = { if (isFavorite) removal.remove(setOf(novelId)) else viewModel.addToLibrary(askUnlock) },
                                    showWebView = !viewModel.isLocal && !sourceMissing,
                                    onOpenWebView = { onOpenWebView(viewModel.novelWebUrl) },
                                    categoryName = if (isFavorite && categories.isNotEmpty()) {
                                        categories.firstOrNull { cat ->
                                            if (cat.isDefault) categoryId == null else cat.id == categoryId
                                        }?.shownName() ?: "—"
                                    } else {
                                        null
                                    },
                                    onEditCategory = { showCategoryDialog = true },
                                    userRating = userRating,
                                    onRate = { showRateDialog = true },
                                    addToLibraryModifier = Modifier.tourTarget(TourKey.NovelAddToLibrary),
                                )

                                DetailItem.GENRES -> Row(
                                    modifier = Modifier.animateItem().fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    GenreChips(
                                        genres = novel.genres,
                                        onLongPress = { withAccess { editingField = EditableField.GENRES } },
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(horizontal = 16.dp, vertical = 4.dp),
                                    )
                                    OverrideIndicator(overrides.genres != null) { withAccess { editingField = EditableField.GENRES } }
                                }

                                DetailItem.DESCRIPTION -> Row(
                                    modifier = Modifier.animateItem().fillMaxWidth(),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    ExpandableText(
                                        text = novel.description.orEmpty(),
                                        onLongClick = { withAccess { editingField = EditableField.DESCRIPTION } },
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(horizontal = 16.dp, vertical = 4.dp),
                                    )
                                    OverrideIndicator(overrides.description != null) { withAccess { editingField = EditableField.DESCRIPTION } }
                                }

                                DetailItem.BOOK_LOCKER -> bookFile?.let { file ->
                                    if (notHere != null) BookNotHereCard(
                                        what = notHere,
                                        problem = importProblem?.text
                                            ?: (file.transfer as? BookTransfer.Failed)?.let { stringResource(it.problem.messageRes) },
                                        importing = staging || pendingImport?.url == viewModel.novelUrl,
                                        onSignIn = onOpenAccount,
                                        onImport = {
                                            bookPicker.launchPicker(BOOK_MIME_TYPES) {
                                                coroutineScope.launch { snackbarHostState.showSnackbar(pickerMissingMessage) }
                                            }
                                        },
                                        onDownload = {
                                            viewModel.bookImport.consumeMessage()
                                            bookLocker.download()
                                        },
                                        modifier = Modifier.animateItem(),
                                    ) else BookLockerCard(
                                        view = file,
                                        onDownload = bookLocker::download,
                                        onRemove = { removeEdition = file },
                                        onUploadAgain = bookLocker::uploadAgain,
                                        onSignIn = onOpenAccount,
                                        modifier = Modifier.animateItem(),
                                    )
                                }

                                DetailItem.EPUB_DOWNLOAD -> {
                                    val hasBook = savedChapters || bookFile?.local == true
                                    EpubDownloadItem(
                                        state = bookDownload,
                                        hasBook = hasBook,
                                        primary = action == SourceBookAction.DOWNLOAD,
                                        onDownload = { withAccess(viewModel::downloadBook) },
                                        note = if (showNotInBookLockerNote(
                                                canUploadSourceBook = canUploadSourceBook,
                                                lookupReady = fileLookupReady,
                                                inLibrary = isFavorite,
                                                hasBook = hasBook,
                                                inCloud = bookFile?.inCloud == true,
                                            )
                                        ) {
                                            stringResource(R.string.book_locker_not_uploaded_other_device)
                                        } else {
                                            null
                                        },
                                        modifier = Modifier.animateItem(),
                                    )
                                }

                                DetailItem.NOVEL_UPDATES -> NovelUpdatesRow(
                                    state = nuState,
                                    onLoad = { withAccess(viewModel::loadNovelUpdates) },
                                    onOpenSeries = onOpenNuSeries,
                                    onChooseSeries = { withAccess { showLinkNovelUpdates = true } },
                                    modifier = Modifier.animateItem(),
                                )

                                DetailItem.SOURCE_MISSING -> MissingSourceChapters(
                                    sourceName = missingSourceName,
                                    canInstall = missingSourceAvailable != null,
                                    installState = missingSourceInstallState,
                                    onInstall = viewModel::installMissingSource,
                                    onOpenExtensions = { onOpenExtensions(missingSourceName.orEmpty()) },
                                    modifier = Modifier.animateItem(),
                                )

                                DetailItem.CHAPTER_CONTROLS -> {
                                    if (copies.isNotEmpty() && !selectionMode) {
                                        ReviewButton(copies.size) { reviewing = true }
                                    }
                                    val (read, total) = remember(chapters, includeLockedInTotals) {
                                        readProgress(chapters, includeLockedInTotals)
                                    }
                                    val pages = chapterPageTotal
                                    // Only worth counting when there is more than one page to wait for.
                                    val countsPages = isLoadingChapters && chapterPage > 0 && (chapterPage > 1 || (pages ?: 1) > 1)
                                    ChapterControls(
                                        summary = when {
                                            countsPages && pages != null && pages > 1 ->
                                                stringResource(R.string.novel_loading_page_of, chapterPage, pages)
                                            countsPages -> stringResource(R.string.novel_loading_page, chapterPage)
                                            searchQuery.isNotBlank() -> stringResource(
                                                R.string.novel_chapter_filtered_count,
                                                displayedChapters.size,
                                                chapters.size,
                                            )
                                            chapters.isEmpty() && (!chaptersRead || isLoadingNovel || isLoadingChapters || chaptersError != null) ->
                                                stringResource(R.string.novel_chapters_title)
                                            total > 0 -> stringResource(R.string.novel_read_progress, read, total)
                                            else -> pluralStringResource(
                                                R.plurals.novel_chapter_total,
                                                chapters.size,
                                                chapters.size,
                                            )
                                        },
                                        readFraction = if (total > 0 && !countsPages && searchQuery.isBlank()) read.toFloat() / total else null,
                                        // An imported book is on the device as a whole.
                                        downloads = if (viewModel.isLocal || sourceBook || chapters.isEmpty()) null
                                        else remember(chapters) { downloadSummary(chapters) },
                                        onDownloads = if (sourceMissing || sourceBook) null else ({ withAccess { showDownloadsSheet = true } }),
                                        // Without its file the chapters of an EPUB are counted, and not listed.
                                        showTools = (chapters.isNotEmpty() || isLoadingChapters) && (!sourceBook && !importGone || savedChapters),
                                        toolsEnabled = chapters.isNotEmpty(),
                                        sort = chapterSort,
                                        hasUploadDates = hasUploadDates,
                                        onJump = { showJumpDialog = true },
                                        onSearch = { searchOpen = true },
                                        onSort = { if (locked) catalogSort = it else viewModel.setSort(it) },
                                    )
                                }

                                DetailItem.CHAPTERS_ERROR -> if (cloudflareBlocked && novelError == null) {
                                    CloudflareBlockedCard(
                                        sourceName = viewModel.sourceName,
                                        onOpenWebView = { onOpenWebView(viewModel.novelWebUrl) },
                                        modifier = Modifier.animateItem().fillMaxWidth().padding(16.dp),
                                    )
                                } else {
                                    DetailLoadError(
                                        chaptersError.orEmpty(),
                                        stringResource(R.string.action_retry),
                                        onAction = viewModel::retryChapters,
                                        modifier = Modifier.animateItem(),
                                    )
                                }

                                DetailItem.CHAPTERS_NOTE -> ChaptersLoadNote(
                                    chaptersError.orEmpty(),
                                    onRetry = viewModel::retryChapters,
                                    modifier = Modifier.animateItem(),
                                )

                                DetailItem.LOCKED_BANNER -> LockedChaptersBanner(
                                    sourceName = viewModel.sourceName,
                                    onSignIn = { onNavigateToLogin(viewModel.pkg) },
                                    modifier = Modifier.animateItem(),
                                )
                            }
                        }

                        if (hasNovel) {
                            accountChapterItems(
                                chapters = accountChapters,
                                newestFirst = chapterSort == ChapterSort.NUMBER_DESC || chapterSort == ChapterSort.DATE_DESC,
                                expanded = allAccountChapters,
                                onToggle = { allAccountChapters = !allAccountChapters },
                            ) { showMissingSourceDialog = true }
                        }

                        if (showChapterSkeleton && hasNovel) {
                            item(key = "chapter_skeletons") {
                                val alpha = rememberShimmerAlpha()
                                Column { repeat(8) { ChapterSkeletonItem(alpha = alpha) } }
                            }
                        }
                        // Key by Room id, not URL — sources occasionally emit
                        // chapters that share a URL (e.g. paid Madara rows all
                        // serve href="#"), and Compose crashes the screen with
                        // IllegalArgumentException once a duplicate key composes.
                        if (hasNovel && (!sourceBook && !importGone || savedChapters)) items(displayedChapters, key = { it.id }) { chapter ->
                            val onDevice = !locked && (chapter.url in heldLinks || chapter.url in shared ||
                                chapter.url.isBlank() || chapter.url.trimStart().startsWith('#'))
                            val keptHere = onDevice && (chapter.read || chapter.firstReadAt != null ||
                                chapter.readProgress > 0 || chapter.readAnchorItemIndex != 0 || chapter.readAnchorItemOffset != 0 ||
                                chapter.downloadStatus in ChapterDownloadStatus.HAS_CONTENT_ORDINALS)
                            val partNote = if (chapter.id in chaptersWithPart) {
                                stringResource(R.string.novel_chapter_part, chapter.chapterNumber.toInt())
                            } else {
                                null
                            }
                            val deviceNote = if (keptHere) stringResource(R.string.chapter_on_device_only) else null
                            val note = listOfNotNull(partNote, deviceNote).joinToString(" · ").ifEmpty { null }
                            ChapterItem(
                                chapter = chapter,
                                note = note,
                                allowDownloadChanges = !viewModel.isLocal && !sourceBook &&
                                    (!onDevice || chapter.locked || chapter.downloadStatus in ChapterDownloadStatus.HAS_CONTENT_ORDINALS),
                                selected = chapter.id in selectedIds,
                                selectionMode = selectionMode,
                                onClick = { withAccess { onChapterClick(viewModel.pkg, viewModel.novelUrl, chapter) } },
                                onLockedClick = { lockedDialogChapter = chapter },
                                onToggleSelection = { withAccess { toggleSelect(chapter.id) } },
                                onDownload = { withAccess { viewModel.downloadChapter(chapter) } },
                                onCancelDownload = { viewModel.cancelDownload(chapter) },
                                onDeleteDownload = { deletion.request(listOf(chapter)) },
                                onRedownload = { viewModel.redownloadChapter(chapter) },
                            )
                        }
                    }
                }
                ScrollToTopButton(
                    visible = showToTop,
                    onClick = { coroutineScope.launch { listState.animateScrollToItem(0) } },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(16.dp),
                )
            }
        }
        if (viewModel.isLocal || sourceMissing) {
            // No live source to refresh against — render without pull-to-refresh.
            Box(Modifier.padding(padding)) { detailBody() }
        } else {
            PullToRefreshBox(
                isRefreshing = (isLoadingNovel && hasNovel) || updatingChapters,
                onRefresh = { if (viewModel.canAccess) viewModel.refresh() else askUnlock() },
                modifier = Modifier.padding(padding),
            ) { detailBody() }
        }
    }
}

internal fun continueNeedsMissingSource(
    action: SourceBookAction?,
    isLocal: Boolean,
    sourceMissing: Boolean,
    chapter: ChapterEntity?,
): Boolean = action == null && !isLocal && sourceMissing && chapter != null &&
    chapter.downloadStatus !in ChapterDownloadStatus.HAS_CONTENT_ORDINALS

/**
 * Primary read action docked below the book's list so it stays near the bottom for one hand and
 * never covers the Book Locker card or any row at any scroll position.
 */
@Composable
internal fun NovelContinueButton(
    label: ReadButtonLabel,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    buttonModifier: Modifier = Modifier,
    busy: Boolean = false,
    downloading: Boolean = busy,
) {
    val labelText = if (label.chapter == null) stringResource(label.text) else stringResource(label.text, label.chapter)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.CenterEnd,
    ) {
        if (busy) {
            Surface(
                shape = FloatingActionButtonDefaults.extendedFabShape,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f),
                contentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                modifier = buttonModifier
                    .heightIn(min = 56.dp)
                    .semantics(mergeDescendants = true) { disabled() },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        if (downloading) stringResource(R.string.novel_downloading) else labelText,
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        } else {
            ExtendedFloatingActionButton(
                onClick = onClick,
                modifier = buttonModifier,
            ) {
                Icon(AppIcons.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(12.dp))
                Text(
                    labelText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** "EPUB" or "TXT" for an imported book, null for a novel from a source. */
internal fun localFormatLabel(pkg: String, novelUrl: String): String? =
    if (pkg != LOCAL_PKG) null else LocalBooks.parse(novelUrl)?.format?.name
