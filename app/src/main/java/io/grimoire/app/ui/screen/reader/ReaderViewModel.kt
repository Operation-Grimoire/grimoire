package io.grimoire.app.ui.screen.reader

import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.source.web.PageListSource
import io.grimoire.app.data.reading.ActiveChapterGuard
import io.grimoire.app.data.reading.ActiveReaderTracker
import io.grimoire.app.data.reading.AndroidOpenedHistory
import io.grimoire.app.data.reading.CompletionSaveNotice
import io.grimoire.app.data.reading.QuietRetry
import io.grimoire.app.data.reading.resolveResume
import io.grimoire.app.data.reading.selectChapterAfterFinishedElsewhere
import io.grimoire.app.util.imageUrl
import io.grimoire.app.util.text
import io.grimoire.app.data.download.ChapterImageStore
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.api.source.sourceIdFor
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.dao.ReadingHistoryDao
import io.grimoire.app.data.local.dao.ReadingPlaceDao
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.api.model.lang.Language
import io.grimoire.app.data.library.LibraryAccess
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.sharesAddressIn
import io.grimoire.app.data.local.entity.ReaderTextAlign
import io.grimoire.app.util.ContentLanguages
import io.grimoire.reading.anchor.ReaderCheckpoints
import io.grimoire.reading.anchor.ReaderCheckpointLoad
import io.grimoire.reading.anchor.LegacyReaderViewport
import io.grimoire.reading.anchor.ReaderViewport
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.app.data.book.BookTextUpdater
import io.grimoire.app.data.book.BookImporter
import io.grimoire.app.data.book.SourceBookMover
import io.grimoire.app.data.book.hasLastingAddress
import io.grimoire.app.data.book.UpToDateSavedChapterDao
import io.grimoire.app.data.local.RoomReadingStateDao
import io.grimoire.reading.storage.SavedChapterRepository
import java.util.concurrent.ConcurrentHashMap
import io.grimoire.reading.storage.ReadingStateRejection
import io.grimoire.reading.storage.ReadingStateSession
import io.grimoire.reading.storage.ReadingPeriod
import io.grimoire.reading.state.*
import io.grimoire.reading.anchor.ReadingProjection
import io.grimoire.reading.place.storedPlace
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.ChapterLoader
import io.grimoire.reading.ChapterPageAccess
import io.grimoire.reading.ChapterLoadFailure
import io.grimoire.app.data.local.entity.effectiveTotal
import io.grimoire.api.source.SourceInfo
import io.grimoire.app.data.preferences.LibraryPreferences
import io.grimoire.app.data.preferences.MarkAsReadStrategy
import io.grimoire.app.data.preferences.ReaderColorTheme
import io.grimoire.app.data.preferences.ReaderFont
import io.grimoire.app.data.preferences.ReaderOrientation
import io.grimoire.app.data.preferences.ReaderPreferences
import io.grimoire.app.data.preferences.TtsPreferences
import io.grimoire.app.data.preferences.stateIn
import io.grimoire.app.data.tts.TtsController
import io.grimoire.app.data.tts.TtsChapterContent
import io.grimoire.app.data.tts.TtsChapterInput
import io.grimoire.app.data.tts.TtsEngineType
import io.grimoire.app.data.tts.TtsFailure
import io.grimoire.app.data.tts.TtsPlaybackState
import io.grimoire.app.data.tts.activeFor
import io.grimoire.app.data.tts.matches
import io.grimoire.app.extension.ExtensionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

private const val TAG = "Reader"

/** The reader was opened to go on where the novel was left. */
private const val CONTINUED = "continued"
/** Keep this page read-only on restore even if a sibling disappears in the meantime. */
private const val READ_ONLY = "readOnly"
/** The time of the last opening elsewhere that this device knew of when the reader asked to continue. */
private const val KNOWN_OPENING = "knownOpening"

/** The longest a page waits for changes from other devices that are being written right now. */
private const val APPLIED_MILLIS = 1_000L

/** Room can announce chapters before the local mirror gets to them. Read them afresh before activating one. */
internal suspend fun LibraryAccess.openingChapters(novelId: Long, importer: BookImporter): List<ChapterEntity> {
    importer.awaitPlaces(novelId)
    return classifiedList(novelId).filter { it.url.isNotBlank() }
}

@HiltViewModel
class ReaderViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val extensionManager: ExtensionManager,
    private val chapterDao: ChapterDao,
    private val access: LibraryAccess,
    private val acceptedReading: io.grimoire.app.data.reading.AcceptedReadingWrites,
    readingStateDao: RoomReadingStateDao,
    books: BookTextUpdater,
    private val sourceBooks: SourceBookMover,
    private val bookImporter: BookImporter,
    private val novelDao: NovelDao,
    internal val hiddenCategories: io.grimoire.app.domain.auth.HiddenCategoriesAuthManager,
    private val readingHistoryDao: ReadingHistoryDao,
    private val openedHistory: AndroidOpenedHistory,
    private val activeReaderTracker: ActiveReaderTracker,
    private val incognitoManager: io.grimoire.app.data.preferences.IncognitoManager,
    private val readerPreferences: ReaderPreferences,
    private val libraryPreferences: LibraryPreferences,
    private val ttsController: TtsController,
    private val ttsPreferences: TtsPreferences,
    private val chapterImageStore: ChapterImageStore,
    private val connection: io.grimoire.app.util.PhoneConnection,
    private val analytics: io.grimoire.app.data.analytics.Analytics,
    private val syncRunner: SyncRunner,
    private val resets: io.grimoire.app.data.reading.ContinueResets,
    private val readingPlaceDao: ReadingPlaceDao,
) : ViewModel() {

    private val _hiddenShelf = MutableStateFlow<Boolean?>(false)
    internal val hiddenShelf = _hiddenShelf.asStateFlow()
    // A restored website must wait for the reader's first book lookup. The initial
    // value of hiddenShelf lets the reader show its loading screen during that lookup.
    private val websiteBook = MutableStateFlow<Long?>(null)
    internal val websiteVisible = access.watchPage(
        viewModelScope, websiteBook, started = SharingStarted.WhileSubscribed(replayExpirationMillis = 0),
    )

    val pkg: String = checkNotNull(savedStateHandle["pkg"])
    private val novelUrl: String = checkNotNull(savedStateHandle["novelUrl"])
    private val navNovelId: Long? = savedStateHandle.get<Long>("novelId")?.takeIf { it > 0L }

    // Written back on every chapter change (navigatePrev/Next, TTS auto-advance), so
    // a process-death restore reopens the chapter the user is actually on rather than
    // the one they entered the reader with.
    private val initialChapterId = savedStateHandle.get<Long>("chapterId")?.takeUnless { it == -1L }
    private var initialChapterUrl: String = checkNotNull(savedStateHandle["chapterUrl"])

    private val source get() = extensionManager.extensions.value
        .firstOrNull { it.info.packageName == pkg }?.source

    private val _chapters = MutableStateFlow<List<ChapterEntity>>(emptyList())
    private val _currentIndex = MutableStateFlow(-1)

    // A shared link opens one saved row. It cannot load a neighbour or start playback.
    private val _readOnlyChapter = MutableStateFlow<ChapterEntity?>(null)
    internal val readOnlyChapter = _readOnlyChapter.asStateFlow()
    private val _copyMissing = MutableStateFlow(false)
    internal val copyMissing = _copyMissing.asStateFlow()

    /** Address of the open chapter on its website, or null when it has none. */
    val chapterWebUrl: StateFlow<String?> = combine(
        _chapters, _currentIndex, _readOnlyChapter, extensionManager.extensions,
    ) { chapters, index, readOnly, extensions ->
        val baseUrl = extensions.firstOrNull { it.info.packageName == pkg }
            ?.source?.javaClass?.getAnnotation(SourceInfo::class.java)?.baseUrl
        (readOnly ?: chapters.getOrNull(index))?.let { chapterWebUrl(it.url, baseUrl) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val persistenceJob = SupervisorJob()
    private val persistenceScope = CoroutineScope(persistenceJob + Dispatchers.Main.immediate)
    // A session can visit several links, but never a second owner of a pinned link.
    private val owners = ConcurrentHashMap<ChapterKey, Long>()
    private val rows = readingStateDao.forReader(owners::get)
    private val chapterLoader = ChapterLoader(
        SavedChapterRepository(UpToDateSavedChapterDao(rows.saved, books)), SavedChapterRepository(rows.saved),
    )
    private val completionFacade = ReadingStateFacade(rows.state) { chapterDao.backfillWordCountsFromDownloads() }
    private val checkpoints = ReaderCheckpoints(rows.checkpoints)
    private val completionCommands = ReadingCompletionCommands(completionFacade)
    private val visualWriter = ReaderVisualWriter(rows.state, completionFacade)
    private var completionNovelKey: NovelKey? = null
    private val requestedCompletion = mutableMapOf<ChapterKey, Pair<AcceptedReadingCommand, Boolean>>()
    private val _completionNotice = MutableStateFlow<CompletionSaveNotice?>(null)
    internal val completionNotice: StateFlow<CompletionSaveNotice?> = _completionNotice.asStateFlow()
    private val wordCounts = QuietRetry(persistenceScope) { flushCompletions() }
    /** Accepted actions that are saved, and wait only for the word counts that follow from them. */
    private val awaitingWordCount = mutableSetOf<AcceptedReadingCommand>()
    /** An action on the read flag did not reach the database in the last attempt. */
    private var completionUnsaved = false
    private var leaving = false
    private var cleared = false
    private val _positionUnsaved = MutableStateFlow(false)
    /** Every scroll retries a failed save. Once dismissed, more failures say nothing until one works. */
    private var positionErrorDismissed = false
    val positionUnsaved: StateFlow<Boolean> = _positionUnsaved.asStateFlow()
    private val _exitBlocked = MutableStateFlow(false)
    /** The reader was asked to close and something is still unsaved. */
    val exitBlocked: StateFlow<Boolean> = _exitBlocked.asStateFlow()
    private val _positionMessage = MutableStateFlow<ReaderPositionMessage?>(null)
    internal val positionMessage: StateFlow<ReaderPositionMessage?> = _positionMessage.asStateFlow()
    private val livePosition = MutableStateFlow<ReaderPosition?>(null)
    private val privatePosition = MutableStateFlow<ReaderPosition?>(null)
    /** The reader's controls say when nothing read is saved. */
    val incognito: StateFlow<Boolean> = incognitoManager.enabled

    private val period get() = incognitoManager.period.value
    private var activePeriod: ReadingPeriod? = null
    private var registering: Registration? = null

    /** Only a public gesture can start registration. Keep its last input until Room catches up. */
    private class Registration(val page: ReaderContent, val period: ReadingPeriod) {
        var position: ReaderPosition? = null
        var viewport: AndroidViewportV1? = null
        var writer: ReadingStateSession? = null
    }

    private val latestPlace = LatestPlace(
        scope = viewModelScope,
        // In Incognito nothing from outside moves the page.
        canFetch = { !incognitoManager.enabled.value && syncRunner.canFetch },
        sinceFetch = { syncRunner.sinceFetch },
        fetch = { syncRunner.latest() },
    )
    private var asked: LatestPlace.Asked? = null
    private var continued: ContinuedOpening? = null

    /** The open chapter was finished on another device while it opened. */
    private val finishedElsewhere = MutableStateFlow(false)
    /** The open chapter opened at a place from another device, and the reader has not moved since. */
    private val openedElsewhere = MutableStateFlow(false)
    private val otherChapter = MutableStateFlow<ReaderOffer.OtherChapter?>(null)
    private val returnChapter = MutableStateFlow<ReaderOffer.ReturnChapter?>(null)
    private val _jump = MutableStateFlow<ReaderJump?>(null)
    /** Where the reader asked the page to go. */
    internal val jump: StateFlow<ReaderJump?> = _jump.asStateFlow()
    private val progressWriter: ReaderProgressWriter = ReaderProgressWriter(persistenceScope, onFailure = ::positionSaveFailed) { position ->
        checkpoints.flush()
        val checkpoint = position.checkpoint
        if (checkpoint != null && checkpoints.isRevoked(checkpoint)) {
            if (_content.value?.checkpoint === checkpoint) _positionMessage.value = ReaderPositionMessage.RELOAD
        } else {
            acceptedReading.save { chapterDao.setReadAnchor(position.chapterId, position.fraction, position.anchorIndex, position.anchorOffset) }
        }
        positionSaved()
    }
    private val activeChapterGuard: ActiveChapterGuard = ActiveChapterGuard(activeReaderTracker, persistenceScope) {
        progressWriter.awaitIdle()
        checkpoints.flush()
    }

    val currentChapter: StateFlow<ChapterEntity?> = combine(_chapters, _currentIndex, livePosition) { chapters, idx, position ->
        chapters.getOrNull(idx)?.withReaderPosition(position)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /**
     * Chapter percentage shown in the reader top bar. Uses the live viewport position while the
     * reader is scrolling (so reaching the end shows 100% before the async read mark lands), and
     * applies the shared unread-finished rule otherwise.
     */
    val chapterPercent: StateFlow<Int> = combine(_chapters, _currentIndex, livePosition, privatePosition) { chapters, idx, position, local ->
        readerChapterPercent(chapters.getOrNull(idx), local ?: position)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val hasPrev: StateFlow<Boolean> = combine(_chapters, _currentIndex) { _, idx ->
        idx > 0
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val hasNext: StateFlow<Boolean> = combine(_chapters, _currentIndex) { chapters, idx ->
        idx >= 0 && idx < chapters.size - 1
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val _content = MutableStateFlow<ReaderContent?>(null)
    internal val content: StateFlow<ReaderContent?> = _content.asStateFlow()
    private val loadedPages get() = _content.value?.pages.orEmpty()
    private var loadPagesJob: Job? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    private val keptPlace = currentChapter.map { it?.id }.distinctUntilChanged()
        .flatMapLatest { id -> if (id == null) flowOf(null) else readingPlaceDao.offer(id) }

    private val shownChapter = combine(currentChapter, _content) { chapter, content ->
        chapter?.takeIf { it.id == content?.chapterId }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val latestNovelHistory = currentChapter
        .map { it?.novelId }
        .distinctUntilChanged()
        .flatMapLatest { id -> if (id == null) flowOf(null) else readingHistoryDao.latestForNovel(id) }

    private val syncTick = syncRunner.synced.scan(0L) { count, _ -> count + 1L }

    // Recompute only when the open chapter, finished-elsewhere status, sync state, or novel history changes
    // — never on scroll frames (livePosition updates).
    private val finishedIsImmediateNext: StateFlow<Boolean> = combine(
        combine(_chapters, _currentIndex, _content) { chapters, idx, content ->
            chapters.getOrNull(idx)?.takeIf { it.id == content?.chapterId }
        },
        keptPlace,
        finishedElsewhere,
        incognitoManager.enabled,
        combine(syncTick, latestNovelHistory, ::Pair),
    ) { chapter, kept, finished, incognito, (tick, history) ->
        val active = chapter?.takeIf { hasFinishedElsewhereSignal(it, kept, finished, incognito) }
        if (active == null) null else Triple(active.id, tick, history?.chapterUrl to history?.openedAt)
    }
        .distinctUntilChanged()
        .map { trigger ->
            val chapterId = trigger?.first ?: return@map true
            val chapter = _chapters.value.firstOrNull { it.id == chapterId } ?: return@map true
            val (freshChapters, target) = resolveFinishedElsewhereTarget(chapter) ?: return@map true
            val currentIdx = freshChapters.indexOfFirst { it.id == chapter.id }
            currentIdx >= 0 && target == currentIdx + 1
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    private val hiddenLocked = combine(hiddenShelf, hiddenCategories.isUnlocked) { hidden, unlocked ->
        hidden == true && !unlocked
    }

    /** What there is to say of the account's other devices, or a lookback to an earlier chapter. */
    internal val offer: StateFlow<ReaderOffer?> = combine(
        // Only of a chapter whose page shows.
        shownChapter,
        keptPlace,
        combine(hasNext, finishedIsImmediateNext, ::Pair),
        combine(incognitoManager.enabled, hiddenLocked, ::Pair),
        combine(finishedElsewhere, openedElsewhere, otherChapter, returnChapter) { finished, opened, other, back ->
            OfferSignals(finished, opened, other, back)
        },
    ) { chapter, kept, (next, immediateNext), (incognito, locked), signals ->
        if (_readOnlyChapter.value != null) null else readerOffer(
            chapter, kept, signals.finished, signals.opened, signals.other, next, incognito,
            System.currentTimeMillis(), immediateNext, signals.returnTo, locked,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    // Per-novel text alignment + the novel's language (for AUTO direction).
    // Loaded with the chapter list; the setter persists on the novel row.
    private var novelIdForAlign = -1L
    private val _textAlign = MutableStateFlow(ReaderTextAlign.AUTO)
    val textAlign: StateFlow<ReaderTextAlign> = _textAlign.asStateFlow()
    private val _novelLanguage = MutableStateFlow<Language?>(null)
    val novelLanguage: StateFlow<Language?> = _novelLanguage.asStateFlow()

    fun setTextAlign(value: ReaderTextAlign) {
        _textAlign.value = value
        val id = novelIdForAlign
        if (id > 0L) viewModelScope.launch { novelDao.updateReaderTextAlign(id, value.ordinal) }
    }

    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _error = MutableStateFlow<ReaderLoadError?>(null)
    internal val error: StateFlow<ReaderLoadError?> = _error.asStateFlow()

    val markAsReadStrategy: StateFlow<MarkAsReadStrategy> =
        readerPreferences.markAsReadStrategy.stateIn(viewModelScope)
    val markAsReadThreshold: StateFlow<Int> = readerPreferences.markAsReadThreshold.stateIn(viewModelScope)
    val markAsReadParagraphsFromEnd: StateFlow<Int> =
        readerPreferences.markAsReadParagraphsFromEnd.stateIn(viewModelScope)
    val fontSize: StateFlow<Int> = readerPreferences.fontSize.stateIn(viewModelScope)
    val lineHeightTimes10: StateFlow<Int> = readerPreferences.lineHeightTimes10.stateIn(viewModelScope)
    val paragraphSpacing: StateFlow<Int> = readerPreferences.paragraphSpacing.stateIn(viewModelScope)
    val readerFont: StateFlow<ReaderFont> = readerPreferences.readerFont.stateIn(viewModelScope)
    val colorTheme: StateFlow<ReaderColorTheme?> = readerPreferences.colorTheme.stateIn(viewModelScope)
    val orientation: StateFlow<ReaderOrientation> = readerPreferences.orientation.stateIn(viewModelScope)
    val hideNotificationBar: StateFlow<Boolean> = readerPreferences.hideNotificationBar.stateIn(viewModelScope)
    val hideInlineImages: StateFlow<Boolean> = readerPreferences.hideInlineImages.stateIn(viewModelScope)
    val showChapterProgressPercent: StateFlow<Boolean> =
        readerPreferences.showChapterProgressPercent.stateIn(viewModelScope)
    val showNovelProgressPercent: StateFlow<Boolean> =
        readerPreferences.showNovelProgressPercent.stateIn(viewModelScope)
    val grimoireEasterEggEnabled: StateFlow<Boolean> =
        readerPreferences.grimoireEasterEggEnabled.stateIn(viewModelScope)

    /**
     * Fraction (0..1) of chapters in the current chapter's novel that are marked read. Computed
     * by chapter count from the existing [ChapterDao.getStatsForNovel] query. Honors the library's
     * "Include locked chapters in totals" preference so the in-reader novel % matches what the
     * library row shows for the same novel.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val novelProgress: StateFlow<Float> = currentChapter
        .filterNotNull()
        .distinctUntilChangedBy { it.novelId }
        .flatMapLatest { chapter ->
            combine(chapterDao.getStatsForNovel(chapter.novelId), libraryPreferences.includeLockedInTotals.changes()) { stats, includeLocked ->
                if (stats == null) return@combine 0f
                val denom = stats.effectiveTotal(includeLocked)
                if (denom <= 0) 0f else stats.readCount.toFloat() / denom
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0f)

    private val _revealedImageUrls = MutableStateFlow<Set<String>>(emptySet())
    val revealedImageUrls: StateFlow<Set<String>> = _revealedImageUrls.asStateFlow()

    fun toggleImageReveal(url: String) {
        _revealedImageUrls.update { if (url in it) it - url else it + url }
    }

    fun revealAllImagesInCurrentChapter() {
        val urls = loadedPages.mapNotNull { it.imageUrl }
        if (urls.isEmpty()) return
        _revealedImageUrls.update { it + urls }
    }

    fun hideAllImagesInCurrentChapter() {
        val urls = loadedPages.mapNotNull { it.imageUrl }.toSet()
        if (urls.isEmpty()) return
        _revealedImageUrls.update { it - urls }
    }

    /** Raw read-aloud playback state, shared across the whole app. */
    val ttsState: StateFlow<TtsPlaybackState> = ttsController.state

    val ttsNowPlaying = ttsController.nowPlaying

    /** [NovelPage.index] of the paragraph TTS is speaking in this chapter, else null. */
    val ttsSpokenPageIndex: StateFlow<Int?> = combine(
        ttsController.state, ttsController.nowPlaying, ttsController.progress, currentChapter,
    ) { state, nowPlaying, progress, chapter ->
        val active = state == TtsPlaybackState.PLAYING || state == TtsPlaybackState.PAUSED
        if (active && nowPlaying != null && chapter != null &&
            nowPlaying.matches(pkg, chapter) && progress.currentPageIndex >= 0
        ) {
            progress.currentPageIndex
        } else {
            null
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val ttsFailure: StateFlow<TtsFailure?> = ttsController.failure
    internal val ttsCompletionNotice = ttsController.completionNotice

    val ttsEnabled: StateFlow<Boolean> = ttsPreferences.enabled.stateIn(viewModelScope)
    val ttsEngine: StateFlow<TtsEngineType> = ttsPreferences.engine.stateIn(viewModelScope)
    val ttsSpeechRate: StateFlow<Int> = ttsPreferences.speechRate.stateIn(viewModelScope)
    val ttsPitch: StateFlow<Int> = ttsPreferences.pitch.stateIn(viewModelScope)
    val ttsAutoAdvance: StateFlow<Boolean> = ttsPreferences.autoAdvance.stateIn(viewModelScope)

    init {
        activeReaderTracker.openBook(novelUrl)
        viewModelScope.launch {
            incognitoManager.period.drop(1).collect {
                // Finish public input already accepted by the debouncer. Private input never enters it.
                flushProgress()
                privatePosition.value = null
                returnChapter.value = null
                shownWhole.answer()
                continued?.leftForOther()
                continued = null
                visualWriter.setTarget(null)
                registering = null
                activePeriod = null
            }
        }
        openInitialChapter()
        // The page marks a chapter read that was finished elsewhere. Its place stays.
        viewModelScope.launch {
            combine(currentChapter, _content, keptPlace, finishedElsewhere, incognitoManager.enabled) { chapter, content, kept, finished, incognito ->
                chapter?.id?.takeIf { it == content?.chapterId && !chapter.read && isFinishedElsewhere(chapter, kept, finished, incognito, System.currentTimeMillis()) }
            }.collect { id ->
                if (id != null) _chapters.update { list -> list.map { if (it.id == id) it.copy(read = true) else it } }
            }
        }
        // While read-aloud goes on, the place is where the voice is, in the database and here.
        viewModelScope.launch {
            ttsController.savedPlaces.collect { place ->
                livePosition.update { it?.takeIf { live -> live.chapterId != place.chapterId } }
                _chapters.update { list -> list.map { if (it.id == place.chapterId) it.at(place) else it } }
            }
        }
        // Keep the reader in sync when TTS auto-advances or skips chapters.
        viewModelScope.launch {
            ttsController.chapterContent.drop(1).collect { content ->
                content ?: return@collect
                if (ttsController.state.value == TtsPlaybackState.IDLE) return@collect
                val index = content.readerChapterIndex(pkg, _chapters.value)
                if (index >= 0 && index != _currentIndex.value) {
                    flushProgress()
                    _currentIndex.value = index
                    onChapterChanged(_chapters.value[index])
                    loadPages(preloaded = content)
                }
            }
        }
    }

    internal val bookUrl get() = completionNovelKey?.url ?: novelUrl
    internal val bookSourceId get() = completionNovelKey?.sourceId ?: 0L

    fun retryLoad() {
        if (leaving || _isLoading.value) return
        if (_readOnlyChapter.value != null) return loadPages()
        retryReaderLoad(_error.value, ::openInitialChapter, ::loadPages)
    }

    private var shelfObserver: Job? = null

    private fun openInitialChapter() {
        _isLoading.value = true
        _error.value = null
        val entered = period
        viewModelScope.launch {
            val book = if (navNovelId != null) {
                novelDao.catalogBook(navNovelId)
            } else {
                val sourceId = if (pkg == LOCAL_PKG) LOCAL_SOURCE_ID else sourceIdFor(pkg)
                novelDao.catalogBook(sourceId, novelUrl)
            }
            // A retry may now find a different edition. Observe only its current shelf.
            shelfObserver?.cancel()
            val novel = book?.novel
            websiteBook.value = novel?.id ?: -1L
            if (book != null) {
                _hiddenShelf.value = book.hidden
                shelfObserver = viewModelScope.launch {
                    novelDao.observeHidden(book.novel.id).collect { _hiddenShelf.value = it }
                }
                if (book.hidden) {
                    combine(hiddenShelf, hiddenCategories.isUnlocked) { hidden, open -> hidden == false || hidden == true && open }.first { it }
                }
            }
            completionNovelKey = novel?.let { NovelKey(it.sourceId, it.url) }
            // No page may hold an address that the book is about to leave.
            if (novel != null && novel.sourceId != LOCAL_SOURCE_ID) sourceBooks.moveForReader(novel.id)
            // Look in the current edition. Only metadata is needed until loadPages reads the body.
            val chapters = novel?.let { access.openingChapters(it.id, bookImporter) }.orEmpty()
            var chapterId = initialChapterId
            if (novel != null && chapters.none { it.url == initialChapterUrl }) {
                val now = sourceBooks.addressNow(novel.id, novel.url, initialChapterUrl)
                    ?: chapters.firstOrNull { it.id == chapterId && hasLastingAddress(it.url) }?.url
                if (now != null) {
                    initialChapterUrl = now
                    // Of two numbers for one chapter only one row was left.
                    chapterId = chapterId?.takeIf { id -> chapters.any { it.id == id } }
                }
            }
            val target = readerTarget(chapters, initialChapterUrl, chapterId)
            if (novel == null || target == null) {
                // A stale selection must never open a surviving sibling. Ordinary missing
                // addresses keep their retry and open-book actions.
                if (initialChapterId != null && (savedStateHandle.get<Boolean>(READ_ONLY) == true ||
                        chapters.any { it.url == initialChapterUrl })) {
                    _copyMissing.value = true
                    return@launch
                }
                _error.value = ReaderLoadError.CHAPTER_MISSING
                _isLoading.value = false
                return@launch
            }
            val index = target.index
            val chapter = chapters[index]
            novelIdForAlign = novel.id
            _textAlign.value = ReaderTextAlign.entries.getOrElse(novel.readerTextAlign) { ReaderTextAlign.AUTO }
            _novelLanguage.value = novel.language?.let { ContentLanguages.parse(it) }
            val local = target.readOnly || savedStateHandle.get<Boolean>(READ_ONLY) == true ||
                chapterDao.restricted(chapter.novelId, chapter.url)
            if (local && (initialChapterId == null || chapter.locked)) {
                _copyMissing.value = true
                return@launch
            }
            if (local) isolate(chapter)
            // Only a successful lookup can start a continued opening. Failed tries leave no history.
            if (!local && entered.canRecordIn(period) && savedStateHandle.get<Boolean>(CONTINUED) == true) {
                continued = ContinuedOpening(incognitoManager.enabled::value) { private ->
                    savedStateHandle[CONTINUED] = false
                    recordOpening(private) { chapter }
                }
                if (savedStateHandle.get<String>(KNOWN_OPENING) == null) {
                    savedStateHandle[KNOWN_OPENING] = openedLast()?.hlc?.toString().orEmpty()
                }
            }
            if (!local) {
                val fromContinue = savedStateHandle.get<Boolean>(CONTINUED) == true
                returnChapter.value = if (!fromContinue && !period.incognito) {
                    val previous = readingHistoryDao.latestForNovel(novel.id).first()
                    lookbackReturnChapter(
                        chapters = chapters,
                        openedIndex = index,
                        previousId = previous?.chapterId,
                        previousUrl = previous?.chapterUrl,
                        fromContinue = false,
                        incognito = period.incognito,
                    )
                } else null
                _chapters.value = chapters
                _currentIndex.value = index
            }
            loadPages()
            if (!local) offerOtherChapter()
            if (entered.canRecordIn(period)) trackReaderOpened()
        }
    }

    /**
     * Fires once per reader open, tagged with the source it was opened on. Awaits the
     * extension scan so the label resolves (the list can be empty this early). Anonymous
     * by design — source identity only, never the novel title. Dropped unless opted in.
     */
    private suspend fun trackReaderOpened() {
        extensionManager.awaitReady()
        val loaded = extensionManager.extensions.value.firstOrNull { it.info.packageName == pkg }
        analytics.track(
            io.grimoire.app.data.analytics.AnalyticsEvent.READER_OPENED,
            mapOf(
                "source_id" to (loaded?.id ?: sourceIdFor(pkg)).toString(),
                "source" to (loaded?.info?.label ?: if (pkg == LOCAL_PKG) "Local" else "Unknown"),
                "source_type" to if (pkg == LOCAL_PKG) "local" else "extension",
            ),
        )
    }

    /**
     * The reader asked to continue. If another device had opened a later chapter that this one
     * had not heard of, it is offered, also when the answer comes after the page.
     */
    private fun offerOtherChapter() {
        val continued = continued ?: return
        val opened = _chapters.value.getOrNull(_currentIndex.value)?.id
        val asked = asked?.job
        viewModelScope.launch {
            asked?.join()
            val latest = openedLast()?.takeIf { it.hlc.toString() != savedStateHandle.get<String>(KNOWN_OPENING) }
            val chapters = _chapters.value
            val chapter = latest?.let {
                withContext(Dispatchers.Default) { chapters.singleOrNull { SyncIds.chapterId(latest.novelId, it.url) == latest.chapterId } }
            }?.takeIf { it.id != opened && _chapters.value.getOrNull(_currentIndex.value)?.id == opened && chapterDao.hasOwnLink(it) }
            if (chapter != null) otherChapter.value = ReaderOffer.OtherChapter(chapter.id, chapter.name)
            continued.looked(offered = chapter != null)
        }
    }

    private suspend fun openedLast(): SyncRecord.Resume? =
        completionNovelKey?.let { syncRunner.openedElsewhere(it.sourceId, it.url) }

    private suspend fun resolveFinishedElsewhereTarget(chapter: ChapterEntity): Pair<List<ChapterEntity>, Int>? {
        val freshChapters = chapterDao.getChapterMetadataOnce(chapter.novelId).filter { it.url.isNotBlank() }
        val key = completionNovelKey ?: novelDao.getById(chapter.novelId)?.let { NovelKey(it.sourceId, it.url) }
        val synced = key?.let { syncRunner.resumeTargetFor(it.sourceId, it.url) }
        val history = readingHistoryDao.latestForNovel(chapter.novelId).first()
        val resume = key?.let {
            resolveResume(
                sourceId = it.sourceId,
                novelUrl = it.url,
                chapters = freshChapters,
                latestHistoryChapterUrl = history?.chapterUrl,
                latestHistoryOpenedAt = history?.openedAt, latestHistoryChapterId = history?.chapterId,
                syncedResume = synced?.resume,
                preferSyncedResume = synced?.preferOverHistory == true,
                fallbackSyncedChapterUrl = synced?.fallbackChapterUrl,
                fallbackSyncedOpenedAt = synced?.fallbackOpenedAt,
                timing = resets.times(it.sourceId, it.url, freshChapters),
            )
        }
        val target = selectChapterAfterFinishedElsewhere(freshChapters, chapter.id, resume) ?: return null
        return freshChapters to target
    }

    /** Goes where the offer says. An ordinary move: it is saved and sent as one. */
    internal fun acceptOffer() {
        if (leaving || period.incognito) return
        when (val offer = offer.value) {
            is ReaderOffer.Further -> {
                val content = _content.value ?: return
                _jump.value = ReaderPage.opening(content.projection, own = null, offer.fraction)?.let { ReaderJump(it, offer.fraction) }
                forgetOffer()
            }
            is ReaderOffer.Finished -> {
                val current = _chapters.value.getOrNull(_currentIndex.value) ?: return
                forgetOffer()
                viewModelScope.launch {
                    if (leaving) return@launch
                    val (freshChapters, targetIndex) = resolveFinishedElsewhereTarget(current) ?: return@launch
                    if (leaving || _chapters.value.getOrNull(_currentIndex.value)?.id != current.id) return@launch
                    val targetChapter = freshChapters.getOrNull(targetIndex) ?: return@launch
                    savedStateHandle[CONTINUED] = false
                    continued?.leftForOther()
                    continued = null
                    flushProgress()
                    _chapters.value = freshChapters
                    _currentIndex.value = targetIndex
                    onChapterChanged(targetChapter)
                    loadPages()
                }
            }
            is ReaderOffer.OtherChapter -> {
                val index = _chapters.value.indexOfFirst { it.id == offer.chapterId }
                if (index < 0) return dismissOffer()
                savedStateHandle[CONTINUED] = false
                continued?.leftForOther()
                continued = null
                returnChapter.value = null
                leaveShownWhole()
                flushProgress()
                _currentIndex.value = index
                onChapterChanged(_chapters.value[index])
                loadPages()
            }
            is ReaderOffer.ReturnChapter -> {
                val index = _chapters.value.indexOfFirst { it.id == offer.chapterId }
                returnChapter.value = null
                if (index < 0) return
                leaveShownWhole()
                flushProgress()
                _currentIndex.value = index
                onChapterChanged(_chapters.value[index])
                loadPages()
            }
            ReaderOffer.Opened, null -> Unit
        }
    }

    internal fun jumped() { _jump.value = null }

    internal fun dismissOffer() {
        if (period.incognito) return
        when (offer.value) {
            ReaderOffer.Opened -> openedElsewhere.value = false
            is ReaderOffer.OtherChapter -> {
                otherChapter.value = null
                continued?.chosen()
            }
            is ReaderOffer.ReturnChapter -> returnChapter.value = null
            else -> forgetOffer()
        }
    }

    private fun forgetOffer() {
        finishedElsewhere.value = false
        val id = _chapters.value.getOrNull(_currentIndex.value)?.id ?: return
        persistenceScope.launch { readingPlaceDao.forget(id) }
    }

    /** Updates process-death restore state and retires any initial Continue gate on chapter switch. */
    private fun onChapterChanged(chapter: ChapterEntity) {
        if (period.incognito) return
        savedStateHandle["chapterUrl"] = chapter.url
        savedStateHandle["chapterId"] = chapter.id
        val active = continued ?: return
        savedStateHandle[CONTINUED] = false
        if (_content.value?.hasShownContent == true) active.chosen() else active.leftForOther()
        continued = null
    }

    /** Records reading history and last-read time once the chapter's text or image is shown. */
    private fun onChapterShown(shown: ChapterEntity, preloaded: Boolean) {
        if (activePeriod?.canRecordIn(period) != true) return
        val active = continued
        if (active != null && shown.url == initialChapterUrl) {
            active.shown()
        } else if (!preloaded) {
            recordOpening { shown }
        }
        viewModelScope.launch { novelDao.updateLastReadAt(shown.novelId, System.currentTimeMillis()) }
    }

    /**
     * Capture privacy and time before resolving metadata or loading the chapter body.
     * The history owner runs the accepted event in order with history deletion and clear.
     */
    private fun recordOpening(private: Boolean = incognitoManager.enabled.value, chapter: suspend () -> ChapterEntity?) {
        openedHistory.open(pkg, private, System.currentTimeMillis(), chapter)
    }

    private suspend fun resumeRecording(request: Registration) {
        val page = request.page
        fun current() = !leaving && registering === request && page === _content.value && request.period.canRecordIn(period)
        try {
            val key = page.projection.document?.key ?: return
            val loaded = page.loaded ?: return
            val observation = chapterLoader.observeCurrent(key, loaded)
            if (!current()) return
            if (observation == null) {
                _positionMessage.value = ReaderPositionMessage.RELOAD
                return
            }
            val load = checkpoints.open(page.projection, observation, null)
            if (!current()) return
            page.resumeRecording(observation, load)
            checkpoints.userPosition(load)
            synchronizeVisualWriter()
            if (!current() || !checkpoints.canRecordPosition(load)) return
            val session = visualWriter.authority(page.projection) ?: return
            val chapter = _chapters.value.getOrNull(_currentIndex.value) ?: return
            request.writer = session
            registering = null
            activePeriod = request.period
            onChapterShown(chapter, preloaded = false)
            recordWordCount(chapter, loaded.pages)
            request.position?.let { updateProgress(it.chapterId, it.fraction, it.anchorIndex, it.anchorOffset, page.projection) }
            request.viewport?.let { completeFromVisualInput(session, page.projection, it) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (current()) _positionMessage.value = ReaderPositionMessage.RELOAD
        } finally {
            if (registering === request) registering = null
        }
    }

    private suspend fun canStillRead(chapter: ChapterEntity) =
        !chapter.locked && _readOnlyChapter.value == null && !chapter.sharesAddressIn(_chapters.value) &&
            !chapterDao.restricted(chapter.novelId, chapter.url) &&
            chapterDao.droppedFromOrdinaryBook(chapter.novelId, chapter.id, chapter.url)

    private suspend fun sourcePages(chapter: ChapterEntity, onFetch: () -> Unit): ChapterPageAccess {
        extensionManager.awaitReady()
        currentCoroutineContext().ensureActive()
        val src = source
        val pageSource = src as? PageListSource
        return when {
            src == null -> ChapterPageAccess.Unavailable(ChapterLoadFailure.SOURCE_UNAVAILABLE)
            pageSource == null -> ChapterPageAccess.Unavailable(ChapterLoadFailure.PAGES_UNSUPPORTED)
            else -> ChapterPageAccess.Available {
                check(chapterDao.canFetch(chapter) || canStillRead(chapter))
                onFetch()
                pageSource.getPageList(chapter.toChapter())
            }
        }
    }

    private fun isolate(chapter: ChapterEntity) {
        if (savedStateHandle.get<Long>("chapterId") == chapter.id) savedStateHandle[READ_ONLY] = true
        _readOnlyChapter.value = chapter
        _chapters.value = listOf(chapter)
        _currentIndex.value = 0
    }

    fun loadPages() = loadPages(preloaded = null)

    private fun loadPages(preloaded: TtsChapterContent?) {
        val chapter = _chapters.value.getOrNull(_currentIndex.value) ?: return
        val openingPeriod = period
        activePeriod = null
        registering = null
        privatePosition.value = null
        checkpoints.retire()
        flushProgress()
        // Until the page shows, a place from another device goes to the table and not past it.
        activeChapterGuard.switchTo(null)
        finishedElsewhere.value = false
        openedElsewhere.value = false
        otherChapter.value = null
        _jump.value = null
        loadPagesJob?.cancel()
        _content.value = null
        visualWriter.setTarget(null)
        persistenceScope.launch { synchronizeVisualWriter() }
        _isLoading.value = true
        _error.value = null
        // Next, previous and an accepted offer may also arrive at a shared address.
        if (chapter.sharesAddressIn(_chapters.value)) isolate(chapter)
        this.asked = null
        loadPagesJob = viewModelScope.launch {
            // Without a connection only what a source would fetch fails, not a chapter that is here or a missing source.
            var fromWeb = false
            try {
                progressWriter.flush()?.join()
                if (progressWriter.hasPending()) throw PositionUnsavedException()

                // A download may have completed since the chapter list was loaded.
                val key = requireNotNull(completionKey(chapter))
                check((owners.putIfAbsent(key, chapter.id) ?: chapter.id) == chapter.id)
                suspend fun current(): ChapterEntity? {
                    val book = novelDao.catalogBook(chapter.novelId) ?: return null
                    // A relock can interrupt a retry. Wait for access to the same row.
                    if (book.locked(hiddenCategories.isUnlocked.value)) {
                        combine(novelDao.observeHidden(chapter.novelId), hiddenCategories.isUnlocked) { hidden, open ->
                            hidden != true || open
                        }.first { it }
                    }
                    return chapterDao.atRow(chapter.id, key.novel.sourceId, key.novel.url, chapter.url)
                }
                val before = current() ?: chapter.takeIf { canStillRead(it) }
                if (before == null) {
                    _copyMissing.value = true
                    return@launch
                }
                val local = _readOnlyChapter.value != null || (!chapterDao.hasOwnLink(before) && !canStillRead(before))
                if (local && before.locked) {
                    _copyMissing.value = true
                    return@launch
                }
                if (local) {
                    isolate(before)
                    // A missing copy cannot be fetched. Do not register a download revision for it.
                    if (chapterDao.getContentVersionToken(before.id) == null) {
                        _error.value = ReaderLoadError.NO_SAVED_TEXT
                        return@launch
                    }
                }
                val asked = if (!local && preloaded == null && !playingChapter(chapter)) latestPlace.ask() else null
                this@ReaderViewModel.asked = asked
                val pages = preloaded?.loaded?.takeUnless { local } ?: chapterLoader.load(
                    key, readOnly = openingPeriod.incognito || period.incognito,
                ) {
                    if (local) ChapterPageAccess.Unavailable(ChapterLoadFailure.SOURCE_UNAVAILABLE)
                    else sourcePages(before) { fromWeb = true }
                }
                val loaded = withContext(Dispatchers.IO) {
                    androidReaderContent(chapter.id, key, pages, textOnly = local) { page ->
                        chapterImageStore.localImageUri(before.novelId, before.url, page.index, pages.cacheRevision)
                    }
                }
                asked?.await()
                // From here on the page is the reader's: what still comes is put off, and offered.
                currentCoroutineContext().ensureActive()
                activeChapterGuard.switchTo(chapter.id)
                if (!local) withTimeoutOrNull(APPLIED_MILLIS) { syncRunner.applied() }
                val now = current() ?: chapter.takeIf { !local && canStillRead(it) }
                if (now == null || (!local && !chapterDao.hasOwnLink(now) && !canStillRead(now)) ||
                    (local && !chapterDao.isReadable(now.novelId, now.id, now.url, true))) {
                    _copyMissing.value = true
                    return@launch
                }
                if (local && !loaded.hasShownContent) {
                    _error.value = ReaderLoadError.NO_TEXT
                    return@launch
                }
                val opening = readerOpening(before, now, asked = asked?.job != null)
                val fresh = opening.chapter
                val resetToStart = opening.resetToStart
                val legacyViewport = LegacyReaderViewport(fresh.readAnchorItemIndex, fresh.readAnchorItemOffset).takeIf {
                    !resetToStart && (fresh.readAnchorItemIndex != 0 || fresh.readAnchorItemOffset != 0)
                }
                val prepared = prepareReaderCheckpoint(loaded, checkpoints, legacyViewport, fresh.readProgress, fresh.read,
                    resetToStart = resetToStart, readOnly = !openingPeriod.canRecordIn(period))
                // Some extensions return normally even after cancellation.
                currentCoroutineContext().ensureActive()
                if (_chapters.value.getOrNull(_currentIndex.value)?.id != chapter.id) return@launch
                val shown = if (resetToStart) fresh.copy(readProgress = 0f, readAnchorItemIndex = 0, readAnchorItemOffset = 0) else fresh
                if (shown != chapter && livePosition.value?.chapterId != chapter.id) {
                    _chapters.update { list -> list.map { if (it.id == shown.id) shown else it } }
                }
                openedElsewhere.value = opening.moved
                finishedElsewhere.value = opening.finished
                activePeriod = openingPeriod.takeIf { it.canRecordIn(period) }
                _content.value = prepared
                _positionMessage.value = prepared.notice()
                if (prepared.hasShownContent) onChapterShown(shown, preloaded = preloaded != null)
                if (openingPeriod.canRecordIn(period)) {
                    persistenceScope.launch { synchronizeVisualWriter() }
                    recordWordCount(fresh, loaded.pages)
                }
                if (local) {
                    _isLoading.value = false
                    chapterDao.observeReadable(chapter.novelId, chapter.id, null, true).first { !it }
                    _content.value = null
                    _copyMissing.value = true
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Chapter was not loaded", failure)
                _error.value = readerLoadError(failure, offline = fromWeb && connection.isOffline())
            } finally {
                if (currentCoroutineContext().isActive) _isLoading.value = false
            }
        }
    }

    private fun recordWordCount(chapter: ChapterEntity, pages: List<NovelPage>) {
        val words = pages.sumOf { it.text.countWords() }
        if (words <= 0 || words == chapter.wordCount) return
        viewModelScope.launch { chapterDao.setWordCount(chapter.id, words) }
        _chapters.update { list ->
            list.map { if (it.id == chapter.id) it.copy(wordCount = words) else it }
        }
    }

    fun navigatePrev() {
        if (leaving) return
        if (_currentIndex.value > 0) {
            val previous = _chapters.value.getOrNull(_currentIndex.value)
            val nextIndex = _currentIndex.value - 1
            if (!period.incognito && previous != null) {
                val existingIndex = returnChapter.value?.let { back -> _chapters.value.indexOfFirst { it.id == back.chapterId } } ?: -1
                if (existingIndex <= _currentIndex.value) {
                    returnChapter.value = lookbackReturnChapter(
                        chapters = _chapters.value,
                        openedIndex = nextIndex,
                        previousId = previous.id,
                        previousUrl = previous.url,
                        fromContinue = false,
                        incognito = false,
                    )
                }
            }
            leaveShownWhole()
            flushProgress()
            _currentIndex.value = nextIndex
            _chapters.value.getOrNull(_currentIndex.value)?.let(::onChapterChanged)
            loadPages()
        }
    }

    fun navigateNext() {
        if (leaving) return
        if (_currentIndex.value < _chapters.value.size - 1) {
            flushProgress()
            val chapter = _chapters.value.getOrNull(_currentIndex.value)
            if (!period.incognito && chapter != null && chapter.id == _content.value?.chapterId &&
                !(completionKey(chapter)?.let { requestedCompletion[it]?.second } ?: chapter.read)) {
                completionKey(chapter)?.let { key ->
                    // Finished, wherever the page was. This device still knows the text that was at its top.
                    val end = ReaderPosition(chapter.id, 1f, chapter.readAnchorItemIndex, chapter.readAnchorItemOffset, checkpoint = _content.value?.checkpoint)
                    livePosition.value = end
                    progressWriter.submit(end)
                    submitCompletion(ReadingCompletionInput.Next(key, _content.value?.projection?.document?.key, true, completionTime()), true)
                }
            }
            _currentIndex.value++
            val target = returnChapter.value?.let { back -> _chapters.value.indexOfFirst { it.id == back.chapterId } } ?: -1
            if (target in 0.._currentIndex.value) returnChapter.value = null
            _chapters.value.getOrNull(_currentIndex.value)?.let(::onChapterChanged)
            loadPages()
        }
    }

    fun updateProgress(
        chapterId: Long,
        fraction: Float,
        anchorIndex: Int,
        anchorOffset: Int,
        projection: ReadingProjection,
    ) {
        val chapter = _chapters.value.getOrNull(_currentIndex.value) ?: return
        if (leaving) return
        if (period.incognito) {
            privatePosition.value = captureReaderPosition(chapter.id, _content.value, projection, chapterId, fraction, anchorIndex, anchorOffset)
            return
        }
        if (activePeriod?.canRecordIn(period) != true) {
            registering?.takeIf { it.period.canRecordIn(period) }?.let {
                it.position = captureReaderPosition(chapter.id, it.page, projection, chapterId, fraction, anchorIndex, anchorOffset)
            }
            return
        }
        val checkpoint = _content.value?.checkpoint
        if (checkpoint != null && !checkpoints.canRecordPosition(checkpoint)) return
        val savedFraction = storedPlace(chapter.read, fraction.toDouble()).toFloat()
        val position = captureReaderPosition(chapter.id, _content.value, projection,
            chapterId, savedFraction, anchorIndex, anchorOffset) ?: return
        if (checkpoint != null) {
            checkpoints.capture(checkpoint, anchorIndex)
            // The reader has moved on by hand, so the place that was lost no longer matters.
            if (_positionMessage.value == ReaderPositionMessage.LOST) _positionMessage.value = null
        }
        livePosition.value = position
        returnChapter.value = null
        progressWriter.submit(position)
    }

    /** A fling keeps the writer (or pending registration) of the gesture that began it. */
    internal fun visualInput(projection: ReadingProjection): ((AndroidViewportV1) -> Unit)? {
        if (leaving || period.incognito) return null
        val request = registering
        if (request != null) return { viewport ->
            val session = request.writer
            if (session != null) completeFromVisualInput(session, projection, viewport)
            else if (request === registering) request.viewport = viewport
        }
        val writer = visualWriter.authority(projection) ?: return null
        return { completeFromVisualInput(writer, projection, it) }
    }

    internal fun completeFromVisualInput(
        session: ReadingStateSession,
        projection: ReadingProjection,
        viewport: AndroidViewportV1,
    ) {
        val chapter = _chapters.value.getOrNull(_currentIndex.value) ?: return
        val content = _content.value ?: return
        if (leaving || activePeriod?.canRecordIn(period) != true || chapter.read || chapter.id != content.chapterId ||
            content.checkpoint?.let(checkpoints::canRecordPosition) != true ||
            viewport.total != projection.itemCount) return
        val policy = readerAutomaticPolicy(
            markAsReadStrategy.value, markAsReadThreshold.value, markAsReadParagraphsFromEnd.value,
        )
        val command = visualWriter.capture(session, projection, viewport, policy, completionTime()) ?: return
        completionCommands.acceptAutomatic(command)
        persistenceScope.launch { flushCompletions() }
    }

    private val shownWhole = ShownWhole()

    internal fun chapterShownWhole(projection: ReadingProjection, whole: Boolean) = shownWhole.update(projection, whole)

    /** Before the reader leaves the chapter or the app. Going on to the next chapter marks it anyway. */
    internal fun leaveShownWhole() {
        val content = _content.value ?: return
        val projection = content.projection
        val chapter = _chapters.value.firstOrNull { it.id == content.chapterId } ?: return
        if (leaving || activePeriod?.canRecordIn(period) != true || chapter.read || !shownWhole.counts(projection)) return
        val session = visualWriter.authority(projection) ?: return
        val viewport = AndroidViewportV1.create(0, projection.itemCount - 1, projection.itemCount, 1f) ?: return
        content.checkpoint?.let(checkpoints::userPosition)
        continued?.readWhole()
        updateProgress(chapter.id, viewport.fraction, 0, 0, projection)
        completeFromVisualInput(session, projection, viewport)
    }

    fun flushProgress() {
        livePosition.value?.let { position ->
            _chapters.update { list -> list.map { it.withReaderPosition(position) } }
            livePosition.value = null
        }
        progressWriter.flush()
    }

    override fun onCleared() {
        cleared = true
        leaveShownWhole()
        continued?.closed()
        leaving = true
        wordCounts.cancel()
        visualWriter.setTarget(null)
        checkpoints.retire()
        flushProgress()
        persistenceScope.launch { flushCompletions() }
        persistenceScope.launch { try { checkpoints.flush() } catch (failure: Exception) { positionSaveFailed(failure) } }
        activeChapterGuard.switchTo(null)
        // Finish queued writes after viewModelScope is cancelled, then release this scope.
        persistenceJob.complete()
        activeReaderTracker.closeBook(novelUrl)
        super.onCleared()
    }

    private fun playingChapter(chapter: ChapterEntity): Boolean =
        ttsController.nowPlaying.value.activeFor(pkg, chapter, ttsController.state.value)

    fun userPosition(projection: ReadingProjection) {
        val page = _content.value ?: return
        if (leaving || page.projection !== projection || period.incognito) return
        if (activePeriod?.canRecordIn(period) != true) {
            if (registering == null) {
                val request = Registration(page, period)
                registering = request
                viewModelScope.launch { resumeRecording(request) }
            }
            return
        }
        openedElsewhere.value = false
        returnChapter.value = null
        if (!leaving) continued?.moved()
        if (!leaving && _content.value?.projection === projection) _content.value?.checkpoint?.let(checkpoints::userPosition)
    }

    private fun positionSaveFailed(failure: Exception) {
        if (failure is CancellationException) throw failure
        Log.w(TAG, "Reading position was not saved", failure)
        if (!positionErrorDismissed) _positionUnsaved.value = true
    }

    private fun positionSaved() {
        positionErrorDismissed = false
        _positionUnsaved.value = false
    }

    fun dismissPositionSaveError() {
        positionErrorDismissed = true
        _positionUnsaved.value = false
    }

    fun dismissPositionMessage() { _positionMessage.value = null }

    fun retryPositionSave() {
        positionErrorDismissed = false
        persistenceScope.launch {
            try {
                progressWriter.flush()?.join()
                checkpoints.flush()
                if (!progressWriter.hasPending()) positionSaved()
                _content.value?.checkpoint?.takeIf(checkpoints::isRevoked)?.let { _positionMessage.value = ReaderPositionMessage.RELOAD }
            } catch (failure: Exception) { positionSaveFailed(failure) }
        }
    }

    /**
     * Explicit back navigation waits for confirmation. A failed write keeps this reader and its
     * pending captures, and raises [exitBlocked] for the reader to choose.
     */
    suspend fun flushForExit(): Boolean {
        if (leaving) return false
        leaveShownWhole()
        leaving = true
        _exitBlocked.value = false
        val load = _content.value?.checkpoint
        checkpoints.retire()
        val saved = saveBeforeExit(
            save = {
                flushCompletions()
                flushProgress()
                progressWriter.flush()?.join()
                checkpoints.flush()
                if (!progressWriter.hasPending() && !completionUnsaved) {
                    visualWriter.setTarget(null)
                    synchronizeVisualWriter()
                }
                !progressWriter.hasPending() && !completionUnsaved && _completionNotice.value != CompletionSaveNotice.SAVE_FAILED
            },
            onFailure = ::positionSaveFailed,
            resume = { resumeAfterFailedExit(load) },
        )
        if (!saved) _exitBlocked.value = true
        return saved
    }

    /** The reader stays open, with what is unsaved still pending. */
    fun stayInReader() { _exitBlocked.value = false }

    private fun resumeAfterFailedExit(load: ReaderCheckpointLoad?) {
        if (cleared) return
        leaving = false
        load?.let(checkpoints::resume)
        persistenceScope.launch { synchronizeVisualWriter() }
    }

    fun toggleRead() {
        if (leaving) return
        val chapter = _chapters.value.getOrNull(_currentIndex.value) ?: return
        val key = completionKey(chapter) ?: return
        val next = !(requestedCompletion[key]?.second ?: chapter.read)
        finishedElsewhere.value = false
        shownWhole.answer()
        submitCompletion(if (next) ReadingCompletionInput.MarkRead(key, completionTime()) else ReadingCompletionInput.MarkUnread(key), next)
    }

    private fun completionKey(chapter: ChapterEntity): ChapterKey? = completionNovelKey
        ?.takeIf { chapter.novelId == novelIdForAlign && chapter.url.isNotBlank() }?.let { ChapterKey(it, chapter.url) }

    // Preserve the legacy SQL clock precision, captured when input is accepted, not on retry.
    private fun completionTime(): Long = (System.currentTimeMillis() / 1000) * 1000

    private fun submitCompletion(input: ReadingCompletionInput, desired: Boolean) {
        if (leaving) return
        val accepted = completionCommands.accept(input)
        requestedCompletion[input.key] = accepted to desired
        if (_content.value?.projection?.document?.key == input.key) visualWriter.setTarget(null)
        persistenceScope.launch { flushCompletions() }
    }

    private val completionFlushMutex = Mutex()

    private suspend fun flushCompletions(): Unit = completionFlushMutex.withLock {
        var notice: CompletionSaveNotice? = null
        var unsaved = false
        completionCommands.deliverReaderCompletions { attempt ->
            when (val outcome = attempt.outcome) {
                is ReadingCommandOutcome.Failed -> if (attempt.accepted !in awaitingWordCount) {
                    Log.w(TAG, "Read status was not saved", outcome.cause)
                    unsaved = true
                    notice = CompletionSaveNotice.SAVE_FAILED
                }
                ReadingCommandOutcome.Missing -> if (notice == null) notice = CompletionSaveNotice.CHANGED
                is ReadingCommandOutcome.Saved -> {
                    val confirmation = outcome.save.confirmation
                    val visual = attempt.accepted.input as? ReadingCompletionInput.Visual
                    val rejection = (confirmation as? ReadingStateConfirmation.NotApplied)?.reason
                    if (visual != null && rejection == ReadingStateRejection.STALE)
                        visualWriter.invalidate(visual.evidence.loadId)
                    if (outcome.save.current == null && notice == null) notice = CompletionSaveNotice.CHANGED
                    when (val words = outcome.save.wordCount) {
                        is ReadingWordCountOutcome.Failed -> {
                            Log.w(TAG, "Word counts were not updated", words.cause)
                            awaitingWordCount += attempt.accepted
                        }
                        else -> awaitingWordCount -= attempt.accepted
                    }
                    val expiredVisual = visual != null &&
                        (rejection == ReadingStateRejection.STALE || rejection == ReadingStateRejection.INELIGIBLE)
                    if (notice == null && rejection != null && rejection != ReadingStateRejection.NO_CHANGE && !expiredVisual)
                        notice = CompletionSaveNotice.CHANGED
                    if (completionCommands.isLatest(attempt.accepted)) outcome.save.current?.let { current ->
                        val isRead = current.status == ReadStatus.READ
                        val isNext = attempt.accepted.input is ReadingCompletionInput.Next
                        val live = livePosition.value
                        var promote: ReaderPosition? = null
                        _chapters.update { list -> list.map { ch ->
                            if (completionKey(ch) == current.key) {
                                val liveForThis = live?.takeIf { it.chapterId == ch.id }
                                val currentFraction = liveForThis?.fraction ?: ch.readProgress
                                val atEnd = !period.incognito && shouldPromoteCompletedEnd(currentFraction, isRead, isNext)
                                val nextProgress = if (atEnd) 1f else ch.readProgress
                                if (atEnd && !isNext && currentFraction < 1f) {
                                    promote = ReaderPosition(
                                        ch.id, 1f,
                                        liveForThis?.anchorIndex ?: ch.readAnchorItemIndex,
                                        liveForThis?.anchorOffset ?: ch.readAnchorItemOffset,
                                        liveForThis?.contentAnchor,
                                        liveForThis?.checkpoint ?: _content.value?.takeIf { it.chapterId == ch.id }?.checkpoint,
                                    )
                                }
                                ch.copy(read = isRead, firstReadAt = current.firstReadAt, readProgress = nextProgress)
                            } else ch
                        } }
                        promote?.let { end ->
                            if (livePosition.value?.chapterId == end.chapterId) livePosition.value = end
                            progressWriter.submit(end)
                            if (leaving) progressWriter.flush()?.join()
                        }
                    }
                }
            }
            if (requestedCompletion[attempt.accepted.input.key]?.first === attempt.accepted &&
                attempt.outcome !is ReadingCommandOutcome.Failed)
                requestedCompletion.remove(attempt.accepted.input.key)
        }
        completionUnsaved = unsaved
        // The action itself is saved. Statistics that are behind are caught up without a word.
        if (awaitingWordCount.isEmpty()) wordCounts.reset() else if (!cleared) wordCounts.schedule()
        _completionNotice.value = notice ?: _completionNotice.value.takeIf { it == CompletionSaveNotice.CHANGED }
        synchronizeVisualWriter()
    }

    private suspend fun synchronizeVisualWriter() {
        if (!leaving) {
            val content = _content.value
            val key = content?.projection?.document?.key
            visualWriter.setTarget(content?.takeIf { !period.incognito && key != null && key !in requestedCompletion })
        }
        try {
            visualWriter.synchronize(register = !leaving && !period.incognito)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "The reading session was not updated", failure)
            _completionNotice.value = CompletionSaveNotice.SAVE_FAILED
        }
    }

    fun dismissCompletionError() { _completionNotice.value = null }

    fun retryCompletionSave() = persistenceScope.launch { flushCompletions() }

    fun setFontSize(sp: Int) = viewModelScope.launch {
        readerPreferences.fontSize.set(sp.coerceIn(12, 32))
    }

    fun setLineHeight(times10: Int) = viewModelScope.launch {
        readerPreferences.lineHeightTimes10.set(times10.coerceIn(10, 30))
    }

    fun setParagraphSpacing(dp: Int) = viewModelScope.launch {
        readerPreferences.paragraphSpacing.set(dp.coerceIn(0, 32))
    }

    fun setReaderFont(font: ReaderFont) = viewModelScope.launch {
        readerPreferences.readerFont.set(font)
    }

    fun setColorTheme(theme: ReaderColorTheme) = viewModelScope.launch {
        readerPreferences.colorTheme.set(theme)
    }

    /** Starts reading the current chapter aloud, or pauses, resumes or cancels the start of it. */
    fun toggleTts() {
        if (_readOnlyChapter.value != null) return
        val chapter = _chapters.value.getOrNull(_currentIndex.value) ?: return
        if (playingChapter(chapter)) {
            ttsController.togglePlayPause()
        } else {
            // Reading aloud begins where the page is now, and is a choice for this chapter.
            flushProgress()
            continued?.chosen()
            ttsController.play(
                pkg = pkg,
                novelId = chapter.novelId,
                chapterUrl = chapter.url,
                chapters = _chapters.value,
                startIndex = _currentIndex.value,
                input = _content.value?.takeIf { it.chapterId == chapter.id }?.let { content ->
                    content.loaded?.let { TtsChapterInput(it, content.pages, content.projection.document) }
                },
            )
        }
    }

    fun stopTts() {
        val chapter = _chapters.value.getOrNull(_currentIndex.value) ?: return
        if (playingChapter(chapter)) ttsController.stop()
    }

    internal fun dismissTtsCompletionError() = ttsController.dismissCompletionError()
    internal fun retryTtsCompletionSave() = ttsController.retryCompletionSave()

    fun clearTtsFailure() = ttsController.clearFailure()

    fun setTtsEnabled(value: Boolean) = viewModelScope.launch {
        ttsPreferences.enabled.set(value)
        if (!value) ttsController.stop()
    }

    fun setTtsEngine(value: TtsEngineType) = viewModelScope.launch {
        ttsPreferences.engine.set(value)
    }

    fun setTtsSpeechRate(percent: Int) = viewModelScope.launch {
        ttsPreferences.speechRate.set(percent.coerceIn(25, 300))
    }

    fun setTtsPitch(percent: Int) = viewModelScope.launch {
        ttsPreferences.pitch.set(percent.coerceIn(50, 200))
    }

    fun setTtsAutoAdvance(value: Boolean) = viewModelScope.launch {
        ttsPreferences.autoAdvance.set(value)
    }
}

private class OfferSignals(
    val finished: Boolean,
    val opened: Boolean,
    val other: ReaderOffer.OtherChapter?,
    val returnTo: ReaderOffer.ReturnChapter?,
)

private fun ChapterEntity.toChapter() = Chapter(
    url = url,
    name = name,
    uploadDate = uploadDate,
    chapterNumber = chapterNumber,
    translator = translator,
)

private fun String.countWords(): Int {
    var count = 0
    var inWord = false
    for (ch in this) {
        if (ch.isWhitespace()) {
            inWord = false
        } else if (!inWord) {
            inWord = true
            count++
        }
    }
    return count
}
