package io.grimoire.app.ui.screen.browse

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.api.model.lang.Language
import io.grimoire.api.network.CloudflareException
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.app.R
import io.grimoire.reading.storage.ReadingPeriod
import io.grimoire.app.util.ContentLanguages
import io.grimoire.api.source.feature.ConfigurableSource
import io.grimoire.api.source.epub.EpubSource
import io.grimoire.api.source.feature.MultiHostSource
import io.grimoire.api.source.feature.MultiLanguageSource
import io.grimoire.api.source.Source
import io.grimoire.api.source.SourceInfo
import io.grimoire.api.source.feature.WebViewLoginSource
import io.grimoire.api.source.sourceIdFor
import io.grimoire.app.data.cover.CustomCoverStore
import io.grimoire.app.data.source.fetchAllChapters
import io.grimoire.app.data.sync.BookLockerSync
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.app.data.local.dao.CategoryDao
import io.grimoire.app.data.libraryupdate.ChapterListRefresher
import io.grimoire.app.data.libraryupdate.awaitingChapters
import io.grimoire.app.data.libraryupdate.ChapterRequests
import io.grimoire.app.data.libraryupdate.ChapterRefresh
import io.grimoire.app.data.libraryupdate.MAX_LOGGED_NEW_CHAPTERS
import io.grimoire.app.data.libraryupdate.NewChapter
import io.grimoire.app.data.libraryupdate.updateProblemFor
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.ReadingHistoryDao
import io.grimoire.app.data.reading.BulkReadingCompletion
import io.grimoire.app.data.reading.ResolvedResume
import io.grimoire.app.data.reading.resolveResume
import io.grimoire.app.data.reading.selectContinueChapter
import io.grimoire.app.data.reading.shouldShowContinueLabel
import io.grimoire.reading.NovelKey
import io.grimoire.reading.state.NovelReadingCompletionFacade
import io.grimoire.reading.storage.LibraryRepository
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.dao.CatalogBook
import io.grimoire.app.data.library.LibraryAccess
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.ReviewChapter
import io.grimoire.app.data.local.review
import io.grimoire.app.util.readableText
import io.grimoire.reading.decodeChapterContent
import androidx.room.withTransaction
import io.grimoire.app.data.local.dao.UpdateIssueDao
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import io.grimoire.app.data.local.entity.UpdateIssueEntity
import io.grimoire.app.data.local.entity.UpdateIssueSeverity
import io.grimoire.app.data.sync.KnownChapter
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.download.DownloadManager
import io.grimoire.app.data.download.storageFull
import io.grimoire.app.data.book.BookImportFailure
import io.grimoire.app.data.book.BookImporter
import io.grimoire.app.data.epub.EpubExporter
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.novelupdates.NuInfoState
import io.grimoire.app.data.novelupdates.NuSearchResult
import io.grimoire.app.data.preferences.LibraryPreferences
import io.grimoire.app.data.preferences.stateIn
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.domain.migration.MigrationState
import io.grimoire.app.domain.migration.NovelMigrator
import io.grimoire.app.domain.novelupdates.NovelUpdatesInfoRepository
import io.grimoire.app.extension.ExtensionInstallCoordinator
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.extension.serving
import io.grimoire.app.extension.InstallState
import io.grimoire.app.extension.repo.ExtensionItem
import io.grimoire.app.ui.screen.library.BookImportFlow
import io.grimoire.app.ui.screen.updates.text
import io.grimoire.app.ui.screen.webview.SOURCE_LOGIN_RESULT_KEY
import io.grimoire.app.util.AppLocale
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

private const val TAG = "NovelDetailViewModel"

internal const val BROWSE_TTL_MS = 30 * 60 * 1000L

/** A synced favorite may have no chapters yet. Wait only for this book, and let
 * the caller check again for chapters that arrived while the shelf was locked. */
internal suspend fun awaitChapterAccess(
    id: Long,
    book: StateFlow<CatalogBook?>,
    unlocked: StateFlow<Boolean>,
): Boolean {
    combine(book, unlocked) { row, open -> row == null || row.novel.id != id || !row.locked(open) }.first { it }
    val current = book.value ?: return false
    return current.novel.id == id && !current.locked(unlocked.value)
}

/** The displayed choice can still be stale after the import ends. Web chapters can open without saved text. */
internal suspend fun BookImporter.continueAfterImport(
    selected: ChapterEntity?, readableBook: Boolean, reselect: suspend () -> ChapterEntity?,
): ChapterEntity? {
    if (selected == null) return null
    val waited = awaitPlaces(selected.novelId)
    return if (waited || readableBook) reselect() else selected
}

@HiltViewModel
class NovelDetailViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val savedStateHandle: SavedStateHandle,
    private val extensionManager: ExtensionManager,
    private val extensionRepository: io.grimoire.app.extension.repo.ExtensionRepository,
    private val installCoordinator: ExtensionInstallCoordinator,
    private val novelDao: NovelDao,
    private val libraryRepository: LibraryRepository,
    private val access: LibraryAccess,
    private val database: AppDatabase,
    private val chapterDao: ChapterDao,
    private val chapterLists: ChapterListRefresher,
    private val readingHistoryDao: ReadingHistoryDao,
    novelCompletion: NovelReadingCompletionFacade,
    private val browsingHistoryDao: io.grimoire.app.data.local.dao.BrowsingHistoryDao,
    private val incognitoManager: io.grimoire.app.data.preferences.IncognitoManager,
    private val categoryDao: CategoryDao,
    private val updateIssueDao: UpdateIssueDao,
    internal val downloadManager: DownloadManager,
    private val bookImporter: BookImporter,
    private val epubExporter: EpubExporter,
    private val novelUpdatesRepository: NovelUpdatesInfoRepository,
    private val migrator: NovelMigrator,
    private val coverStore: CustomCoverStore,
    private val libraryPreferences: LibraryPreferences,
    private val locker: io.grimoire.app.data.sync.BookLockerSync,
    private val authManager: HiddenCategoriesAuthManager,
    private val analytics: io.grimoire.app.data.analytics.Analytics,
    private val syncRunner: io.grimoire.app.data.sync.SyncRunner,
    private val resets: io.grimoire.app.data.reading.ContinueResets,
) : ViewModel() {

    /** Resources in the in-app UI language, for error text surfaced to the screen. */
    private val localizedContext = AppLocale.wrap(context)

    internal val bulkCompletion = BulkReadingCompletion(viewModelScope, novelCompletion)

    /** Mirrors the library preference that decides whether locked chapters count toward totals. */
    val includeLockedInTotals: StateFlow<Boolean> =
        libraryPreferences.includeLockedInTotals.stateIn(viewModelScope)

    private val navPkg: String = checkNotNull(savedStateHandle["pkg"])

    /**
     * Package of the novel's source, handed to every page opened from here. Blank only while the
     * source is missing: installing it from this page gives the reader a source too.
     */
    val pkg: String get() = loaded?.info?.packageName ?: navPkg

    /**
     * The novel's stored key (`novels.url`). Not necessarily [novel]`.url`: that is
     * whatever the source's getNovelDetails returned, which may be canonicalised.
     */
    val novelUrl: String = checkNotNull(savedStateHandle["url"])

    /**
     * When this screen was opened as a migration target, the database id of the
     * novel whose read progress will be moved here; -1 otherwise.
     */
    val migrateFromId: Long = savedStateHandle.get<Long>("migrateFrom") ?: -1L
    val isMigrationTarget: Boolean get() = migrateFromId > 0L

    /** A locally-imported book: fully stored in the DB, no backing extension. */
    val isLocal: Boolean = navPkg == LOCAL_PKG

    /**
     * Source id passed by the caller as a fallback identity — used when the novel's
     * extension is uninstalled so its [navPkg] is empty/unresolvable. 0 = not supplied.
     */
    private val navSourceId: Long = savedStateHandle.get<Long>("sourceId") ?: 0L

    /**
     * Canonical id this novel is keyed by — [LOCAL_SOURCE_ID] for a local book, the
     * caller-supplied [navSourceId] when present (uninstalled source), otherwise
     * derived from [navPkg].
     */
    private val canonicalSourceId: Long
        get() = when {
            isLocal -> LOCAL_SOURCE_ID
            navSourceId > 0L -> navSourceId
            else -> sourceIdFor(navPkg)
        }

    private val loaded
        get() = extensionManager.extensions.value.serving(navPkg, navSourceId)
    private val source get() = loaded?.source

    val sourceName: String get() = loaded?.info?.label ?: ""

    /** This source delivers a whole-book EPUB rather than scraped chapters. */
    val isEpubSource: Boolean get() = source is EpubSource

    private val _bookDownload = MutableStateFlow<BookDownloadState>(BookDownloadState.Idle)
    val bookDownload: StateFlow<BookDownloadState> = _bookDownload.asStateFlow()

    /**
     * True when the backing extension isn't installed but the novel is in our DB.
     * The detail page still opens (cached metadata + downloaded chapters); source-
     * dependent actions (refresh, WebView, downloading new chapters) are disabled.
     */
    private val _sourceMissing = MutableStateFlow(false)
    val sourceMissing: StateFlow<Boolean> = _sourceMissing.asStateFlow()

    /**
     * Human-readable name of the uninstalled source, recovered by matching this
     * novel's source id against the extension repo index (which still lists
     * uninstalled sources). Null while installed or when the source is unknown to
     * any configured repo.
     */
    val missingSourceName: StateFlow<String?> = combine(
        _sourceMissing,
        extensionRepository.items,
    ) { missing, items ->
        if (!missing) null
        else items.firstOrNull { sourceIdFor(it.packageName) == canonicalSourceId }?.name
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Available repo entry matching this novel's missing source, for 1-tap inline install. */
    val missingSourceAvailable: StateFlow<ExtensionItem.Available?> = combine(
        _sourceMissing,
        extensionRepository.items,
    ) { missing, items ->
        if (!missing) null
        else items.filterIsInstance<ExtensionItem.Available>()
            .firstOrNull { sourceIdFor(it.packageName) == canonicalSourceId }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val missingSourceInstallState: StateFlow<InstallState?> = combine(
        missingSourceAvailable,
        installCoordinator.installStates,
    ) { item, states ->
        item?.let { states[it.packageName] }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)


    fun installMissingSource() {
        missingSourceAvailable.value?.let { installCoordinator.install(it.remote) }
    }

    /**
     * Diff produced by the most recent user-triggered [refresh]; the screen shows it as
     * a snackbar, then acknowledges it. Only chapters covered by the novel's notification
     * toggles are included — with both toggles off no summary is emitted.
     */
    private val _refreshSummary = MutableStateFlow<RefreshSummary?>(null)
    val refreshSummary: StateFlow<RefreshSummary?> = _refreshSummary.asStateFlow()

    val novelWebUrl: String get() = absoluteWebUrl(_novel.value.url)

    /** Resolve a (possibly source-relative) chapter/novel url to an absolute web url. */
    fun absoluteWebUrl(url: String): String {
        if (url.startsWith("http")) return url
        val baseUrl = loaded?.source?.javaClass?.getAnnotation(SourceInfo::class.java)?.baseUrl ?: return url
        return "$baseUrl$url"
    }

    /** The source-provided novel (pre-override). Internal flows below apply overrides. */
    private val _novel = MutableStateFlow(Novel(url = novelUrl, title = "", language = Language.UNKNOWN))

    /** Source values, exposed so the edit sheet can diff overrides against them. */
    val sourceNovel: StateFlow<Novel> = _novel.asStateFlow()

    /** User overrides for this novel's cover + metadata (#151 / #152). */
    private val _overrides = MutableStateFlow(NovelOverrides())
    val overrides: StateFlow<NovelOverrides> = _overrides.asStateFlow()

    /** Effective novel shown in the UI: per-field overrides applied over the source values. */
    val novel: StateFlow<Novel> = combine(_novel, _overrides) { src, ov -> ov.applyTo(src) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), _novel.value)

    /**
     * What to render for the cover: a local custom file > a custom url > the source
     * thumbnail. A [java.io.File] is used for the local path so Coil loads it directly.
     */
    val coverModel: StateFlow<Any?> = combine(_novel, _overrides) { src, ov ->
        ov.coverPath?.let { File(it) } ?: ov.coverUrl ?: src.thumbnailUrl
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _liveNovelId = MutableStateFlow(-1L)

    /** Database id of the saved novel, or <= 0 before it has been persisted. */
    val novelId: StateFlow<Long> = _liveNovelId.asStateFlow()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal val heldLinks = _liveNovelId.flatMapLatest { id ->
        if (id <= 0) flowOf(emptySet<String>())
        else database.chapterProtectionDao().restrictedLinks(id).map { it.toSet() }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(0, 0), emptySet())

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal val reviewCopies = _liveNovelId.flatMapLatest { id ->
        if (id <= 0) flowOf(emptyList()) else access.watch(setOf(id)).flatMapLatest { visible ->
            if (!visible) flowOf(emptyList()) else database.chapterProtectionDao().reviewCopies(id).map { holds ->
                withContext(Dispatchers.Default) { holds.map { it.review() } }
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(0, 0), emptyList())

    internal suspend fun openCopy(book: Long, id: Long): List<String> = withContext(Dispatchers.IO) {
        val stored = database.withTransaction {
            val current = novelDao.catalogBook(book) ?: return@withTransaction null
            if (book != novelId.value || current.locked(isUnlocked.value)) return@withTransaction null
            val copies = database.chapterProtectionDao()
            copies.copy(book, id)?.bodyId?.let { copies.readBody(book, it) }
        } ?: return@withContext emptyList()
        try {
            decodeChapterContent(stored).map { it.readableText() }.filter { it.isNotBlank() }
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
    }

    internal fun deleteCopies(book: Long, id: Long?) {
        if (book == novelId.value) downloadManager.deleteReviewCopies(book, id)
    }

    private val _chaptersRead = MutableStateFlow(false)

    /** False while [chapters] is empty only because the saved list has not been read yet. */
    val chaptersRead: StateFlow<Boolean> = _chaptersRead.asStateFlow()

    @OptIn(FlowPreview::class)
    val chapters: StateFlow<List<ChapterEntity>> = _liveNovelId
        .flatMapLatest { id -> if (id > 0L) chapterDao.getChapters(id) else flowOf(null) }
        .debounce(50)
        .onEach { if (it != null) _chaptersRead.value = true }
        .map { it.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val latestReadingHistory: StateFlow<ReadingHistoryEntity?> = _liveNovelId
        .flatMapLatest { id -> if (id > 0L) readingHistoryDao.latestForNovel(id) else flowOf(null) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    // A new list can supply the missing owner of a Resume, or reveal a shared link.
    // A pull may change only the unread stamp. Recheck even if the place looks unchanged.
    private val resolvedResume: StateFlow<ResolvedResume?> = combine(
        chapters,
        latestReadingHistory,
        syncRunner.synced.onStart { emit(Unit) },
        heldLinks,
        resets.changes,
    ) { list, history, _, _, _ ->
        val target = syncRunner.resumeTargetFor(canonicalSourceId, novelUrl)
        resolveResume(
            sourceId = canonicalSourceId,
            novelUrl = novelUrl,
            chapters = list,
            latestHistoryChapterUrl = history?.chapterUrl,
            latestHistoryOpenedAt = history?.openedAt, latestHistoryChapterId = history?.chapterId,
            syncedResume = target?.resume,
            preferSyncedResume = target?.preferOverHistory == true,
            fallbackSyncedChapterUrl = target?.fallbackChapterUrl,
            fallbackSyncedOpenedAt = target?.fallbackOpenedAt,
            timing = resets.times(canonicalSourceId, novelUrl, list),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Chapter opened by the Continue FAB, honoring synced/local resume state. */
    val continueChapter: StateFlow<ChapterEntity?> = combine(
        chapters,
        resolvedResume,
    ) { list, resume ->
        selectContinueChapter(list, resume)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** True when the primary FAB should show "Continue" instead of "Start". */
    val showContinueLabel: StateFlow<Boolean> = combine(
        chapters,
        resolvedResume,
    ) { list, resume ->
        shouldShowContinueLabel(list, resume)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /** True once the chapter list contains at least one account-locked chapter. */
    val hasLockedChapters: StateFlow<Boolean> = chapters
        .map { list -> list.any { it.locked } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /** Sign-in state for the backing source, used to decide whether to nudge the user. */
    private val _loginState = MutableStateFlow(LoginState.UNKNOWN)
    val loginState: StateFlow<LoginState> = _loginState.asStateFlow()

    private val _isLoadingNovel = MutableStateFlow(true)
    val isLoadingNovel: StateFlow<Boolean> = _isLoadingNovel.asStateFlow()

    private val _isLoadingChapters = MutableStateFlow(false)
    val isLoadingChapters: StateFlow<Boolean> = _isLoadingChapters.asStateFlow()

    private val _novelError = MutableStateFlow<String?>(null)
    val novelError: StateFlow<String?> = _novelError.asStateFlow()

    /** True when [novelError] is about the missing extension, so trying again can't help. */
    private val _novelErrorNeedsSource = MutableStateFlow(false)
    val novelErrorNeedsSource: StateFlow<Boolean> = _novelErrorNeedsSource.asStateFlow()

    private val _refreshFailures = Channel<String>(Channel.CONFLATED)
    /** Why a refresh the reader asked for brought no chapters. */
    val refreshFailures = _refreshFailures.receiveAsFlow()

    private val _chaptersError = MutableStateFlow<String?>(null)
    val chaptersError: StateFlow<String?> = _chaptersError.asStateFlow()

    /** [chaptersError] is about a list the source sent and that was not taken, not about a failed load. */
    private val _listRefused = MutableStateFlow(false)
    val listRefused: StateFlow<Boolean> = _listRefused.asStateFlow()

    /** What the account knows of this book's chapters, shown while there is no list of them here. */
    internal val accountChapters: StateFlow<List<KnownChapter>> =
        combine(sourceMissing, syncRunner.synced.onStart { emit(Unit) }) { missing, _ ->
            if (missing) syncRunner.knownChapters(canonicalSourceId, novelUrl) else emptyList()
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * True when the most recent details/chapters fetch hit a Cloudflare
     * challenge the silent interceptor couldn't solve. Surfaced separately
     * from the error strings so the UI shows the "solve in WebView" CTA, and
     * so returning from the WebView can auto-retry.
     */
    private val _cloudflareBlocked = MutableStateFlow(false)
    val cloudflareBlocked: StateFlow<Boolean> = _cloudflareBlocked.asStateFlow()

    private val _book = MutableStateFlow<CatalogBook?>(null)
    val book = _book.asStateFlow()
    // Retrying a public lookup is safe before it has returned a row. Changes to
    // saved data still need a known, accessible book.
    internal val canAccess: Boolean get() = book.value?.locked(isUnlocked.value) != true
    internal val canUseSavedBook: Boolean get() = book.value?.locked(isUnlocked.value) == false

    private val _notifyOnNewChapters = MutableStateFlow(false)
    val notifyOnNewChapters: StateFlow<Boolean> = _notifyOnNewChapters.asStateFlow()

    private val _notifyOnNewLockedChapters = MutableStateFlow(false)
    val notifyOnNewLockedChapters: StateFlow<Boolean> = _notifyOnNewLockedChapters.asStateFlow()

    private val _autoDownloadNewChapters = MutableStateFlow(false)
    val autoDownloadNewChapters: StateFlow<Boolean> = _autoDownloadNewChapters.asStateFlow()

    /** The user's own 1–10 rating for this novel; null when unrated. */
    private val _userRating = MutableStateFlow<Int?>(null)
    val userRating: StateFlow<Int?> = _userRating.asStateFlow()

    // A fresh catalog visit while locked can show the public entry. After unlock,
    // keep guarding removed hidden books, but let cleanup prune public browse rows.
    private val sessionBook = savedStateHandle.getStateFlow("sessionBook", 0L)

    internal val pageVisible = access.watchPage(viewModelScope, sessionBook, migrateFromId)

    /** Title of the novel being migrated from, shown in the migration prompt. */
    private val _migrateFromTitle = MutableStateFlow("")
    val migrateFromTitle: StateFlow<String> = _migrateFromTitle.asStateFlow()

    private val _migrationState = MutableStateFlow<MigrationState>(MigrationState.Idle)
    val migrationState: StateFlow<MigrationState> = _migrationState.asStateFlow()

    private val _chapterPage = MutableStateFlow(0)
    val chapterPage: StateFlow<Int> = _chapterPage.asStateFlow()

    /** Declared page count while chapters load, or null when the source doesn't say. */
    private val _chapterPageTotal = MutableStateFlow<Int?>(null)
    val chapterPageTotal: StateFlow<Int?> = _chapterPageTotal.asStateFlow()

    private val _chapterSort = MutableStateFlow(ChapterSort.NUMBER_ASC)
    val chapterSort: StateFlow<ChapterSort> = _chapterSort.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    fun setSearchQuery(value: String) {
        _searchQuery.value = value
    }

    /**
     * Sorted + search-filtered chapters fed to the screen. Single source of truth so the
     * pager, the FAB, and the fast scroller always agree about what the list will render.
     */
    @OptIn(FlowPreview::class)
    val displayedChapters: StateFlow<List<ChapterEntity>> = combine(
        chapters,
        _chapterSort,
        _searchQuery.debounce(120L),
    ) { list, sort, query ->
        projectChapters(list, sort, query)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val allCategories: StateFlow<List<CategoryEntity>> = categoryDao.getAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val categories: StateFlow<List<CategoryEntity>> =
        combine(allCategories, authManager.isUnlocked) { list, unlocked ->
            if (unlocked) list else list.filter { !it.isHidden }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val isUnlocked: StateFlow<Boolean> = authManager.isUnlocked

    val biometricEnabled: StateFlow<Boolean> = authManager.biometricEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /** True when an unlock prompt would be useful: locked, a PIN is set, and at least one category is hidden. */
    val canUnlockHidden: StateFlow<Boolean> = combine(
        authManager.isUnlocked,
        authManager.hasPin,
        allCategories,
    ) { unlocked, hasPin, all -> !unlocked && hasPin && all.any { it.isHidden } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    suspend fun verifyAndUnlock(pin: String): Boolean {
        val ok = authManager.verifyPin(pin)
        if (ok) authManager.unlock()
        return ok
    }

    fun unlockFromBiometric() = authManager.unlock()

    private val _nuState = MutableStateFlow<NuInfoState>(NuInfoState.Idle)
    val nuState: StateFlow<NuInfoState> = _nuState.asStateFlow()

    /** Null until a search has finished, so the picker can tell "no results" from "not searched". */
    private val _nuSearchResults = MutableStateFlow<List<NuSearchResult>?>(null)
    val nuSearchResults: StateFlow<List<NuSearchResult>?> = _nuSearchResults.asStateFlow()

    private val _nuSearching = MutableStateFlow(false)
    val nuSearching: StateFlow<Boolean> = _nuSearching.asStateFlow()

    private var cachedNovelId: Long = -1L
    /** The source did not give the book's details, so a retry asks for them again. */
    private var detailsFailed = false
    private var loadJob: Job? = null
    private var nuJob: Job? = null
    private var nuSearchJob: Job? = null
    private var loginCheckJob: Job? = null

    init {
        viewModelScope.launch {
            combine(book, isUnlocked) { row, open -> row?.takeIf { open } }.collect { row ->
                if (row != null) {
                    savedStateHandle["sessionBook"] = if (row.novel.favorite || row.hidden) row.novel.id else 0L
                }
            }
        }
        // What was read on another device shows here once it arrives. Of local books, only
        // one keyed by its file's hash is synced.
        if (!isLocal || LocalBooks.parse(novelUrl) != null) syncRunner.refresh()
        if (isMigrationTarget) viewModelScope.launch {
            _migrateFromTitle.value = novelDao.getById(migrateFromId)?.title.orEmpty()
        }
        loadJob = viewModelScope.launch {
            if (isLocal) {
                loadLocalNovel()
            } else {
                // Wait for the initial scan so a source that's simply still loading
                // isn't mistaken for one that's uninstalled.
                extensionManager.awaitReady()
                if (source != null) {
                    refreshLoginState()
                    loadNovel(forceRefresh = false)
                } else {
                    // Extension uninstalled — open the novel read-only from the DB.
                    loadCachedNovel()
                }
            }
        }
        viewModelScope.launch {
            _liveNovelId.flatMapLatest { id -> if (id > 0L) novelDao.observeCatalogBook(id) else flowOf(null) }
                // A book's download brings its cover and description while the page is open.
                .collect { row -> if (row != null) show(row, details = isLocal || isEpubSource || source == null) }
        }
        // If the user installs the missing extension inline, clear the missing state and reload.
        viewModelScope.launch {
            extensionManager.extensions.collect {
                if (source == null || !(_sourceMissing.value || _novelErrorNeedsSource.value)) return@collect
                _sourceMissing.value = false
                _novelErrorNeedsSource.value = false
                _novelError.value = null
                _chaptersError.value = null
                loadJob?.cancel()
                loadJob = launch {
                    refreshLoginState()
                    loadNovel(forceRefresh = false)
                }
            }
        }
        viewModelScope.launch {
            when {
                !novelUpdatesRepository.isEnabled() ->
                    _nuState.value = NuInfoState.Disabled
                // Previously resolved/linked: restore it without re-prompting.
                novelUpdatesRepository.hasStoredLink(pkg, novelUrl) -> {
                    _nuState.value = NuInfoState.NotLoaded
                    combine(book, isUnlocked) { row, open -> row?.locked(open) == false }.first { it }
                    val title = novel.filter { it.title.isNotBlank() }.take(1).first().title
                    loadNovelUpdates(title)
                }
                // Otherwise just offer the button (no network until tapped).
                else -> _nuState.value = NuInfoState.NotLoaded
            }
        }
        // A successful WebView login signals back via this saved-state key;
        // re-fetch so newly-unlocked chapters and the banner update together.
        viewModelScope.launch {
            savedStateHandle.getStateFlow(SOURCE_LOGIN_RESULT_KEY, false).collect { done ->
                if (done) {
                    savedStateHandle[SOURCE_LOGIN_RESULT_KEY] = false
                    // Backup to the screen's ON_RESUME re-check; the saved-state
                    // result is easy to miss, so this isn't the primary trigger.
                    recheckLoginState()
                }
            }
        }
    }

    private fun loadNovelUpdates(title: String) {
        nuJob?.cancel()
        nuJob = viewModelScope.launch {
            _nuState.value = NuInfoState.Loading
            _nuState.value = novelUpdatesRepository.infoFor(pkg, novelUrl, title)
        }
    }

    /** Triggered by the user tapping the "Load from NovelUpdates" button. */
    fun loadNovelUpdates() = retryNovelUpdates()

    fun retryNovelUpdates() {
        val title = _novel.value.title
        if (title.isNotBlank()) loadNovelUpdates(title)
    }

    fun linkNovelUpdates(slug: String) {
        nuJob?.cancel()
        nuJob = viewModelScope.launch {
            _nuState.value = NuInfoState.Loading
            _nuState.value = novelUpdatesRepository.link(pkg, novelUrl, slug)
        }
    }

    /** Fills the series picker as it opens: with the matches already found, else by searching [query]. */
    fun openNuPicker(query: String) {
        val state = _nuState.value
        nuSearchJob?.cancel()
        _nuSearching.value = false
        _nuSearchResults.value = (state as? NuInfoState.Ambiguous)?.candidates
        if (state !is NuInfoState.Ambiguous) searchNovelUpdates(query)
    }

    fun searchNovelUpdates(query: String) {
        if (query.isBlank()) return
        nuSearchJob?.cancel()
        nuSearchJob = viewModelScope.launch {
            _nuSearching.value = true
            _nuSearchResults.value = null
            _nuSearchResults.value = novelUpdatesRepository.search(query)
            _nuSearching.value = false
        }
    }

    /**
     * Load a novel whose source extension is no longer installed, from the DB only.
     * Metadata + downloaded chapters remain readable; the screen disables the
     * source-dependent actions and flags the source as missing.
     */
    private suspend fun loadCachedNovel() {
        val book = access.cachedBook(canonicalSourceId, novelUrl) ?: run {
            failWithoutSource()
            _isLoadingNovel.value = false
            return
        }
        _sourceMissing.value = true
        cachedNovelId = book.novel.id
        _liveNovelId.value = cachedNovelId
        show(book, details = true)
        _isLoadingNovel.value = false
        _isLoadingChapters.value = false
    }

    private fun failWithoutSource() {
        _novelErrorNeedsSource.value = true
        _novelError.value = localizedContext.getString(R.string.novel_source_missing_error)
    }

    private suspend fun loadLocalNovel() {
        val book = access.cachedBook(LOCAL_SOURCE_ID, novelUrl) ?: run {
            _novelError.value = localizedContext.getString(R.string.error_imported_book_not_found)
            _isLoadingNovel.value = false
            return
        }
        cachedNovelId = book.novel.id
        _liveNovelId.value = cachedNovelId
        show(book, details = true)
        _isLoadingNovel.value = false
        _isLoadingChapters.value = false
    }

    fun refresh() {
        if (isLocal || !canAccess) return
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            loadNovel(forceRefresh = true)
            _chaptersError.value?.takeUnless { _listRefused.value || _cloudflareBlocked.value }
                ?.let { _refreshFailures.trySend(it) }
            refreshLoginState()
        }
    }

    private fun showRefreshSummary(news: List<NewChapter>) {
        val notifiable = filterNotifiableChapters(
            news.map { it.row },
            notifyOnNewChapters = _notifyOnNewChapters.value,
            notifyOnNewLockedChapters = _notifyOnNewLockedChapters.value,
        )
        if (notifiable.isNotEmpty()) {
            _refreshSummary.value = RefreshSummary(
                count = notifiable.size,
                firstChapterId = notifiable.minBy { it.chapterNumber }.id,
            )
        }
    }

    fun acknowledgeRefreshSummary() {
        _refreshSummary.value = null
    }

    /**
     * Refreshes the source's sign-in state.
     *
     * A source confirms its session over the network, and right after the login
     * WebView returns the server often doesn't report the session as live on the
     * very first check. When [retry] is set we poll with backoff for a few
     * seconds so a freshly-completed login is picked up and the locked-chapter
     * banner clears without having to leave and reopen the page. The first miss
     * still surfaces SIGNED_OUT immediately so the banner never sticks on
     * "Checking…"; later attempts can upgrade it to SIGNED_IN.
     */
    /** Whether this source signs in through a WebView (locked-chapter access). */
    val supportsWebViewLogin: Boolean get() = source is WebViewLoginSource

    /**
     * Whether opening this source's settings would show anything (configurable
     * prefs, multi-language picker, WebView login, or mirror hosts). Mirrors
     * ExtensionsScreen.hasSettings so we never offer a menu item that leads to an
     * empty page. Always false for the local book pseudo-source.
     */
    val hasSourceSettings: Boolean
        get() = !isLocal && source.let {
            it is ConfigurableSource ||
                it is MultiLanguageSource ||
                it is WebViewLoginSource ||
                it is MultiHostSource
        }

    /**
     * Re-checks sign-in, polling with backoff so a just-completed login is
     * picked up. Called from the screen's ON_RESUME: returning from the login
     * WebView reliably fires a resume, whereas the nav saved-state result is
     * easy to miss (see SourceSettingsScreen for the same approach).
     */
    fun recheckLoginState() = refreshLoginState(retry = true)

    private fun refreshLoginState(retry: Boolean = false) {
        val src = source
        if (src !is WebViewLoginSource) {
            _loginState.value = LoginState.NOT_SUPPORTED
            return
        }
        loginCheckJob?.cancel()
        loginCheckJob = viewModelScope.launch {
            val waits = if (retry) {
                longArrayOf(0, 300, 500, 800, 1200, 1800, 2500)
            } else {
                longArrayOf(0)
            }
            for ((i, wait) in waits.withIndex()) {
                if (wait > 0) delay(wait)
                val signedIn = withContext(Dispatchers.IO) {
                    runCatching { src.isLoggedIn() }.getOrDefault(false)
                }
                if (signedIn) {
                    // Only a genuine signed-out -> signed-in flip means the user
                    // just logged in; reload so newly-unlocked chapters appear.
                    // UNKNOWN -> SIGNED_IN is the normal initial load and must not
                    // force a network refresh on every open.
                    val justLoggedIn = _loginState.value == LoginState.SIGNED_OUT
                    _loginState.value = LoginState.SIGNED_IN
                    if (justLoggedIn) refresh()
                    return@launch
                }
                if (i == 0) _loginState.value = LoginState.SIGNED_OUT
            }
        }
    }

    // --- Cover & metadata overrides (#151 / #152) ---

    /** Persist edited metadata fields. A null field clears that override (source reappears). */
    fun saveMetadataOverrides(o: NovelOverrides) {
        if (!canUseSavedBook) return
        val id = cachedNovelId
        if (id <= 0L) return
        viewModelScope.launch {
            novelDao.updateMetadataOverrides(
                id = id,
                title = o.title,
                author = o.author,
                description = o.description,
                status = o.status?.ordinal,
                genres = o.genres?.joinToString(","),
            )
            _overrides.update {
                it.copy(
                    title = o.title,
                    author = o.author,
                    description = o.description,
                    status = o.status,
                    genres = o.genres,
                )
            }
        }
    }

    /** Replace the cover with a picked local image. Wins over a custom url and the source. */
    fun setCustomCoverFromUri(uri: Uri) {
        if (!canUseSavedBook) return
        val id = cachedNovelId
        if (id <= 0L) return
        viewModelScope.launch {
            val path = runCatching { coverStore.saveFromUri(id, uri) }.getOrNull() ?: return@launch
            novelDao.updateCustomCover(id, path, null)
            _overrides.update { it.copy(coverPath = path, coverUrl = null) }
        }
    }

    /** Replace the cover with an image url. */
    fun setCustomCoverUrl(url: String) {
        if (!canUseSavedBook) return
        val id = cachedNovelId
        val trimmed = url.trim()
        if (id <= 0L || trimmed.isBlank()) return
        viewModelScope.launch {
            coverStore.delete(id)
            novelDao.updateCustomCover(id, null, trimmed)
            _overrides.update { it.copy(coverPath = null, coverUrl = trimmed) }
        }
    }

    /** Clear both cover overrides; the source thumbnail reappears. */
    fun resetCustomCover() {
        if (!canUseSavedBook) return
        val id = cachedNovelId
        if (id <= 0L) return
        viewModelScope.launch {
            coverStore.delete(id)
            novelDao.updateCustomCover(id, null, null)
            _overrides.update { it.copy(coverPath = null, coverUrl = null) }
        }
    }

    fun retryNovel() {
        if (isLocal) return
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val src = source ?: run {
                failWithoutSource()
                return@launch
            }
            fetchFromNetwork(src, userAsked = true)
        }
    }

    private var pendingDetails: Novel? = null

    fun retryChapters() {
        if (detailsFailed) return retryNovel()
        if (isLocal || !canUseSavedBook) return
        val src = source ?: return
        val novel = pendingDetails ?: _novel.value.takeIf { it.initialized } ?: return
        loadJob?.cancel()
        loadJob = viewModelScope.launch { fetchChapters(src, novel, userAsked = true) }
    }

    /** Re-run whichever fetch the Cloudflare block interrupted (details, else chapters). */
    fun retryAfterCloudflare() {
        if (!_cloudflareBlocked.value) return
        if (_novelError.value != null) retryNovel() else retryChapters()
    }

    /** Shows the stored [row]. What a source delivers replaces its details while the page is open. */
    private fun show(book: CatalogBook, details: Boolean) {
        val row = book.novel
        _book.value = book
        if (details) _novel.value = row.toNovel()
        _overrides.value = row.toOverrides()
        _notifyOnNewChapters.value = row.notifyOnNewChapters
        _notifyOnNewLockedChapters.value = row.notifyOnNewLockedChapters
        _autoDownloadNewChapters.value = row.autoDownloadNewChapters
        _userRating.value = row.userRating
        _chapterSort.value = ChapterSort.entries.getOrElse(row.chapterSortOrder) { ChapterSort.NUMBER_ASC }
    }

    private suspend fun loadNovel(forceRefresh: Boolean) {
        val viewing = incognitoManager.period.value
        val src = source ?: run {
            failWithoutSource()
            _isLoadingNovel.value = false
            return
        }

        if (!forceRefresh) {
            val book = access.cachedBook(canonicalSourceId, novelUrl)
            val existing = book?.novel
            if (book != null && existing != null && (existing.lastUpdated > 0L || book.hidden || src is EpubSource && existing.favorite)) {
                val age = System.currentTimeMillis() - existing.lastUpdated
                val fresh = existing.favorite || age < BROWSE_TTL_MS
                if (fresh) {
                    // Re-opening a cached novel extends its prune grace window.
                    if (!existing.favorite && viewing.canRecordIn(incognitoManager.period.value)) {
                        novelDao.touchAccessed(existing.id, System.currentTimeMillis())
                        recordBrowseHistory(existing.id, existing.url, existing.title, existing.thumbnailUrl)
                    }
                    cachedNovelId = existing.id
                    _liveNovelId.value = existing.id
                    show(book, details = true)
                    _isLoadingNovel.value = false
                    loadChaptersFromDb(existing.id, src, existing.toNovel())
                    return
                }
            }
        }

        // A book that is here already, say one sync brought, shows at once and whatever the source says.
        access.cachedBook(canonicalSourceId, novelUrl)?.takeIf { it.novel.title.isNotBlank() }?.let { book ->
            cachedNovelId = book.novel.id
            _liveNovelId.value = cachedNovelId
            show(book, details = true)
            _isLoadingNovel.value = false
        }
        fetchFromNetwork(src, userAsked = forceRefresh)
    }

    private suspend fun loadChaptersFromDb(novelId: Long, src: Source, novel: Novel) {
        _liveNovelId.value = novelId
        _isLoadingChapters.value = true
        _chaptersError.value = null
        val cached = chapterDao.getChaptersOnce(novelId)
        if (cached.isNotEmpty()) {
            // Wait for the debounced StateFlow to actually emit before hiding skeleton,
            // so there's no flash of empty chapter list.
            chapters.first { it.isNotEmpty() }
            _isLoadingChapters.value = false
        } else if (src is EpubSource) {
            _isLoadingChapters.value = false
        } else {
            if (!canUseSavedBook) {
                // A synced favorite can arrive before its first chapter list.
                _isLoadingChapters.value = false
                if (!awaitChapterAccess(novelId, book, isUnlocked)) return
                if (chapterDao.getChaptersOnce(novelId).isNotEmpty()) return
            }
            if (canUseSavedBook) fetchChapters(src, novel, userAsked = false)
        }
    }

    private suspend fun fetchFromNetwork(src: Source, userAsked: Boolean) =
        chapterLists.requests.fetch(canonicalSourceId, novelUrl) { request ->
            fetchFromNetwork(request, src, userAsked)
        }

    private suspend fun fetchFromNetwork(request: ChapterRequests.Request, src: Source, userAsked: Boolean) {
        val viewing = incognitoManager.period.value
        _isLoadingNovel.value = true
        _novelError.value = null
        _novelErrorNeedsSource.value = false
        _cloudflareBlocked.value = false
        _chaptersError.value = null
        detailsFailed = false

        val full = runCatching {
            val novel = src.getNovelDetails(Novel(url = novelUrl, title = "", language = Language.UNKNOWN))
            val key = NovelKey(canonicalSourceId, novelUrl)
            val saved = request.ifCurrent {
                access.cache(key) { existing ->
                    val shown = if (src is EpubSource) novel else novel.awaitingChapters(existing)
                    shown.catalogEntry(key, existing, viewing.accessTime(incognitoManager.period.value, existing?.lastAccessedAt))
                }
            }
            val current = saved ?: access.cachedBook(canonicalSourceId, novelUrl)
            if (current != null) {
                cachedNovelId = current.novel.id
                _liveNovelId.value = cachedNovelId
                show(current, details = true)
            }
            if (saved == null || !canUseSavedBook) return@runCatching null
            pendingDetails = novel.takeUnless { src is EpubSource }
            if (!saved.novel.favorite && viewing.canRecordIn(incognitoManager.period.value)) {
                recordBrowseHistory(cachedNovelId, novel.url, novel.title, novel.thumbnailUrl)
            }
            novel
        }.onFailure { e ->
            if (e is CancellationException) throw e
            if (e.storageFull()) downloadManager.pauseForSpace()
            if (e is CloudflareException) _cloudflareBlocked.value = true
            Log.w(TAG, "Loading novel failed", e)
            val hasList = hasChapterList()
            if (failsAboveBook(!_book.value?.novel?.title.isNullOrBlank(), e is CloudflareException, hasList)) {
                _novelError.value = localizedContext.loadErrorMessage(e)
            } else {
                detailsFailed = true
                _listRefused.value = false
                _chaptersError.value =
                    if (hasList) localizedContext.listLoadErrorMessage(e) else localizedContext.chaptersErrorMessage(e)
            }
        }.getOrNull()

        _isLoadingNovel.value = false
        // EPUB sources have no scraped chapter list; chapters appear after the
        // user downloads the book (see downloadBook()).
        if (full != null && src !is EpubSource) fetchChapters(request, src, full, userAsked)
    }

    private suspend fun hasChapterList() = cachedNovelId > 0L && chapterDao.getChaptersOnce(cachedNovelId).isNotEmpty()

    private suspend fun fetchChapters(src: Source, novel: Novel, userAsked: Boolean) =
        chapterLists.requests.fetch(canonicalSourceId, novelUrl) { request ->
            fetchChapters(request, src, novel, userAsked)
        }

    private suspend fun fetchChapters(request: ChapterRequests.Request, src: Source, novel: Novel, userAsked: Boolean) {
        _isLoadingChapters.value = true
        _chaptersError.value = null
        _cloudflareBlocked.value = false
        _chapterPage.value = 0
        _chapterPageTotal.value = null

        runCatching {
            val list = fetchAllChapters(
                src, novel,
                onPageProgress = { page, total ->
                    _chapterPage.value = page
                    _chapterPageTotal.value = total
                },
            )
            if (cachedNovelId > 0L && canUseSavedBook) {
                var queued = false
                val result = chapterLists.refresh(
                    request, cachedNovelId, pkg, list, userAsked, novel.status, allowHidden = isUnlocked::value,
                ) { news ->
                    updateIssueDao.clearForNovel(cachedNovelId)
                    if (userAsked && news.size in 1..MAX_LOGGED_NEW_CHAPTERS &&
                        novelDao.getById(cachedNovelId)?.autoDownloadNewChapters == true
                    ) queued = downloadManager.queueAutomatically(news.map { it.row })
                }
                when (result) {
                    is ChapterRefresh.Applied -> {
                        _novel.value = novel
                        pendingDetails = null
                        if (queued) downloadManager.wakeAutomaticDownloads(queued)
                        if (userAsked) showRefreshSummary(result.new)
                    }
                    is ChapterRefresh.Refused -> {
                        _listRefused.value = true
                        _chaptersError.value = localizedContext.getString(updateProblemFor(result.issue).text)
                        // Updates only watches the library, so a novel outside it has nothing to report.
                        if (book.value?.novel?.favorite == true) {
                            updateIssueDao.setIssue(
                                UpdateIssueEntity(
                                    novelId = cachedNovelId,
                                    sourcePackage = pkg,
                                    novelUrl = novelUrl,
                                    novelTitle = novel.title,
                                    severity = UpdateIssueSeverity.WARNING.ordinal,
                                    message = result.issue,
                                    occurredAt = System.currentTimeMillis(),
                                ),
                            )
                        }
                    }
                    // Being read, and nobody asked for the list: the next refresh brings it.
                    ChapterRefresh.Busy, ChapterRefresh.Superseded -> Unit
                }
            }
        }.onFailure { e ->
            if (e is CancellationException) throw e
            if (e is CloudflareException) _cloudflareBlocked.value = true
            if (e.storageFull()) downloadManager.pauseForSpace()
            Log.w(TAG, "Loading chapters failed", e)
            _listRefused.value = false
            _chaptersError.value =
                if (hasChapterList()) localizedContext.listLoadErrorMessage(e) else localizedContext.chaptersErrorMessage(e)
        }

        _isLoadingChapters.value = false
        _chapterPage.value = 0
        _chapterPageTotal.value = null
    }

    fun markAllRead(read: Boolean) {
        if (cachedNovelId <= 0L) return
        bulkCompletion.markNovel(NovelKey(canonicalSourceId, novelUrl), read)
    }

    fun markChaptersRead(ids: List<Long>, read: Boolean) {
        val novelId = cachedNovelId
        if (novelId <= 0L || ids.isEmpty()) return
        bulkCompletion.markChapters(ids.toList(), read, novelId = novelId, chunkSize = 999)
    }

    fun setCategory(categoryId: Long?) {
        if (cachedNovelId > 0L) viewModelScope.launch {
            access.move(setOf(cachedNovelId), categoryId)
        }
    }

    fun createCategoryAndMove(name: String) {
        if (cachedNovelId > 0L) viewModelScope.launch {
            access.createCategoryAndMove(setOf(cachedNovelId), name)
        }
    }

    fun downloadChapter(chapter: ChapterEntity) = downloadManager.enqueue(listOf(chapter))
    fun downloadAll() = downloadManager.enqueue(chapters.value.filter { !it.locked })
    fun downloadUnread() = downloadManager.enqueue(chapters.value.filter { !it.read && !it.locked })

    /** Queue the next [count] unread, undownloaded chapters in reading order. */
    fun downloadNext(count: Int) = downloadManager.enqueue(
        chapters.value
            .filter {
                !it.locked && !it.read &&
                    (it.downloadStatus == ChapterDownloadStatus.NONE.ordinal ||
                        it.downloadStatus == ChapterDownloadStatus.ERROR.ordinal)
            }
            .sortedBy { it.chapterNumber }
            .take(count),
    )

    fun cancelDownload(chapter: ChapterEntity) = downloadManager.cancel(chapter)
    fun cancelAllDownloads() { if (cachedNovelId > 0L) downloadManager.cancelAll(cachedNovelId) }
    fun redownloadChapter(chapter: ChapterEntity) =
        downloadManager.enqueue(listOf(chapter), force = true)

    fun downloadChapters(chapters: List<ChapterEntity>) =
        downloadManager.enqueue(chapters.filter { !it.locked })
    fun cancelDownloads(chapters: List<ChapterEntity>) = downloadManager.cancelDownloads(chapters)
    fun redownloadChapters(chapters: List<ChapterEntity>) =
        downloadManager.enqueue(chapters.filter { !it.locked }, force = true)

    /** Downloads and imports the whole-book EPUB for an [EpubSource]. */
    fun downloadBook() {
        if (!canUseSavedBook) return
        val src = source as? EpubSource ?: run {
            _bookDownload.value = BookDownloadState.Error(localizedContext.getString(R.string.novel_source_missing_error))
            return
        }
        if (_bookDownload.value is BookDownloadState.Downloading) return
        _bookDownload.value = BookDownloadState.Downloading
        viewModelScope.launch {
            val owner = locker.uploadOwner()?.takeIf { libraryPreferences.autoUploadSourceBooks.changes().first() }
            runCatching {
                bookImporter.askedFor(canonicalSourceId, novelUrl)
                src.getEpub(_novel.value)
            }
                .mapCatching { bytes -> bookImporter.importEpubBytes(bytes, canonicalSourceId, novelUrl, owner).getOrThrow() }
                .onSuccess { result ->
                    cachedNovelId = result.novelId
                    _liveNovelId.value = result.novelId
                    locker.localChanged(canonicalSourceId, novelUrl)
                    _damagedEdition.value = null
                    _bookDownload.value = BookDownloadState.Done
                }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    Log.w(TAG, "Downloading the book failed", e)
                    _bookDownload.value = BookDownloadState.Error(localizedContext.loadErrorMessage(e))
                }
        }
    }

    /** Null when the file is gone, else what to ask first. It is [confirmed] once the reader said yes to that. */
    internal suspend fun deleteSourceDownload(
        hash: String?, account: String?, confirmed: BookLockerSync.DeleteQuestion? = null,
    ): BookLockerSync.DeleteQuestion? {
        val question = bookImporter.deleteSourceDownload(
            canonicalSourceId, novelUrl, hash, confirmed != null, locker.copyChecks { it == account }, confirmed?.holds,
        )
        if (question == null) {
            locker.localChanged(canonicalSourceId, novelUrl)
            _damagedEdition.value = null
            _bookDownload.value = BookDownloadState.Idle
        }
        return question
    }

    /** Takes the file and the text of an import off this device. Says why when they have to stay. */
    internal fun deleteImportDownload(account: String?) {
        viewModelScope.launch {
            val problem = bookImporter.deleteImportDownload(novelUrl, locker.copyChecks { it == account })
            locker.localChanged(canonicalSourceId, novelUrl)
            if (problem != null) _exportEvent.value = ExportEvent.Error(localizedContext.getString(problem.messageRes))
        }
    }

    /** Files picked on the page of an import that is not here. Another book goes into the library as usual. */
    internal val bookImport = BookImportFlow(
        viewModelScope, bookImporter, access,
        asked = novelUrl, onStored = { locker.localChanged(LOCAL_SOURCE_ID, it) },
    )

    override fun onCleared() = bookImport.cancel()

    private val _damagedEdition = MutableStateFlow<String?>(null)
    internal val damagedEdition = _damagedEdition.asStateFlow()

    internal suspend fun restoreOriginal(edition: String?): ChapterEntity? {
        if (!canUseSavedBook) return null
        val failure = bookImporter.repairSource(canonicalSourceId, novelUrl, requireFavorite = false)
            ?: return afterDownload(requireFavorite = false)
        locker.repairFailed(failure)
        val message = localizedContext.getString(failure.message)
        val damaged = failure == BookImportFailure.DIFFERENT_ORIGINAL ||
            failure == BookImportFailure.INVALID_EPUB || failure == BookImportFailure.NO_TEXT
        if (damaged) _damagedEdition.value = edition
        val advice = if (damaged && isEpubSource) "\n" + localizedContext.getString(R.string.novel_redownload_epub) else ""
        _exportEvent.value = ExportEvent.Error(message + advice)
        return null
    }

    /** The book page can already show the chapters while the local mirror is still choosing Continue. */
    internal suspend fun continueAfterImport(chapter: ChapterEntity?, readableBook: Boolean): ChapterEntity? =
        bookImporter.continueAfterImport(chapter, readableBook) { afterDownload(requireFavorite = false, requireOriginal = false) }

    /** Resolve from committed rows, without waiting for the debounced chapter list to catch up. */
    internal suspend fun afterDownload(requireFavorite: Boolean = true, requireOriginal: Boolean = true): ChapterEntity? {
        val book = novelDao.catalogBook(canonicalSourceId, novelUrl) ?: return null
        if (book.locked(isUnlocked.value)) return null
        val novel = book.novel
        if ((requireFavorite && !novel.favorite) || requireOriginal && locker.view(novelUrl, canonicalSourceId)?.local != true) return null
        val list = chapterDao.getChaptersOnce(novel.id).filter { it.downloadStatus in ChapterDownloadStatus.HAS_CONTENT_ORDINALS }
        val target = syncRunner.resumeTargetFor(canonicalSourceId, novelUrl)
        val history = readingHistoryDao.latestForNovel(novel.id).first()
        val resume = resolveResume(
            canonicalSourceId, novelUrl, list, history?.chapterUrl, history?.openedAt, target?.resume, latestHistoryChapterId = history?.chapterId,
            preferSyncedResume = target?.preferOverHistory == true,
            fallbackSyncedChapterUrl = target?.fallbackChapterUrl, fallbackSyncedOpenedAt = target?.fallbackOpenedAt,
            timing = resets.times(canonicalSourceId, novelUrl, list),
        )
        return selectContinueChapter(list, resume)
    }

    /** One-shot result of an [exportEpub] run; the screen shows it as a snackbar then consumes it. */
    private val _exportEvent = MutableStateFlow<ExportEvent?>(null)
    val exportEvent: StateFlow<ExportEvent?> = _exportEvent.asStateFlow()

    private val _isExporting = MutableStateFlow(false)
    val isExporting: StateFlow<Boolean> = _isExporting.asStateFlow()

    /** Suggested file name for the EPUB save dialog: the novel title, filesystem-safe, plus `.epub`. */
    fun suggestedExportFileName(): String {
        val base = novel.value.title.ifBlank { "novel" }
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
            .take(120)
            .ifBlank { "novel" }
        return "$base.epub"
    }

    /** Writes this novel's downloaded chapters out as an EPUB to the user-chosen [dest]. */
    fun exportEpub(dest: Uri) {
        if (!canUseSavedBook) return
        val id = _liveNovelId.value
        if (id <= 0L) {
            _exportEvent.value = ExportEvent.Error(localizedContext.getString(R.string.error_save_to_library_first))
            return
        }
        if (_isExporting.value) return
        _isExporting.value = true
        viewModelScope.launch {
            epubExporter.export(id, dest).fold(
                onSuccess = { result ->
                    _exportEvent.value = ExportEvent.Success(
                        localizedContext.resources.getQuantityString(
                            R.plurals.novel_export_success,
                            result.chapterCount,
                            result.chapterCount,
                        ),
                    )
                },
                onFailure = { e ->
                    Log.w(TAG, "EPUB export failed", e)
                    _exportEvent.value = ExportEvent.Error(localizedContext.getString(R.string.error_export_failed))
                },
            )
            _isExporting.value = false
        }
    }

    fun consumeExportEvent() {
        _exportEvent.value = null
    }

    fun setSort(sort: ChapterSort) {
        if (!canUseSavedBook) return
        _chapterSort.value = sort
        if (cachedNovelId > 0L) viewModelScope.launch {
            novelDao.updateChapterSort(cachedNovelId, sort.ordinal)
        }
    }

    /** Leaving the library goes through `LibraryRemoval`. */
    fun addToLibrary(onLocked: () -> Unit) {
        if (!isLocal && source == null && _liveNovelId.value <= 0L) return
        val sourceId = canonicalSourceId
        viewModelScope.launch {
            when (access.add(NovelKey(sourceId, novelUrl), libraryRepository)) {
                LibraryAccess.AddResult.LOCKED -> return@launch onLocked()
                LibraryAccess.AddResult.UNCHANGED -> return@launch
                LibraryAccess.AddResult.ADDED -> Unit
            }
            analytics.trackSource(
                io.grimoire.app.data.analytics.AnalyticsEvent.NOVEL_ADDED,
                sourceId,
                loaded?.info?.label ?: if (isLocal) "Local" else "Unknown",
            )
            // Browsing history is only for non-library novels: drop the row once added.
            browsingHistoryDao.deleteByNovel(pkg, novelUrl)
        }
    }

    /**
     * Logs a non-library novel opened in Browse to the browsing history (newest-first),
     * unless incognito is on. Best-effort and fire-and-forget.
     */
    private fun recordBrowseHistory(novelId: Long, url: String, title: String, thumbnailUrl: String?) {
        if (incognitoManager.enabled.value) return
        viewModelScope.launch {
            browsingHistoryDao.upsert(
                io.grimoire.app.data.local.entity.BrowsingHistoryEntity(
                    sourcePackage = pkg,
                    novelId = novelId.takeIf { it > 0L },
                    novelUrl = url,
                    novelTitle = title,
                    novelThumbnailUrl = thumbnailUrl,
                    openedAt = System.currentTimeMillis(),
                )
            )
        }
    }

    fun setNotifyOnNewChapters(value: Boolean) {
        if (!canUseSavedBook) return
        _notifyOnNewChapters.value = value
        if (cachedNovelId > 0L) viewModelScope.launch {
            novelDao.updateNotifyOnNewChapters(cachedNovelId, value)
        }
    }

    fun setNotifyOnNewLockedChapters(value: Boolean) {
        if (!canUseSavedBook) return
        _notifyOnNewLockedChapters.value = value
        if (cachedNovelId > 0L) viewModelScope.launch {
            novelDao.updateNotifyOnNewLockedChapters(cachedNovelId, value)
        }
    }

    fun setAutoDownloadNewChapters(value: Boolean) {
        if (!canUseSavedBook) return
        _autoDownloadNewChapters.value = value
        if (cachedNovelId > 0L) viewModelScope.launch {
            novelDao.updateAutoDownloadNewChapters(cachedNovelId, value)
        }
    }

    /** Set (1–10) or clear (null) the user's own rating for this novel. */
    fun setUserRating(rating: Int?) {
        if (!canUseSavedBook) return
        val clamped = rating?.coerceIn(1, 10)
        _userRating.value = clamped
        if (cachedNovelId > 0L) viewModelScope.launch {
            novelDao.updateUserRating(cachedNovelId, clamped)
        }
    }

    /** How many of this novel's chapters the pending migration would mark read. */
    suspend fun migrationMatchCount(): Int {
        if (!isMigrationTarget || pageVisible.value != true || cachedNovelId <= 0L) return 0
        return runCatching { migrator.matchReadProgress(migrateFromId, cachedNovelId).size }
            .getOrDefault(0)
    }

    /** Moves the source novel's read progress onto this novel. */
    fun confirmMigration() {
        if (!canUseSavedBook) return
        if (!isMigrationTarget || pageVisible.value != true || cachedNovelId <= 0L) return
        if (_migrationState.value == MigrationState.Running) return
        _migrationState.value = MigrationState.Running
        viewModelScope.launch {
            runCatching { migrator.migrate(migrateFromId, cachedNovelId) }.fold(
                onSuccess = { _migrationState.value = MigrationState.Success },
                onFailure = { e ->
                    if (e is CancellationException) throw e
                    Log.w(TAG, "Migration failed", e)
                    _migrationState.value =
                        MigrationState.Error(localizedContext.getString(R.string.novel_migrate_failed_message))
                },
            )
        }
    }

    fun dismissMigrationError() {
        if (_migrationState.value is MigrationState.Error) {
            _migrationState.value = MigrationState.Idle
        }
    }
}

/** Outcome of an EPUB export, surfaced to the screen as a one-shot snackbar message. */
sealed interface ExportEvent {
    val message: String
    data class Success(override val message: String) : ExportEvent
    data class Error(override val message: String) : ExportEvent
}

sealed interface BookDownloadState {
    data object Idle : BookDownloadState
    data object Downloading : BookDownloadState
    data object Done : BookDownloadState
    data class Error(val message: String) : BookDownloadState
}

/** New chapters found by a user-triggered refresh, and the one to read first. */
data class RefreshSummary(val count: Int, val firstChapterId: Long)

/** Sign-in state of the backing source. */
enum class LoginState { UNKNOWN, NOT_SUPPORTED, SIGNED_OUT, SIGNED_IN }

internal fun NovelEntity.toNovel() = Novel(
    url = url,
    title = title,
    thumbnailUrl = thumbnailUrl,
    author = author,
    description = description,
    genres = if (genres.isBlank()) emptyList() else genres.split(","),
    status = NovelStatus.entries.getOrElse(status) { NovelStatus.UNKNOWN },
    rating = rating,
    ratingCount = ratingCount,
    language = language?.let { ContentLanguages.fromName(it) } ?: Language.UNKNOWN,
    initialized = true,
)

internal fun Novel.toEntity(
    sourceId: Long,
    existingId: Long,
    favorite: Boolean,
    chapterSortOrder: Int = 0,
    categoryId: Long? = null,
    url: String = this.url,
    lastReadAt: Long = 0L,
    notifyOnNewChapters: Boolean = false,
    notifyOnNewLockedChapters: Boolean = false,
    autoDownloadNewChapters: Boolean = false,
    customCoverPath: String? = null,
    customCoverUrl: String? = null,
    overrideTitle: String? = null,
    overrideAuthor: String? = null,
    overrideDescription: String? = null,
    overrideStatus: Int? = null,
    overrideGenres: String? = null,
    userRating: Int? = null,
    readerTextAlign: Int = 0,
    lastAccessedAt: Long = System.currentTimeMillis(),
) = NovelEntity(
    id = existingId,
    sourceId = sourceId,
    url = url,
    title = title,
    thumbnailUrl = thumbnailUrl,
    author = author,
    description = description,
    genres = genres.joinToString(","),
    status = status.ordinal,
    favorite = favorite,
    lastUpdated = System.currentTimeMillis(),
    chapterSortOrder = chapterSortOrder,
    categoryId = categoryId,
    lastReadAt = lastReadAt,
    lastAccessedAt = lastAccessedAt,
    rating = rating,
    ratingCount = ratingCount,
    language = language.takeIf { it != Language.UNKNOWN && it != Language.MULTI }?.displayName,
    notifyOnNewChapters = notifyOnNewChapters,
    notifyOnNewLockedChapters = notifyOnNewLockedChapters,
    autoDownloadNewChapters = autoDownloadNewChapters,
    customCoverPath = customCoverPath,
    customCoverUrl = customCoverUrl,
    overrideTitle = overrideTitle,
    overrideAuthor = overrideAuthor,
    overrideDescription = overrideDescription,
    overrideStatus = overrideStatus,
    overrideGenres = overrideGenres,
    userRating = userRating,
    readerTextAlign = readerTextAlign,
)

/**
 * User cover + metadata overrides for the open novel. A null field means "no override"
 * (fall back to the source value). [genres] of an empty list means "override to no genres".
 */
data class NovelOverrides(
    val title: String? = null,
    val author: String? = null,
    val description: String? = null,
    val status: NovelStatus? = null,
    val genres: List<String>? = null,
    val coverPath: String? = null,
    val coverUrl: String? = null,
) {
    /** Apply the per-field metadata overrides over a source [novel]. */
    fun applyTo(novel: Novel): Novel = novel.copy(
        title = title ?: novel.title,
        author = author ?: novel.author,
        description = description ?: novel.description,
        status = status ?: novel.status,
        genres = genres ?: novel.genres,
    )
}

internal fun NovelEntity.toOverrides() = NovelOverrides(
    title = overrideTitle,
    author = overrideAuthor,
    description = overrideDescription,
    status = overrideStatus?.let { NovelStatus.entries.getOrElse(it) { NovelStatus.UNKNOWN } },
    genres = overrideGenres?.let { if (it.isBlank()) emptyList() else it.split(",") },
    coverPath = customCoverPath,
    coverUrl = customCoverUrl,
)

private fun ChapterEntity.toChapter() = Chapter(
    url = url,
    name = name,
    uploadDate = uploadDate,
    chapterNumber = chapterNumber,
    translator = translator,
    locked = locked,
)

/** A metadata refresh can outlive the public or private visit that requested it. */
internal fun ReadingPeriod.accessTime(current: ReadingPeriod, previous: Long?): Long =
    if (canRecordIn(current)) System.currentTimeMillis() else previous ?: 0L

internal fun Novel.catalogEntry(key: NovelKey, existing: NovelEntity?, lastAccessedAt: Long) = toEntity(
    sourceId = key.sourceId,
    existingId = existing?.id ?: 0L,
    favorite = existing?.favorite ?: false,
    chapterSortOrder = existing?.chapterSortOrder ?: 0,
    categoryId = existing?.categoryId,
    url = key.url,
    lastReadAt = existing?.lastReadAt ?: 0L,
    lastAccessedAt = lastAccessedAt,
    notifyOnNewChapters = existing?.notifyOnNewChapters ?: false,
    notifyOnNewLockedChapters = existing?.notifyOnNewLockedChapters ?: false,
    autoDownloadNewChapters = existing?.autoDownloadNewChapters ?: false,
    customCoverPath = existing?.customCoverPath,
    customCoverUrl = existing?.customCoverUrl,
    overrideTitle = existing?.overrideTitle,
    overrideAuthor = existing?.overrideAuthor,
    overrideDescription = existing?.overrideDescription,
    overrideStatus = existing?.overrideStatus,
    overrideGenres = existing?.overrideGenres,
    userRating = existing?.userRating,
    readerTextAlign = existing?.readerTextAlign ?: 0,
)
