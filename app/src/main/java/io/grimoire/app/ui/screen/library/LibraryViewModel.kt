package io.grimoire.app.ui.screen.library

import io.grimoire.app.data.library.cloudKey
import io.grimoire.app.data.library.LibraryAccess
import kotlinx.coroutines.flow.filterNotNull
import io.grimoire.app.extension.packageNameFor
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import android.net.Uri
import io.grimoire.api.source.epub.EpubSource
import io.grimoire.app.data.book.BookImporter
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.book.StagedBook
import io.grimoire.app.data.download.DownloadManager
import io.grimoire.app.data.libraryupdate.LibraryUpdateScheduler
import io.grimoire.app.data.local.FavoriteSnapshot
import io.grimoire.app.data.local.LibraryFavorites
import io.grimoire.app.data.library.CloudBooks
import io.grimoire.app.data.local.dao.CategoryDao
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.NovelChapterStats
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.preferences.LibraryDisplayMode
import io.grimoire.app.data.preferences.LibraryPreferences
import io.grimoire.api.source.AdultContent
import io.grimoire.app.data.preferences.AdultFilter
import io.grimoire.app.data.preferences.NovelTypeFilter
import io.grimoire.app.data.preferences.SortDirection
import io.grimoire.app.data.preferences.SortField
import io.grimoire.app.data.preferences.stateIn
import io.grimoire.app.data.reading.BulkReadingCompletion
import io.grimoire.app.data.sync.BookFileProblem
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.domain.auth.whileShelvesVisible
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.ui.component.sheet.FilterTriState
import io.grimoire.reading.state.NovelReadingCompletionFacade
import io.grimoire.ui.library.CloudBookState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val KEY_SEARCH_QUERY = "library_search_query"

internal sealed interface LibraryImportMessage {
    /** [url] is the book's key, to open it with. */
    data class Imported(val title: String?, val url: String, val alreadyInLibrary: Boolean) : LibraryImportMessage

    /** [text] is a localized sentence from [BookImporter]; the raw error only goes to the log. */
    data class Failed(val text: String) : LibraryImportMessage
}

/**
 * Which badges covers and rows carry, and how their counts treat locked chapters. [read] is the
 * progress line and the check of a finished novel. All off until the settings are read, so a
 * badge the user turned off never flashes.
 */
internal data class LibraryBadges(
    val unread: Boolean = false,
    val read: Boolean = false,
    val downloaded: Boolean = false,
    val locked: Boolean = false,
    val rating: Boolean = false,
    val epub: Boolean = false,
    val includeLockedInTotals: Boolean = false,
)

internal data class LibrarySourceOption(
    val id: Long,
    val name: String?,
)

@HiltViewModel
class LibraryViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val novelDao: NovelDao,
    private val libraryFavorites: LibraryFavorites,
    private val access: LibraryAccess,
    private val categoryDao: CategoryDao,
    private val chapterDao: ChapterDao,
    private val extensionManager: ExtensionManager,
    private val libraryPreferences: LibraryPreferences,
    private val authManager: HiddenCategoriesAuthManager,
    private val bookImporter: BookImporter,
    private val downloadManager: DownloadManager,
    private val libraryUpdateScheduler: LibraryUpdateScheduler,
    private val cloud: CloudBooks,
    readingCompletionFacade: NovelReadingCompletionFacade,
) : ViewModel() {

    internal val bulkCompletion = BulkReadingCompletion(viewModelScope, readingCompletionFacade)
    private var completionNovelIds: Set<Long> = emptySet()

    private val searchStore = LibrarySearchStore(savedStateHandle, authManager.isUnlocked, viewModelScope)

    internal val downloads = DownloadConfirmations(android.os.SystemClock::elapsedRealtime)

    init {
        viewModelScope.launch {
            bulkCompletion.notice.collectLatest { notice ->
                if (notice != null) {
                    access.watch(completionNovelIds, requireFavorite = true).first { !it }
                    bulkCompletion.dismiss()
                }
            }
        }
        // Clear session-local unlocked search text and sensitive download notices on any lock,
        // including screen-off relock.
        viewModelScope.launch {
            authManager.isUnlocked.collect { unlocked ->
                if (!unlocked) clearPrivateOnLock()
            }
        }
    }

    // True while the picked file is being read/parsed for the preview.
    private val _staging = MutableStateFlow(false)
    val staging: StateFlow<Boolean> = _staging.asStateFlow()

    // True while a confirmed import is being written to the library.
    private val _importing = MutableStateFlow(false)
    val importing: StateFlow<Boolean> = _importing.asStateFlow()

    // True once that import can no longer be left. Before, it may wait for sync.
    private val _writingImport = MutableStateFlow(false)
    val writingImport: StateFlow<Boolean> = _writingImport.asStateFlow()

    // The parsed book awaiting the user's "Add to library" confirmation.
    private val _pendingImport = MutableStateFlow<StagedBook?>(null)
    val pendingImport: StateFlow<StagedBook?> = _pendingImport.asStateFlow()

    private val _importMessage = MutableStateFlow<LibraryImportMessage?>(null)
    internal val importMessage: StateFlow<LibraryImportMessage?> = _importMessage.asStateFlow()

    private var stagingJob: Job? = null
    private var importJob: Job? = null

    /** Parse the picked book and surface its metadata for confirmation. */
    fun stageBook(uri: Uri) {
        if (_staging.value || _pendingImport.value != null) return
        _staging.value = true
        stagingJob = viewModelScope.launch {
            bookImporter.stage(uri).fold(
                onSuccess = { _pendingImport.value = it },
                onFailure = { _importMessage.value = importFailed(it) },
            )
            _staging.value = false
        }
    }

    /** Stops waiting for the picked book; [BookImporter.stage] lets go of what it has read. */
    fun cancelStaging() {
        stagingJob?.cancel()
        _staging.value = false
    }

    /** Discard the staged book without adding it to the library. */
    fun cancelImport() {
        // A book being written still needs its file. One that only waits lets go of it when it is cancelled.
        if (!_importing.value) _pendingImport.value?.let(bookImporter::discard)
        else if (!_writingImport.value) importJob?.cancel()
        _pendingImport.value = null
    }

    override fun onCleared() = cancelImport()

    /** Persist the staged book as a favorited, just-read local book. */
    fun confirmImport() {
        val staged = _pendingImport.value ?: return
        if (_importing.value) return
        _importing.value = true
        importJob = viewModelScope.launch {
            try {
                val result = bookImporter.commit(staged) { _writingImport.value = true }
                _importMessage.value = result.fold(
                    onSuccess = { result ->
                        // The message can outlive an unlock. Open goes through the normal PIN prompt.
                        val title = result.title.takeIf { novelDao.catalogBook(result.novelId)?.hidden == false }
                        LibraryImportMessage.Imported(title, staged.url, result.alreadyInLibrary)
                    },
                    onFailure = ::importFailed,
                )
                _pendingImport.value = null
            } finally {
                _writingImport.value = false
                _importing.value = false
            }
        }
    }

    private fun importFailed(error: Throwable) = LibraryImportMessage.Failed(error.message.orEmpty())

    fun consumeImportMessage() {
        _importMessage.value = null
    }

    val isUnlocked: StateFlow<Boolean> = authManager.isUnlocked

    val hasPin: StateFlow<Boolean> = authManager.hasPin
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val biometricEnabled: StateFlow<Boolean> = authManager.biometricEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // null until the first database emission, so callers can tell "no categories yet"
    // apart from "still loading" — the tab restore must wait for the real list.
    internal val allCategories: StateFlow<List<CategoryEntity>?> = categoryDao.getAll()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val hiddenCategoryIds: StateFlow<Set<Long>> = allCategories
        .map { list -> list.orEmpty().filter { it.isHidden }.map { it.id }.toSet() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** True when an unlock prompt would be useful: locked, a PIN is set, and at least one category is hidden. */
    val canUnlockHidden: StateFlow<Boolean> = combine(
        authManager.isUnlocked,
        authManager.hasPin,
        hiddenCategoryIds,
    ) { unlocked, hasPin, hidden -> !unlocked && hasPin && hidden.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // Shared, app-scoped favorites flow (one Room observer for the whole process, also
    // used by CoverPreloader) — already null-until-loaded, so no extra stateIn here.
    internal val favoriteSnapshot = libraryFavorites.snapshot
    val novels: StateFlow<List<NovelEntity>?> = libraryFavorites.favorites

    // null until the first database emission. The list renders as soon as `novels` is
    // ready; stat-derived badges (unread / downloaded / locked) fill in a frame later when
    // this emits, rather than gating the whole screen behind the chapter-stats aggregation. Scoped to favorites so the GROUP BY cost
    // tracks the library, not every browsed chapter.
    private val chapterStatsOrNull: StateFlow<Map<Long, NovelChapterStats>?> = chapterDao.getFavoriteStats()
        .distinctUntilChanged()
        .map { list -> list.associateBy { it.novelId } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val chapterStats: StateFlow<Map<Long, NovelChapterStats>> = chapterStatsOrNull
        .map { it.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    val displayMode: StateFlow<LibraryDisplayMode> = libraryPreferences.displayMode.stateIn(viewModelScope)
    val gridColumns: StateFlow<Int> = libraryPreferences.gridColumns.stateIn(viewModelScope)
    val showAllTab: StateFlow<Boolean> = libraryPreferences.showAllTab.stateIn(viewModelScope)
    val sortField: StateFlow<SortField> = libraryPreferences.sortField.stateIn(viewModelScope)
    val sortDirection: StateFlow<SortDirection> = libraryPreferences.sortDirection.stateIn(viewModelScope)
    val filterStatuses: StateFlow<Set<Int>> = libraryPreferences.filterStatuses.stateIn(viewModelScope)
    val filterStatusesExclude: StateFlow<Set<Int>> =
        libraryPreferences.filterStatusesExclude.stateIn(viewModelScope)
    val filterUnreadOnly: StateFlow<Boolean> = libraryPreferences.filterUnreadOnly.stateIn(viewModelScope)
    val filterDownloadedOnly: StateFlow<Boolean> = libraryPreferences.filterDownloadedOnly.stateIn(viewModelScope)
    val filterNotifyEnabled: StateFlow<Boolean> = libraryPreferences.filterNotifyEnabled.stateIn(viewModelScope)
    val filterAutoDownloadEnabled: StateFlow<Boolean> = libraryPreferences.filterAutoDownloadEnabled.stateIn(viewModelScope)
    val filterMinUserRating: StateFlow<Int> = libraryPreferences.filterMinUserRating.stateIn(viewModelScope)
    val filterMaxUserRating: StateFlow<Int> = libraryPreferences.filterMaxUserRating.stateIn(viewModelScope)
    val filterType: StateFlow<NovelTypeFilter> = libraryPreferences.filterType.stateIn(viewModelScope)
    val filterAdult: StateFlow<AdultFilter> = libraryPreferences.filterAdult.stateIn(viewModelScope)
    val filterSourceIds: StateFlow<Set<Long>> = libraryPreferences.filterSourceIds.stateIn(viewModelScope)

    /**
     * Source ids that appear in the user's library, paired with their human label
     * (extension's source name, "Local" for imported books, or a fallback for
     * sources whose extension is no longer installed). Drives the source filter
     * chip row so it only lists sources the user actually has novels from.
     */
    internal val librarySources: StateFlow<List<LibrarySourceOption>> = combine(
        access.catalogFavorites(),
        extensionManager.installedExtensions,
    ) { favorites, exts ->
        val sourceIds = favorites.map { it.sourceId }.toSortedSet()
        val nameBySourceId = exts.associate {
            it.id to if (it.isCompatible) (it.source?.name ?: it.info.label) else it.info.label
        }
        sourceIds.map { id ->
            LibrarySourceOption(id = id, name = nameBySourceId[id])
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Cloud-only books by source sync id or import URL. */
    val cloudBooks: StateFlow<Map<String, CloudBookState>> = cloud.states
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Keep the EPUB type after the source extension is removed. */
    val epubSourceIds: StateFlow<Set<Long>> = combine(
        extensionManager.extensions, novelDao.sourceBookIds(), novels, cloudBooks,
    ) { installed, originals, library, cloud ->
        val local = originals.toSet()
        installed.filter { it.source is EpubSource }.mapTo(mutableSetOf()) { it.id }.apply {
            for (novel in library.orEmpty()) {
                if (novel.sourceId != LOCAL_SOURCE_ID && (novel.id in local || novel.cloudKey in cloud)) add(novel.sourceId)
            }
        }.toSet()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /**
     * Source ids whose installed extension declares adult content — the 18+
     * filter's notion of adult. Novels from uninstalled sources count as
     * non-adult (nothing to read them with anyway).
     */
    val adultSourceIds: StateFlow<Set<Long>> = extensionManager.extensions
        .map { exts ->
            exts.filter { it.adultContent != AdultContent.NONE }.map { it.id }.toSet()
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())
    val includeHiddenInAll: StateFlow<Boolean> = libraryPreferences.includeHiddenInAll.stateIn(viewModelScope)
    private val includeLockedInTotals: StateFlow<Boolean> =
        libraryPreferences.includeLockedInTotals.stateIn(viewModelScope)

    internal val badges: StateFlow<LibraryBadges> = combine(
        listOf(
            libraryPreferences.showUnreadBadge,
            libraryPreferences.showReadBadge,
            libraryPreferences.showDownloadedBadge,
            libraryPreferences.showLockedBadge,
            libraryPreferences.showRatingBadge,
            libraryPreferences.showEpubBadge,
            libraryPreferences.includeLockedInTotals,
        ).map { it.changes() },
    ) { LibraryBadges(it[0], it[1], it[2], it[3], it[4], it[5], it[6]) }.stateIn(viewModelScope, SharingStarted.Eagerly, LibraryBadges())

    // null until the persisted value is read from disk, so the restore can wait for
    // the real id instead of acting on the default and locking in the wrong tab.
    val persistedCategoryId: StateFlow<Long?> = libraryPreferences.selectedCategoryId.changes()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    internal val searchState: StateFlow<LibrarySearchState> = searchStore.state
    val searchQuery: StateFlow<String> = searchStore.query

    fun openSearch() = searchStore.open()

    fun setSearchQuery(value: String, fromPrivateEpoch: Long? = null) = searchStore.set(value, fromPrivateEpoch)

    fun closeSearch() = searchStore.close()

    private fun clearPrivateOnLock() {
        searchStore.clearPrivateOnLock()
        downloads.clearSensitive()
    }

    /**
     * All visible tabs precomputed (filter + sort + search applied) off the main thread.
     *
     * Replaces the per-pager-page recomputation in the screen — the pager just picks the
     * tab by index and reads `novels`. A single combine drives the whole library view, so
     * preference toggles never leave a stale page hanging.
     */
    internal val displayedTabs = libraryDisplayInputs()
        .map { it.isUnlocked to buildLibraryTabs(it) }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, whileShelvesVisible(isUnlocked), false to emptyList())

    @OptIn(FlowPreview::class)
    private fun libraryDisplayInputs() = combine(
        listOf<kotlinx.coroutines.flow.Flow<Any?>>(
            favoriteSnapshot,
            allCategories.filterNotNull(),
            chapterStatsOrNull,
            showAllTab,
            sortField,
            sortDirection,
            filterStatuses,
            filterUnreadOnly,
            filterDownloadedOnly,
            filterSourceIds,
            isUnlocked,
            includeHiddenInAll,
            includeLockedInTotals,
            // An empty query (cold start or cleared search) needs no debounce wait.
            searchQuery.debounce { if (it.isEmpty()) 0L else 120L },
            filterNotifyEnabled,
            filterAutoDownloadEnabled,
            filterType,
            epubSourceIds,
            filterMinUserRating,
            filterMaxUserRating,
            filterStatusesExclude,
            filterAdult,
            adultSourceIds,
        ),
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        val shelves = values[1] as List<CategoryEntity>
        val unlocked = values[10] as Boolean
        @Suppress("UNCHECKED_CAST")
        LibraryFilterInputs(
            // The list renders as soon as novels load. It only waits for the chapter-stats
            // aggregation when a filter or the sort reads it.
            novels = (values[0] as FavoriteSnapshot?)?.books(unlocked),
            categories = shelves.filter { unlocked || !it.isHidden },
            chapterStats = values[2] as Map<Long, NovelChapterStats>?,
            showAllTab = values[3] as Boolean,
            sortField = values[4] as SortField,
            sortDirection = values[5] as SortDirection,
            filterStatuses = values[6] as Set<Int>,
            filterUnreadOnly = values[7] as Boolean,
            filterDownloadedOnly = values[8] as Boolean,
            filterSourceIds = values[9] as Set<Long>,
            isUnlocked = unlocked,
            hiddenCategoryIds = shelves.filter { it.isHidden }.mapTo(hashSetOf()) { it.id },
            includeHiddenInAll = values[11] as Boolean,
            includeLockedInTotals = values[12] as Boolean,
            searchQuery = values[13] as String,
            filterNotifyEnabled = values[14] as Boolean,
            filterAutoDownloadEnabled = values[15] as Boolean,
            filterType = values[16] as NovelTypeFilter,
            epubSourceIds = values[17] as Set<Long>,
            filterMinUserRating = values[18] as Int,
            filterMaxUserRating = values[19] as Int,
            filterStatusesExclude = values[20] as Set<Int>,
            filterAdult = values[21] as AdultFilter,
            adultSourceIds = values[22] as Set<Long>,
        )
    }

    fun setSelectedCategoryId(id: Long) = viewModelScope.launch {
        libraryPreferences.selectedCategoryId.set(id)
    }

    fun pkgForNovel(novel: NovelEntity): String =
        extensionManager.extensions.value.packageNameFor(novel.sourceId)

    fun moveNovels(ids: Set<Long>, categoryId: Long?) = viewModelScope.launch {
        access.move(ids, categoryId)
    }

    fun createCategoryAndMoveNovels(ids: Set<Long>, name: String) = viewModelScope.launch {
        access.createCategoryAndMove(ids, name)
    }

    fun setNovelsRead(ids: Set<Long>, read: Boolean) {
        if (ids.isEmpty() || bulkCompletion.saving.value || bulkCompletion.notice.value != null) return
        viewModelScope.launch {
            val visible = access.visibleIds(ids)
            if (visible.isEmpty() || bulkCompletion.saving.value || bulkCompletion.notice.value != null) return@launch
            completionNovelIds = visible
            bulkCompletion.markNovels(visible, read)
        }
    }

    internal fun retryNovelsRead() {
        viewModelScope.launch {
            if (access.visibleIds(completionNovelIds) == completionNovelIds) bulkCompletion.retry()
            else bulkCompletion.dismiss()
        }
    }

    private val _cloudProblem = MutableStateFlow<BookFileProblem?>(null)

    /** Why a book could not be downloaded from the Book Locker, until it was said. */
    val cloudProblem: StateFlow<BookFileProblem?> = _cloudProblem.asStateFlow()

    fun consumeCloudProblem() {
        _cloudProblem.value = null
    }

    fun downloadNovels(ids: Set<Long>) = viewModelScope.launch {
        val visible = access.visibleIds(ids)
        val inCloud = novels.value.orEmpty().filter { it.id in visible && it.cloudKey in cloudBooks.value }
        val cloudIds = inCloud.map { it.id }.toSet()
        val queued = bulkDownloads(visible, cloudIds) { id ->
            novelDao.original(id) != null || novelDao.getById(id)?.sourceId in epubSourceIds.value
        }
        val hiddenIds = hiddenCategoryIds.value
        val includesHidden = novels.value.orEmpty().any { it.id in queued && it.categoryId in hiddenIds }
        if (queued.isNotEmpty()) downloads.add(queued.size, sensitive = includesHidden)
        if (inCloud.isNotEmpty()) launch {
            val books = inCloud.associate { it.cloudKey to it.id }
            val library = access
            cloud.download(books.keys.toList()) { key ->
                library.visibleIds(setOf(books.getValue(key))).isNotEmpty()
            }?.let { _cloudProblem.value = it }
        }
        (queued - cloudIds).forEach { id ->
            val chapters = chapterDao.getChaptersOnce(id).filter { !it.locked }
            if (chapters.isNotEmpty()) downloadManager.enqueue(chapters)
        }
    }

    fun setSortField(field: SortField) = viewModelScope.launch {
        libraryPreferences.sortField.set(field)
    }

    /** Flips the persisted sort direction without changing the active sort field. */
    fun toggleSortDirection() = viewModelScope.launch {
        val next = if (sortDirection.value == SortDirection.ASC) SortDirection.DESC else SortDirection.ASC
        libraryPreferences.sortDirection.set(next)
    }

    /**
     * Tri-state status filter: INCLUDE/EXCLUDE membership per status ordinal.
     *
     * The two prefs can't be written atomically, so ordering matters: on
     * INCLUDE → EXCLUDE the exclude-add lands *before* the include-remove.
     * The UI resolves include first, so the intermediate emission still reads
     * INCLUDE instead of flickering through ANY. The other transitions only
     * touch one set (untouched sets are never rewritten).
     */
    fun setFilterStatusState(status: Int, state: FilterTriState) =
        viewModelScope.launch {
            val inc = filterStatuses.value
            val exc = filterStatusesExclude.value
            when (state) {
                FilterTriState.INCLUDE -> {
                    libraryPreferences.filterStatuses.set(inc + status)
                    if (status in exc) libraryPreferences.filterStatusesExclude.set(exc - status)
                }
                FilterTriState.EXCLUDE -> {
                    libraryPreferences.filterStatusesExclude.set(exc + status)
                    if (status in inc) libraryPreferences.filterStatuses.set(inc - status)
                }
                FilterTriState.ANY -> {
                    if (status in inc) libraryPreferences.filterStatuses.set(inc - status)
                    if (status in exc) libraryPreferences.filterStatusesExclude.set(exc - status)
                }
            }
        }

    /** Turns every filter off. Sorting stays as it is. */
    fun clearFilters() = viewModelScope.launch {
        with(libraryPreferences) {
            filterStatuses.set(emptySet())
            filterStatusesExclude.set(emptySet())
            filterSourceIds.set(emptySet())
            listOf(filterUnreadOnly, filterDownloadedOnly, filterNotifyEnabled, filterAutoDownloadEnabled)
                .forEach { it.set(false) }
            filterMinUserRating.set(1)
            filterMaxUserRating.set(10)
            filterType.set(NovelTypeFilter.ALL)
            filterAdult.set(AdultFilter.ANY)
        }
    }

    fun setFilterUnreadOnly(value: Boolean) = viewModelScope.launch {
        libraryPreferences.filterUnreadOnly.set(value)
    }

    fun setFilterDownloadedOnly(value: Boolean) = viewModelScope.launch {
        libraryPreferences.filterDownloadedOnly.set(value)
    }

    fun setFilterNotifyEnabled(value: Boolean) = viewModelScope.launch {
        libraryPreferences.filterNotifyEnabled.set(value)
    }

    fun setFilterAutoDownloadEnabled(value: Boolean) = viewModelScope.launch {
        libraryPreferences.filterAutoDownloadEnabled.set(value)
    }

    fun setFilterType(value: NovelTypeFilter) = viewModelScope.launch {
        libraryPreferences.filterType.set(value)
    }

    fun setFilterAdult(value: AdultFilter) = viewModelScope.launch {
        libraryPreferences.filterAdult.set(value)
    }

    /** Sets the inclusive user-rating range (1–10) a novel must fall in; the full 1..10 clears it. */
    fun setFilterUserRatingRange(min: Int, max: Int) = viewModelScope.launch {
        val lo = min.coerceIn(1, 10)
        val hi = max.coerceIn(lo, 10)
        libraryPreferences.filterMinUserRating.set(lo)
        libraryPreferences.filterMaxUserRating.set(hi)
    }

    /** Toggles [sourceId] in the active source filter set, or clears it entirely when null. */
    fun toggleFilterSource(sourceId: Long?) = viewModelScope.launch {
        val current = filterSourceIds.value
        val next = when {
            sourceId == null -> emptySet()
            sourceId in current -> current - sourceId
            else -> current + sourceId
        }
        libraryPreferences.filterSourceIds.set(next)
    }

    /** Requests a library refresh, keeping any unfinished manual refresh. */
    fun updateLibrary() = libraryUpdateScheduler.triggerOneOff(null)

    /** Requests a category refresh, keeping any unfinished manual refresh. */
    fun updateCategory(categoryId: Long) = libraryUpdateScheduler.triggerOneOff(categoryId)

    fun lock() {
        clearPrivateOnLock()
        authManager.lock()
    }

    suspend fun verifyAndUnlock(pin: String): Boolean {
        val ok = authManager.verifyPin(pin)
        if (ok) authManager.unlock()
        return ok
    }

    fun unlockFromBiometric() {
        authManager.unlock()
    }
}

/** Atomic search text, open state, and privacy flag so lock masking never sees a half-updated pair. */
internal data class LibrarySearchState(
    val query: String = "",
    val active: Boolean = false,
    val isPrivate: Boolean = false,
    val privateEpoch: Long? = null,
) {
    /** Masks any search opened or typed while unlocked immediately whenever locked. */
    fun visible(isUnlocked: Boolean): LibrarySearchState =
        if (!isUnlocked && isPrivate) LibrarySearchState() else this
}

/**
 * Keeps public library searches in [SavedStateHandle] while keeping searches opened or typed
 * during an unlocked hidden-categories session strictly in memory and clearing them on lock.
 */
internal class LibrarySearchStore(
    private val savedStateHandle: SavedStateHandle,
    private val isUnlocked: StateFlow<Boolean>,
    scope: CoroutineScope,
) {
    private val saved: StateFlow<String> = savedStateHandle.getStateFlow(KEY_SEARCH_QUERY, "")
    private val privateQuery = MutableStateFlow<String?>(null)
    private val publicActive = MutableStateFlow(saved.value.isNotBlank())
    private val privateActive = MutableStateFlow(false)
    @Volatile private var lockEpoch = 0L

    val state: StateFlow<LibrarySearchState> = combine(
        isUnlocked,
        saved,
        privateQuery,
        publicActive,
        privateActive,
    ) { unlocked, publicQuery, unlockedQuery, pubActive, privActive ->
        if (unlocked && (privActive || unlockedQuery != null)) {
            LibrarySearchState(
                query = unlockedQuery ?: publicQuery,
                active = true,
                isPrivate = true,
                privateEpoch = lockEpoch,
            )
        } else {
            LibrarySearchState(
                query = publicQuery,
                active = pubActive || publicQuery.isNotBlank(),
                isPrivate = false,
                privateEpoch = null,
            )
        }
    }.stateIn(scope, SharingStarted.Eagerly, LibrarySearchState())

    val query: StateFlow<String> = state
        .map { it.query }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, "")

    fun open() {
        if (isUnlocked.value) privateActive.value = true
        else publicActive.value = true
    }

    fun set(value: String, fromPrivateEpoch: Long? = null) {
        if (fromPrivateEpoch != null) {
            // Refuse late IME commits from an unlocked search once locked or superseded by a relock.
            if (!isUnlocked.value || fromPrivateEpoch != lockEpoch) return
            privateActive.value = true
            privateQuery.value = value
            if (value.isEmpty()) savedStateHandle[KEY_SEARCH_QUERY] = ""
            return
        }
        if (isUnlocked.value) {
            privateActive.value = true
            if (value.isEmpty()) {
                privateQuery.value = ""
                savedStateHandle[KEY_SEARCH_QUERY] = ""
            } else {
                privateQuery.value = value
            }
        } else {
            publicActive.value = true
            savedStateHandle[KEY_SEARCH_QUERY] = value
        }
    }

    fun close() {
        privateActive.value = false
        privateQuery.value = null
        publicActive.value = false
        savedStateHandle[KEY_SEARCH_QUERY] = ""
    }

    fun clearPrivateOnLock() {
        lockEpoch++
        if (privateActive.value || privateQuery.value != null) {
            privateActive.value = false
            if (privateQuery.value != null) {
                privateQuery.value = null
                savedStateHandle[KEY_SEARCH_QUERY] = ""
                publicActive.value = false
            }
        }
    }
}

/** Each action has its own identity, even when two batches have the same size. */
internal class DownloadConfirmations(private val now: () -> Long) {
    class Batch(val count: Int, val expiresAt: Long, val sensitive: Boolean = false)

    private val queue = MutableStateFlow<List<Batch>>(emptyList())
    val pending = queue.asStateFlow()

    fun add(count: Int, sensitive: Boolean = false) =
        queue.update { it + Batch(count, now() + 30_000, sensitive) }

    fun clearSensitive() = queue.update { batches -> batches.filterNot { it.sensitive } }

    fun remainingMillis(batch: Batch) = batch.expiresAt - now()

    fun finish(batch: Batch) = queue.update { batches ->
        if (batches.firstOrNull() === batch) batches.drop(1).dropWhile { remainingMillis(it) <= 0 } else batches
    }
}

/** Which of [ids] a bulk download takes: those in the Book Locker, and those with chapters. A whole [book] from a source is left out. */
internal suspend fun bulkDownloads(ids: Set<Long>, inCloud: Set<Long>, book: suspend (Long) -> Boolean): Set<Long> =
    ids.filterTo(mutableSetOf()) { it in inCloud || !book(it) }
