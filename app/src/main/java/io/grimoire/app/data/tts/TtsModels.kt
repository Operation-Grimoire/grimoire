package io.grimoire.app.data.tts

/** Which speech backend produces the audio. */
enum class TtsEngineType { DEVICE, ELEVENLABS }

/** High-level playback lifecycle, observed by the UI and the foreground service. */
enum class TtsPlaybackState { IDLE, LOADING, PLAYING, PAUSED, ERROR }

/** Metadata about the chapter currently being read aloud. */
data class TtsNowPlaying(
    val pkg: String,
    val novelId: Long,
    val novelTitle: String,
    val chapterUrl: String,
    val chapterName: String,
    val chapterId: Long? = null,
)

/** Position within the current chapter, used for highlighting and resume. */
data class TtsProgress(
    val currentUtteranceIndex: Int = 0,
    val totalUtterances: Int = 0,
    /** [io.grimoire.api.model.novel.NovelPage.index] of the paragraph being spoken, or -1. */
    val currentPageIndex: Int = -1,
)

/** Where in the chapter of row [chapterId] read-aloud is, as it has just saved it. */
data class SpokenPlace(val chapterId: Long, val fraction: Float, val finished: Boolean = false)

/** One speakable chunk: a paragraph, or a sentence-bounded slice of a long paragraph. */
data class Utterance(
    val pageIndex: Int,
    val text: String,
    /** The paragraph's number in the chapter as loaded, and how many of its letters come before this. */
    val ordinal: Int,
    val letter: Int = 0,
)

/** A voice a [TtsEngine] can speak with, shown in the per-language voice picker. */
data class TtsVoice(
    /** Stable id: [android.speech.tts.Voice.getName] for device, voice id for ElevenLabs. */
    val id: String,
    val displayName: String,
    val engine: TtsEngineType,
    val localeTag: String? = null,
    val needsNetwork: Boolean = false,
    val notInstalled: Boolean = false,
    /** An ElevenLabs voice that a free account cannot use. */
    val needsPaidPlan: Boolean = false,
)

/** ElevenLabs character-quota usage for the current billing period. */
data class ElevenLabsUsage(
    val characterCount: Int,
    val characterLimit: Int,
    val nextResetUnixMs: Long?,
)

/** Everything an engine needs to start speaking; irrelevant fields are ignored per engine. */
data class TtsEngineConfig(
    val voiceId: String?,
    val localeTag: String?,
    /** Speech rate multiplier, 1.0 = normal. */
    val rate: Float,
    /** Voice pitch multiplier, 1.0 = normal (device engine only). */
    val pitch: Float,
    val elevenLabsApiKey: String = "",
    val elevenLabsModel: String = "eleven_multilingual_v2",
)
