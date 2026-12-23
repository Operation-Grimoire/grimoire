package io.grimoire.app.data.tts

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

private const val TAG = "DeviceTts"

/** [TtsEngine] backed by the on-device [TextToSpeech] engine. Works offline. */
@Singleton
class DeviceTtsEngine @Inject constructor(
    @ApplicationContext private val context: Context,
) : TtsEngine {

    override val type = TtsEngineType.DEVICE

    // The device engine has no true pause: the manager re-speaks the current utterance.
    override val canResumeMidUtterance = false

    override var listener: TtsEngine.Listener? = null

    private var tts: TextToSpeech? = null
    private var ready = false
    private val initMutex = Mutex()

    override suspend fun init(): Boolean = withContext(Dispatchers.Main.immediate) {
        initMutex.withLock {
            if (ready && tts != null) return@withLock true
            val initialized = suspendCancellableCoroutine<TextToSpeech?> { cont ->
                val handler = Handler(Looper.getMainLooper())
                var engine: TextToSpeech? = null
                engine = TextToSpeech(context.applicationContext) { status ->
                    // Queue even synchronous callbacks until constructor assignment finishes.
                    handler.post {
                        val created = engine ?: return@post
                        if (status == TextToSpeech.SUCCESS && cont.isActive) {
                            cont.resume(created) { _, value, _ -> value?.shutdown() }
                        } else {
                            created.shutdown()
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                }
                cont.invokeOnCancellation { engine?.shutdown() }
            } ?: return@withLock false
            // Only publish after the cancellable handoff has delivered a live engine.
            try {
                initialized.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                initialized.setOnUtteranceProgressListener(progressListener)
                tts = initialized
                ready = true
                true
            } catch (e: Exception) {
                initialized.shutdown()
                throw e
            }
        }
    }

    /** Device voices, optionally filtered to [localeTag]; used by the voice picker. */
    suspend fun availableVoices(localeTag: String?): List<TtsVoice> {
        if (!init()) return emptyList()
        val target = localeTag?.let { runCatching { Locale.forLanguageTag(it) }.getOrNull() }
        val voices = tts?.voices ?: return emptyList()
        return voices
            .filter { target == null || it.locale.language == target.language }
            // Best first; the engine's own name keeps equals in the same order every time.
            .sortedWith(compareBy<Voice> { it.locale.displayName }.thenByDescending { it.quality }.thenBy { it.name })
            .map { it.toTtsVoice() }
            .withDistinctNames()
    }

    override fun configure(config: TtsEngineConfig) {
        val engine = tts ?: return
        engine.setSpeechRate(config.rate.coerceIn(0.1f, 3.0f))
        engine.setPitch(config.pitch.coerceIn(0.5f, 2.0f))
        val chosen = config.voiceId?.let { id -> engine.voices?.firstOrNull { it.name == id } }
        if (chosen != null) {
            engine.voice = chosen
        } else {
            val locale = config.localeTag?.let { runCatching { Locale.forLanguageTag(it) }.getOrNull() }
            if (locale != null && engine.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) {
                engine.setLanguage(locale)
            }
        }
    }

    override fun speak(utteranceId: String, text: String) {
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    override fun pause() { tts?.stop() }

    override fun resume() { /* no-op: manager re-speaks the current utterance */ }

    override fun stop() { tts?.stop() }

    override fun release() {
        tts?.stop()
        tts?.shutdown()
        tts = null
        ready = false
    }

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String) {
            listener?.onStart(utteranceId)
        }

        override fun onDone(utteranceId: String) {
            listener?.onDone(utteranceId)
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String) {
            listener?.onError(utteranceId, TtsFailure.FAILED)
        }

        override fun onError(utteranceId: String, errorCode: Int) {
            Log.w(TAG, "Speech engine error $errorCode")
            listener?.onError(
                utteranceId,
                if (errorCode == TextToSpeech.ERROR_NETWORK) TtsFailure.OFFLINE else TtsFailure.FAILED,
            )
        }
    }
}

private fun Voice.toTtsVoice(): TtsVoice {
    val notInstalled = features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true
    return TtsVoice(
        id = name,
        displayName = locale.displayName.ifBlank { name },
        engine = TtsEngineType.DEVICE,
        localeTag = locale.toLanguageTag(),
        needsNetwork = isNetworkConnectionRequired,
        notInstalled = notInstalled,
    )
}

/** Numbers the voices that share a name, as a language usually has several and they are named after it. */
internal fun List<TtsVoice>.withDistinctNames(): List<TtsVoice> {
    val shared = groupingBy { it.displayName }.eachCount()
    val seen = HashMap<String, Int>()
    return map { voice ->
        if (shared.getValue(voice.displayName) == 1) return@map voice
        val number = seen.merge(voice.displayName, 1, Int::plus)
        voice.copy(displayName = "${voice.displayName} $number")
    }
}
