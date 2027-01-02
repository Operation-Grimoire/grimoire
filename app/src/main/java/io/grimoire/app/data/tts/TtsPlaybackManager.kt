package io.grimoire.app.data.tts

import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import android.widget.Toast
import io.grimoire.app.R
import androidx.core.content.ContextCompat
import androidx.media.AudioAttributesCompat
import androidx.media.AudioFocusRequestCompat
import androidx.media.AudioManagerCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.sharesAddressIn
import io.grimoire.app.data.preferences.IncognitoManager
import io.grimoire.app.data.preferences.TtsPreferences
import io.grimoire.app.data.reading.AndroidOpenedHistory
import io.grimoire.app.util.ContentLanguages
import io.grimoire.reading.place.storedPlace
import io.grimoire.reading.state.ReadingStateFacade
import io.grimoire.reading.storage.ReadingStateDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "TtsPlayback"

/**
 * Single source of truth for read-aloud playback. Owns the active [TtsEngine], the
 * utterance queue, the [MediaSessionCompat], audio focus, and the playback state flows.
 *
 * It is engine-agnostic and event-driven: it tells the engine to [TtsEngine.speak] one
 * utterance and, on [TtsEngine.Listener.onDone], advances to the next utterance or the
 * next chapter. A monotonically increasing [generation] tags utterance ids so callbacks
 * that arrive after a stop/skip are discarded.
 *
 * Being a [Singleton], the same instance is shared by [TtsPlaybackService] and the UI,
 * so playback state survives navigation and is observable from anywhere.
 */
@Singleton
class TtsPlaybackManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val chapterLoader: TtsChapterLoader,
    private val languageResolver: TtsLanguageResolver,
    private val deviceEngine: DeviceTtsEngine,
    private val cloudEngine: ElevenLabsTtsEngine,
    private val ttsPreferences: TtsPreferences,
    private val chapterDao: ChapterDao,
    private val acceptedReading: io.grimoire.app.data.reading.AcceptedReadingWrites,
    private val novelDao: NovelDao,
    private val openedHistory: AndroidOpenedHistory,
    private val incognitoManager: IncognitoManager,
    hiddenCategories: HiddenCategoriesAuthManager,
    readingStateDao: ReadingStateDao,
    readingStateFacade: ReadingStateFacade,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val completionWriter = TtsCompletionWriter(scope, readingStateDao, readingStateFacade)
    internal val completionNotice = completionWriter.notice
    private val playbackTask = TtsPlaybackTask(scope) { e ->
        Log.w(TAG, "Playback failed", e)
        fail(e.toTtsFailure())
    }

    private val _state = MutableStateFlow(TtsPlaybackState.IDLE)
    val state: StateFlow<TtsPlaybackState> = _state.asStateFlow()

    private val _nowPlaying = MutableStateFlow<TtsNowPlaying?>(null)
    val nowPlaying: StateFlow<TtsNowPlaying?> = _nowPlaying.asStateFlow()

    private val _chapterContent = MutableStateFlow<TtsChapterContent?>(null)
    val chapterContent: StateFlow<TtsChapterContent?> = _chapterContent.asStateFlow()

    private val _progress = MutableStateFlow(TtsProgress())
    val progress: StateFlow<TtsProgress> = _progress.asStateFlow()

    private val _savedPlaces = MutableSharedFlow<SpokenPlace>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Each place when it is saved. The one before is gone: a page that opens reads it from the database. */
    val savedPlaces: SharedFlow<SpokenPlace> = _savedPlaces.asSharedFlow()

    private val _failure = MutableStateFlow<TtsFailure?>(null)
    val failure: StateFlow<TtsFailure?> = _failure.asStateFlow()

    private var mediaSession: MediaSessionCompat? = null

    private val audioManager by lazy { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private var focusRequest: AudioFocusRequestCompat? = null
    private val focusResume = TtsFocusResumePolicy()
    private var noisyRegistered = false

    // Request context.
    private var pkg = ""
    @Volatile private var novelId = 0L

    /** Also true while loading a chapter list, before nowPlaying has a title. */
    internal fun usesBook(id: Long) = _state.value != TtsPlaybackState.IDLE && novelId == id
    private var novelTitle = ""
    private var novelLanguage: String? = null
    private var chapters: List<ChapterEntity> = emptyList()
    private var chapterIndex = 0
    private var pendingChapterUrl: String? = null
    private var preloadedChapter: TtsChapterInput? = null

    // Current chapter playback.
    private var activeEngine: TtsEngine? = null
    private var engineInitialized = false
    private var utterances: List<Utterance> = emptyList()
    private var places: SpokenPlaces? = null
    private var utteranceIndex = 0
    private var generation = 0
    internal val privacy = incognitoManager.period
    private var speechPeriod = privacy.value
    private var recordedPeriod: io.grimoire.reading.storage.ReadingPeriod? = null
    private var unbound: TtsChapterInput? = null
    private var pendingChapterContent: TtsChapterContent? = null
    private var speechAttempt = 0
    private val callbacks = TtsUtteranceCallbacks()

    // ---- Public entry points -------------------------------------------------

    /** Records what to play. Called by [TtsController] before the service is started. */
    fun prepare(
        pkg: String,
        novelId: Long,
        chapterUrl: String,
        chapters: List<ChapterEntity>,
        startIndex: Int,
        input: TtsChapterInput?,
    ) {
        playbackTask.cancel()
        engineInitialized = false
        retireChapter()
        activeEngine?.stop()
        this.pkg = pkg
        this.novelId = novelId
        this.chapters = chapters
        this.chapterIndex = startIndex.coerceIn(0, (chapters.size - 1).coerceAtLeast(0))
        this.pendingChapterUrl = chapterUrl
        this.preloadedChapter = input
        this.novelTitle = ""
        _failure.value = null
        _progress.value = TtsProgress()
        _state.value = TtsPlaybackState.LOADING
        updateNowPlaying()
    }

    /**
     * Begins playback. Called by [TtsPlaybackService] once it is in the foreground.
     * False when it was cancelled before the service got here.
     */
    fun startPlayback(): Boolean {
        if (_state.value != TtsPlaybackState.LOADING) return false
        playbackTask.launch {
            engineInitialized = false
            _state.value = TtsPlaybackState.LOADING
            val engineType = ttsPreferences.engine.changes().first()
            val engine = if (engineType == TtsEngineType.ELEVENLABS) cloudEngine else deviceEngine
            engine.listener = engineListener
            activeEngine = engine

            val asked = chapters.singleOrNull { it.url == pendingChapterUrl }
            val now = chapterLoader.chaptersNow(novelId, chapters)
            if (now !== chapters) {
                chapters = now
                now.firstOrNull { it.id == asked?.id && it.url != asked.url }?.let {
                    pendingChapterUrl = it.url
                    preloadedChapter = null
                }
            }
            if (chapters.isEmpty()) return@launch fail(TtsFailure.NO_TEXT)
            pendingChapterUrl?.let { url ->
                val selected = chapters.getOrNull(chapterIndex)
                if (selected?.url != url) {
                    val match = chapters.indices.singleOrNull { chapters[it].url == url }
                        ?: return@launch fail(TtsFailure.NOT_AVAILABLE)
                    chapterIndex = match
                }
            }

            novelDao.getById(novelId)?.let {
                novelTitle = it.title
                novelLanguage = it.language
            }
            updateNowPlaying()

            // Configure before init() so the cloud engine sees the API key.
            configureEngine(languageResolver.resolveLocale(novelLanguage))
            val initialized = engine.init()
            currentCoroutineContext().ensureActive()
            if (!initialized) {
                return@launch fail(
                    if (engine.type == TtsEngineType.ELEVENLABS) TtsFailure.MISSING_KEY else TtsFailure.DEVICE_UNAVAILABLE,
                )
            }
            engineInitialized = true
            val input = preloadedChapter.takeIf { chapters[chapterIndex].url == pendingChapterUrl }
            preloadedChapter = null
            startChapter(chapterIndex, input)
        }
        return true
    }

    fun togglePlayPause() {
        when (_state.value) {
            TtsPlaybackState.PLAYING -> pause()
            TtsPlaybackState.PAUSED -> resume()
            // Nothing is heard yet, so there is nothing to pause: the tap takes the start back.
            TtsPlaybackState.LOADING -> stop()
            TtsPlaybackState.IDLE, TtsPlaybackState.ERROR -> Unit
        }
    }

    fun pause() {
        focusResume.clear()
        if (_state.value == TtsPlaybackState.PAUSED) {
            abandonAudioFocus()
            unregisterNoisy()
            return
        }
        pausePlayback(releaseFocus = true)
    }

    private fun pausePlayback(releaseFocus: Boolean) {
        if (_state.value != TtsPlaybackState.PLAYING) return
        _state.value = TtsPlaybackState.PAUSED
        val engine = activeEngine
        if (engine?.canResumeMidUtterance == false && callbacks.finished == null) {
            callbacks.clear()
            speechAttempt++
        }
        engine?.pause()
        if (releaseFocus) {
            abandonAudioFocus()
            unregisterNoisy()
        }
        updateMediaSession()
    }

    fun resume() {
        if (_state.value != TtsPlaybackState.PAUSED) return
        focusResume.clear()
        val engine = activeEngine ?: return
        if (!requestAudioFocus()) return
        registerNoisy()
        _state.value = TtsPlaybackState.PLAYING
        updateMediaSession()
        if (callbacks.finished != null) {
            advanceCompletedUtterance()
        } else if (engine.canResumeMidUtterance) {
            engine.resume()
        } else {
            speakCurrent()
        }
    }

    fun stop() {
        playbackTask.cancel()
        engineInitialized = false
        retireChapter()
        preloadedChapter = null
        activeEngine?.stop()
        _state.value = TtsPlaybackState.IDLE
        _nowPlaying.value = null
        _progress.value = TtsProgress()
        utterances = emptyList()
        abandonAudioFocus()
        unregisterNoisy()
        mediaSession?.isActive = false
        updateMediaSession()
    }

    fun skipNext() {
        if (!engineInitialized) return
        if (chapterIndex >= chapters.size - 1) return
        playbackTask.launch { startChapter(chapterIndex + 1, null, startIndex = 0) }
    }

    fun skipPrevious() {
        if (!engineInitialized) return
        playbackTask.launch {
            // Restart the current chapter if well into it, otherwise go to the previous one.
            val target = if (utteranceIndex > 2 || chapterIndex == 0) chapterIndex else chapterIndex - 1
            startChapter(target, null, startIndex = 0)
        }
    }

    // ---- Service hooks -------------------------------------------------------

    fun release() {
        stop()
        deviceEngine.listener = null
        cloudEngine.listener = null
        deviceEngine.release()
        cloudEngine.release()
        activeEngine = null
        mediaSession?.release()
        mediaSession = null
    }

    fun buildNotification(): Notification {
        ensureSession()
        return TtsNotificationBuilder.build(
            context, mediaSession!!.sessionToken, publicTitle(), _state.value,
        )
    }

    internal val unlocked = hiddenCategories.isUnlocked

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal val shelf = nowPlaying.map { it?.novelId }.distinctUntilChanged().flatMapLatest { id ->
        if (id == null) flowOf(null) else novelDao.observeHidden(id).map { hidden -> id to hidden }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    private fun publicTitle() = publicMediaTitle(nowPlaying.value, shelf.value, unlocked.value, privacy.value.incognito)

    internal fun refreshMediaPrivacy() = updateMediaSession()

    fun handleMediaButton(intent: Intent?) {
        ensureSession()
        androidx.media.session.MediaButtonReceiver.handleIntent(mediaSession, intent)
    }

    fun clearFailure() { _failure.value = null }
    internal fun dismissCompletionError() = completionWriter.dismiss()
    internal fun retryCompletionSave() { completionWriter.retry() }

    // ---- Chapter playback ---------------------------------------------------

    private fun retireChapter() {
        generation++
        recordedPeriod = null
        unbound = null
        speechAttempt = 0
        pendingChapterContent = null
        callbacks.clear()
        completionWriter.retire()
        _chapterContent.value = null
    }

    private suspend fun startChapter(index: Int, preloaded: TtsChapterInput?, startIndex: Int? = null) {
        retireChapter()
        activeEngine?.stop()
        chapterIndex = index
        val chapter = chapters.getOrNull(index) ?: return fail(TtsFailure.FAILED)
        // Skip and auto-advance must stop before the URL-based loader or writer sees this address.
        if (chapter.sharesAddressIn(chapters) || !chapterDao.hasOwnLink(chapter)) {
            stop()
            Toast.makeText(context, R.string.chapter_link_shared, Toast.LENGTH_SHORT).show()
            return
        }
        _state.value = TtsPlaybackState.LOADING
        updateNowPlaying()

        val opening = privacy.value
        val input = preloaded?.takeIf { it.pages.isNotEmpty() } ?: run {
            val loaded = chapterLoader.loadChapter(pkg, chapter, readOnly = opening.incognito)
            withContext(Dispatchers.Default) { TtsChapterInput.fromLoaded(loaded) }
        }
        currentCoroutineContext().ensureActive()
        val locale = languageResolver.resolveLocale(novelLanguage)
        val oldItem = if (startIndex == null && chapter.readProgress == 0f && chapter.readAnchorItemIndex > 0 &&
            chapterDao.hasOldPlace(chapter.id)) chapter.readAnchorItemIndex else null
        val (spoken, places, first) = withContext(Dispatchers.Default) {
            val spoken = TtsTextChunker.chunk(input.spokenPages, locale)
            val places = SpokenPlaces(input.spokenPages, spoken)
            Triple(spoken, places, places.start(chapter.read, chapter.readProgress.toDouble(), startIndex, input.pages, oldItem))
        }
        currentCoroutineContext().ensureActive()
        utterances = spoken
        this.places = places
        if (utterances.isEmpty()) {
            if (autoAdvance() && chapterIndex < chapters.size - 1) {
                return startChapter(chapterIndex + 1, null, startIndex = 0)
            }
            return fail(TtsFailure.NO_TEXT)
        }

        utteranceIndex = first
        configureEngine(locale)
        currentCoroutineContext().ensureActive()
        if (opening.canRecordIn(privacy.value) && input.observation != null) completionWriter.bind(input)
        else unbound = input
        currentCoroutineContext().ensureActive()
        if (!requestAudioFocus()) return fail(TtsFailure.AUDIO_BUSY)
        registerNoisy()
        mediaSession?.isActive = true
        pendingChapterContent = _nowPlaying.value?.let { TtsChapterContent(it, input.loaded) }
        _state.value = TtsPlaybackState.PLAYING
        speakCurrent()
    }

    private fun speakCurrent() {
        val engine = activeEngine ?: return
        val utterance = utterances.getOrNull(utteranceIndex)
        if (utterance == null) {
            fail(TtsFailure.NO_TEXT)
            return
        }
        _progress.value = TtsProgress(utteranceIndex, utterances.size, utterance.pageIndex)
        updateMediaSession()
        val id = uid(utteranceIndex)
        speechPeriod = privacy.value
        callbacks.speak(id)
        engine.speak(id, utterance.text)
        utterances.getOrNull(utteranceIndex + 1)?.let {
            engine.prefetch(uid(utteranceIndex + 1), it.text)
        }
    }

    private suspend fun endOfChapter(completed: TtsUtteranceCallbacks.Finished) {
        if (completed.saveReading) {
            val pending = unbound
            if (pending != null && speechPeriod.canRecordIn(privacy.value)) {
                val chapter = chapters.getOrNull(chapterIndex) ?: return
                chapterLoader.resumeInput(chapter, pending)?.let { completionWriter.bind(it) }
                currentCoroutineContext().ensureActive()
            }
            completionWriter.complete(completed, utteranceIndex, utterances.size)?.join()
            persistProgress(atChapterEnd = true)
        }
        val advance = autoAdvance()
        currentCoroutineContext().ensureActive()
        if (_state.value != TtsPlaybackState.PLAYING) return
        if (advance && chapterIndex < chapters.size - 1) {
            startChapter(chapterIndex + 1, null, startIndex = 0)
        } else {
            stop()
        }
    }

    private fun onChapterSpoken(saveReading: Boolean) {
        pendingChapterContent?.let {
            _chapterContent.value = it
            pendingChapterContent = null
        }
        if (!saveReading || recordedPeriod === speechPeriod) return
        recordedPeriod = speechPeriod
        val chapter = chapters.getOrNull(chapterIndex) ?: return
        val now = System.currentTimeMillis()
        openedHistory.open(pkg, false, now) { chapter }
        scope.launch { novelDao.updateLastReadAt(chapter.novelId, now) }
    }

    private val engineListener = object : TtsEngine.Listener {
        override fun onStart(utteranceId: String) {
            val delivered = privacy.value
            scope.launch {
                if (_state.value != TtsPlaybackState.PLAYING) return@launch
                if (!callbacks.isCurrent(utteranceId)) return@launch
                onChapterSpoken(speechPeriod.canRecordIn(delivered))
            }
        }

        override fun onDone(utteranceId: String) {
            val delivered = privacy.value
            val deliveredState = _state.value
            if (deliveredState != TtsPlaybackState.PLAYING && deliveredState != TtsPlaybackState.PAUSED) return
            val acceptedAt = (System.currentTimeMillis() / 1000) * 1000
            scope.launch {
                val playing = _state.value == TtsPlaybackState.PLAYING
                if (!playing && _state.value != TtsPlaybackState.PAUSED) return@launch
                val saveReading = speechPeriod.canRecordIn(delivered)
                callbacks.finish(utteranceId, deliveredState == TtsPlaybackState.PLAYING, acceptedAt, saveReading) ?: return@launch
                onChapterSpoken(saveReading)
                if (playing) advanceCompletedUtterance()
            }
        }

        override fun onError(utteranceId: String, failure: TtsFailure) {
            scope.launch {
                if (!callbacks.isCurrent(utteranceId)) return@launch
                fail(failure)
            }
        }
    }

    private fun advanceCompletedUtterance() {
        val completed = callbacks.finished ?: return
        playbackTask.launch {
            val isLast = utteranceIndex >= utterances.lastIndex
            if (!isLast && completed.saveReading) persistProgress()
            currentCoroutineContext().ensureActive()
            if (_state.value != TtsPlaybackState.PLAYING || completed !== callbacks.finished ||
                completed.id != uid(utteranceIndex)
            ) return@launch
            if (isLast) {
                endOfChapter(completed)
            } else {
                utteranceIndex++
                speakCurrent()
            }
        }
    }

    private suspend fun persistProgress(atChapterEnd: Boolean = false) {
        val chapter = chapters.getOrNull(chapterIndex) ?: return
        val place = places?.takeIf { utterances.isNotEmpty() }?.after(utteranceIndex) ?: return
        try {
            val markedRead = if (atChapterEnd) {
                chapterDao.getByUrl(chapter.novelId, chapter.url)?.takeIf { it.id == chapter.id }?.read ?: return
            } else {
                chapter.read
            }
            val saved = storedPlace(markedRead, place).toFloat()
            acceptedReading.save { chapterDao.setReadProgress(chapter.id, saved) }
            _savedPlaces.tryEmit(SpokenPlace(chapter.id, saved, finished = atChapterEnd && markedRead))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep compatibility progress best-effort, independently of guarded completion.
        }
    }

    private suspend fun configureEngine(locale: java.util.Locale) {
        val engine = activeEngine ?: return
        val voiceMap = if (engine.type == TtsEngineType.ELEVENLABS) {
            ttsPreferences.cloudVoiceByLanguage.changes().first()
        } else {
            ttsPreferences.deviceVoiceByLanguage.changes().first()
        }
        engine.configure(
            TtsEngineConfig(
                voiceId = selectVoiceId(voiceMap, locale),
                localeTag = locale.toLanguageTag(),
                rate = ttsPreferences.speechRate.changes().first() / 100f,
                pitch = ttsPreferences.pitch.changes().first() / 100f,
                elevenLabsApiKey = ttsPreferences.elevenLabsApiKey.changes().first(),
                elevenLabsModel = ttsPreferences.elevenLabsModel.changes().first(),
            ),
        )
    }

    /**
     * The voice picked for this novel's language, or null for the engine default.
     *
     * The per-language map is keyed by [ContentLanguages.voiceKey] (the ISO code);
     * voiceKey also resolves the English names novels store. Try the novel's own
     * language first, then the resolved [locale]'s code and English display name —
     * so a tag-language or unlabelled novel (which [TtsLanguageResolver] maps to
     * the device locale) still uses the chosen voice instead of the default.
     */
    private fun selectVoiceId(voiceMap: Map<String, String>, locale: java.util.Locale): String? {
        novelLanguage?.trim()?.takeIf { it.isNotEmpty() }?.let { lang ->
            voiceMap[ContentLanguages.voiceKey(lang)]?.let { return it }
        }
        locale.language.takeIf { it.isNotBlank() }?.let { code ->
            voiceMap[ContentLanguages.voiceKey(code)]?.let { return it }
        }
        val localeName = locale.getDisplayLanguage(java.util.Locale.ENGLISH)
        if (localeName.isNotBlank()) {
            voiceMap[ContentLanguages.voiceKey(localeName)]?.let { return it }
        }
        return null
    }

    private suspend fun autoAdvance(): Boolean = ttsPreferences.autoAdvance.changes().first()

    private fun fail(failure: TtsFailure) {
        playbackTask.cancel()
        engineInitialized = false
        retireChapter()
        preloadedChapter = null
        activeEngine?.stop()
        _state.value = TtsPlaybackState.ERROR
        _failure.value = failure
        abandonAudioFocus()
        unregisterNoisy()
        mediaSession?.isActive = false
        updateMediaSession()
    }

    private fun updateNowPlaying() {
        val chapter = chapters.getOrNull(chapterIndex)
        _nowPlaying.value = chapter?.let {
            TtsNowPlaying(pkg, novelId, novelTitle, it.url, it.name, it.id)
        }
    }

    // ---- Media session ------------------------------------------------------

    @Suppress("DEPRECATION")
    private fun ensureSession() {
        if (mediaSession != null) return
        mediaSession = MediaSessionCompat(context, "GrimoireTts").apply {
            setFlags(
                MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS,
            )
            setCallback(mediaSessionCallback)
        }
        updateMediaSession()
        mediaSession?.isActive = true
    }

    private val mediaSessionCallback = object : MediaSessionCompat.Callback() {
        override fun onPlay() = resume()
        override fun onPause() = pause()
        override fun onStop() = stop()
        override fun onSkipToNext() = skipNext()
        override fun onSkipToPrevious() = skipPrevious()
    }

    private fun updateMediaSession() {
        val session = mediaSession ?: return
        val stateCompat = when (_state.value) {
            TtsPlaybackState.PLAYING -> PlaybackStateCompat.STATE_PLAYING
            TtsPlaybackState.PAUSED -> PlaybackStateCompat.STATE_PAUSED
            TtsPlaybackState.LOADING -> PlaybackStateCompat.STATE_BUFFERING
            else -> PlaybackStateCompat.STATE_STOPPED
        }
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY or
                        PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_STOP or
                        PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS,
                )
                .setState(
                    stateCompat,
                    PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN,
                    if (_state.value == TtsPlaybackState.PLAYING) 1f else 0f,
                )
                .build(),
        )
        val np = publicTitle()
        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, np?.chapterName ?: "")
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, np?.novelTitle ?: "")
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, np?.novelTitle ?: "")
                .build(),
        )
    }

    // ---- Audio focus & becoming-noisy --------------------------------------

    private fun requestAudioFocus(): Boolean {
        val request = focusRequest ?: AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributesCompat.Builder()
                    .setUsage(AudioAttributesCompat.USAGE_MEDIA)
                    .setContentType(AudioAttributesCompat.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setOnAudioFocusChangeListener(focusListener)
            .build()
        focusRequest = request
        return AudioManagerCompat.requestAudioFocus(audioManager, request) ==
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonAudioFocus() {
        focusRequest?.let { AudioManagerCompat.abandonAudioFocusRequest(audioManager, it) }
        focusRequest = null
        focusResume.clear()
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> stop()
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (focusResume.transientLoss(_state.value == TtsPlaybackState.PLAYING)) {
                    pausePlayback(releaseFocus = false)
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (focusResume.gain()) resume()
            }
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pause()
        }
    }

    private fun registerNoisy() {
        if (noisyRegistered) return
        ContextCompat.registerReceiver(
            context, noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        noisyRegistered = true
    }

    private fun unregisterNoisy() {
        if (!noisyRegistered) return
        runCatching { context.unregisterReceiver(noisyReceiver) }
        noisyRegistered = false
    }

    private fun uid(index: Int) = "$generation:$index:$speechAttempt"
}

/** Both Android surfaces use the same title. Never borrow the last book's visibility. */
internal fun publicMediaTitle(
    title: TtsNowPlaying?,
    shelf: Pair<Long, Boolean?>?,
    unlocked: Boolean,
    incognito: Boolean,
): TtsNowPlaying? = title?.takeIf {
    !incognito && shelf != null && shelf.first == it.novelId &&
        (shelf.second == false || (shelf.second == true && unlocked))
}
