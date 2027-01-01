package io.grimoire.app.ui.screen.browse

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.epub.EpubSource
import io.grimoire.api.source.Source
import io.grimoire.api.source.sourceIdFor
import io.grimoire.app.R
import io.grimoire.app.data.download.DownloadManager
import io.grimoire.app.data.download.storageFull
import io.grimoire.app.data.local.dao.CategoryDao
import io.grimoire.app.data.libraryupdate.awaitingChapters
import io.grimoire.app.data.libraryupdate.ChapterRefresh
import io.grimoire.app.data.libraryupdate.ChapterRequests
import io.grimoire.app.data.libraryupdate.ChapterListRefresher
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.reading.NovelKey
import io.grimoire.reading.storage.LibraryRepository
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.dao.CatalogBook
import io.grimoire.app.data.library.LibraryAccess
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.source.fetchAllChapters
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.util.AppLocale
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

private const val TAG = "NovelQuickViewViewModel"

/** Backing VM for the long-press preview sheet; warms the same DB cache the full detail screen uses. */
@HiltViewModel(assistedFactory = NovelQuickViewViewModel.Factory::class)
class NovelQuickViewViewModel @AssistedInject constructor(
    @ApplicationContext context: Context,
    @Assisted("pkg") val pkg: String,
    @Assisted("novelUrl") private val novelUrl: String,
    private val extensionManager: ExtensionManager,
    private val novelDao: NovelDao,
    private val libraryRepository: LibraryRepository,
    private val access: LibraryAccess,
    private val chapterDao: ChapterDao,
    private val chapterLists: ChapterListRefresher,
    private val browsingHistoryDao: io.grimoire.app.data.local.dao.BrowsingHistoryDao,
    private val categoryDao: CategoryDao,
    internal val downloadManager: DownloadManager,
    private val authManager: HiddenCategoriesAuthManager,
    private val privacy: io.grimoire.app.data.preferences.IncognitoManager,
    private val analytics: io.grimoire.app.data.analytics.Analytics,
) : ViewModel() {

    /** Resources in the in-app UI language, for error text surfaced to the screen. */
    private val localizedContext = AppLocale.wrap(context)

    @AssistedFactory
    interface Factory {
        fun create(
            @Assisted("pkg") pkg: String,
            @Assisted("novelUrl") novelUrl: String,
        ): NovelQuickViewViewModel
    }

    private val loaded get() = extensionManager.extensions.value.firstOrNull { it.info.packageName == pkg }
    private val source get() = loaded?.source

    /** Canonical id this novel is keyed by — derived from [pkg], not [Source.id]. */
    private val canonicalSourceId: Long get() = sourceIdFor(pkg)

    val isEpubSource get() = source is EpubSource

    val sourceName: String get() = loaded?.info?.label ?: ""

    private val _novel = MutableStateFlow(Novel(url = novelUrl, title = "", language = Language.UNKNOWN))
    val novel: StateFlow<Novel> = _novel.asStateFlow()

    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _isLoadingChapters = MutableStateFlow(false)
    val isLoadingChapters: StateFlow<Boolean> = _isLoadingChapters.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _book = MutableStateFlow<CatalogBook?>(null)
    val book = _book.asStateFlow()

    private val _liveNovelId = MutableStateFlow(-1L)

    /** Database id of the saved novel, or <= 0 before it has been persisted. */
    val novelId: StateFlow<Long> = _liveNovelId.asStateFlow()

    @OptIn(FlowPreview::class)
    val chapters: StateFlow<List<ChapterEntity>> = _liveNovelId
        .flatMapLatest { id -> if (id > 0L) chapterDao.getChapters(id) else flowOf(emptyList()) }
        .debounce(50)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val chapterCount: StateFlow<Int> = chapters
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val latestChapters: StateFlow<List<ChapterEntity>> = chapters
        .map { list -> list.sortedByDescending { it.uploadDate.takeIf { d -> d > 0L } ?: it.id }.take(LATEST_PREVIEW_LIMIT) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val allCategories: StateFlow<List<CategoryEntity>> = categoryDao.getAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val categories: StateFlow<List<CategoryEntity>> =
        combine(allCategories, authManager.isUnlocked) { list, unlocked ->
            if (unlocked) list else list.filter { !it.isHidden }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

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

    val isUnlocked = authManager.isUnlocked

    private var cachedNovelId: Long = -1L

    init {
        viewModelScope.launch { loadNovel() }
        viewModelScope.launch {
            _liveNovelId.flatMapLatest { id -> if (id > 0L) novelDao.observeCatalogBook(id) else flowOf(null) }
                .collect { row -> if (row != null) _book.value = row }
        }
    }

    private suspend fun loadNovel() = chapterLists.requests.fetch(canonicalSourceId, novelUrl) { request ->
        loadNovel(request)
    }

    private suspend fun loadNovel(request: ChapterRequests.Request) {
        val viewing = privacy.period.value
        val src = source ?: run {
            _error.value = localizedContext.getString(R.string.novel_source_missing_error)
            _isLoading.value = false
            return
        }

        val book = access.cachedBook(canonicalSourceId, novelUrl)
        val existing = book?.novel
        if (book != null && existing != null && (existing.lastUpdated > 0L || book.hidden)) {
            val age = System.currentTimeMillis() - existing.lastUpdated
            val fresh = existing.favorite || age < BROWSE_TTL_MS
            if (fresh) {
                // Re-opening a cached novel extends its prune grace window.
                if (!existing.favorite && viewing.canRecordIn(privacy.period.value)) novelDao.touchAccessed(existing.id, System.currentTimeMillis())
                cachedNovelId = existing.id
                _liveNovelId.value = existing.id
                _novel.value = existing.toNovel()
                _book.value = book
                _isLoading.value = false
                return
            }
        }

        _isLoading.value = true
        _error.value = null
        runCatching {
            val novel = src.getNovelDetails(Novel(url = novelUrl, title = "", language = Language.UNKNOWN))
            val key = NovelKey(canonicalSourceId, novelUrl)
            val saved = request.ifCurrent {
                access.cache(key) { existing ->
                    val shown = if (src is EpubSource) novel else novel.awaitingChapters(existing)
                    shown.catalogEntry(key, existing, viewing.accessTime(privacy.period.value, existing?.lastAccessedAt))
                }
            }
            val current = saved ?: access.cachedBook(canonicalSourceId, novelUrl)
            if (current != null) {
                cachedNovelId = current.novel.id
                _liveNovelId.value = cachedNovelId
                _novel.value = current.novel.toNovel()
                _book.value = current
            }
            _isLoading.value = false
            if (saved != null && src !is EpubSource && !saved.locked(isUnlocked.value)) {
                _isLoadingChapters.value = true
                try {
                    fetchChapters(request, src, novel)
                } finally {
                    _isLoadingChapters.value = false
                }
            }
        }.onFailure { e ->
            if (e is CancellationException) throw e
            if (e.storageFull()) downloadManager.pauseForSpace()
            Log.w(TAG, "Loading novel failed", e)
            _error.value = localizedContext.loadErrorMessage(e)
            _isLoading.value = false
        }
    }

    /** Scoped to the open sheet. Dismissing it cancels the wait for the shelf. */
    internal suspend fun loadHiddenChapters(id: Long) {
        val src = source ?: return
        if (src is EpubSource || !awaitChapterAccess(id, book, isUnlocked)) return
        if (chapterDao.getChaptersOnce(id).isNotEmpty() || _isLoadingChapters.value) return
        val current = book.value?.takeIf { it.novel.id == id && !it.locked(isUnlocked.value) } ?: return
        _isLoadingChapters.value = true
        try {
            chapterLists.requests.fetch(canonicalSourceId, novelUrl) { request ->
                fetchChapters(request, src, current.novel.toNovel())
            }
        } finally {
            _isLoadingChapters.value = false
        }
    }

    private suspend fun fetchChapters(request: ChapterRequests.Request, src: Source, novel: Novel) {
        runCatching { fetchAllChapters(src, novel) }
            .onSuccess { list ->
                if (cachedNovelId > 0L && _book.value?.locked(isUnlocked.value) == false) {
                    val result = chapterLists.refresh(
                        request, cachedNovelId, pkg, list, status = novel.status, allowHidden = isUnlocked::value,
                    )
                    if (result is ChapterRefresh.Applied) _novel.value = novel
                }
            }
    }

    /** Leaving the library goes through `LibraryRemoval`. */
    fun addToLibrary(onLocked: () -> Unit) {
        if (source == null) return
        viewModelScope.launch {
            when (access.add(NovelKey(canonicalSourceId, novelUrl), libraryRepository)) {
                LibraryAccess.AddResult.LOCKED -> return@launch onLocked()
                LibraryAccess.AddResult.UNCHANGED -> return@launch
                LibraryAccess.AddResult.ADDED -> Unit
            }
            trackNovelAdded()
            // Browsing history is only for non-library novels: drop the row once added.
            browsingHistoryDao.deleteByNovel(pkg, novelUrl)
        }
    }

    private fun trackNovelAdded() = loaded?.let {
        analytics.trackSource(
            io.grimoire.app.data.analytics.AnalyticsEvent.NOVEL_ADDED,
            it.id,
            it.info.label,
        )
    }

    fun setCategory(target: Long?) {
        if (cachedNovelId > 0L) viewModelScope.launch { access.move(setOf(cachedNovelId), target) }
    }

    fun createCategoryAndMove(name: String) {
        if (cachedNovelId > 0L) viewModelScope.launch { access.createCategoryAndMove(setOf(cachedNovelId), name) }
    }

    fun downloadChapter(chapter: ChapterEntity) = downloadManager.enqueue(listOf(chapter))
    fun cancelDownload(chapter: ChapterEntity) = downloadManager.cancel(chapter)
    fun redownloadChapter(chapter: ChapterEntity) =
        downloadManager.enqueue(listOf(chapter), force = true)

    companion object {
        const val LATEST_PREVIEW_LIMIT = 5
    }
}
