package io.grimoire.app.data.tts

import androidx.annotation.StringRes
import io.grimoire.app.R
import io.grimoire.app.util.ConnectionFailure
import io.grimoire.app.util.connectionFailure

/** What a person can do about a [TtsFailure]. */
enum class TtsRemedy { OPEN_SETTINGS, TRY_AGAIN, NONE }

/** Why reading aloud stopped, in words for the screen. The technical cause goes to the log. */
enum class TtsFailure(@StringRes val message: Int, val remedy: TtsRemedy) {
    MISSING_KEY(R.string.tts_error_missing_api_key, TtsRemedy.OPEN_SETTINGS),
    INVALID_KEY(R.string.tts_error_invalid_api_key, TtsRemedy.OPEN_SETTINGS),
    PLAN(R.string.tts_error_plan, TtsRemedy.OPEN_SETTINGS),
    QUOTA(R.string.tts_error_quota, TtsRemedy.OPEN_SETTINGS),
    VOICE_UNAVAILABLE(R.string.tts_error_voice_unavailable, TtsRemedy.OPEN_SETTINGS),
    DEVICE_UNAVAILABLE(R.string.tts_error_device_unavailable, TtsRemedy.OPEN_SETTINGS),
    OFFLINE(R.string.reader_error_offline, TtsRemedy.TRY_AGAIN),
    AUDIO_BUSY(R.string.tts_error_audio_busy, TtsRemedy.TRY_AGAIN),
    NOT_AVAILABLE(R.string.tts_error_source_unavailable, TtsRemedy.NONE),
    NO_TEXT(R.string.tts_error_no_readable_text, TtsRemedy.NONE),
    FAILED(R.string.tts_error_failed, TtsRemedy.TRY_AGAIN),
}

/** A failure that is known already. [detail] is for the log only. */
class TtsException(val failure: TtsFailure, detail: String? = null, cause: Throwable? = null) :
    Exception(detail ?: failure.name, cause)

internal fun Throwable.toTtsFailure(): TtsFailure = when {
    this is TtsException -> failure
    connectionFailure() == ConnectionFailure.OFFLINE -> TtsFailure.OFFLINE
    else -> TtsFailure.FAILED
}

/** What an error response of ElevenLabs means: the HTTP [code] and the `status` in its body. */
internal fun elevenLabsFailure(code: Int, status: String?): TtsFailure = when (status) {
    "quota_exceeded" -> TtsFailure.QUOTA
    "invalid_api_key", "missing_permissions", "needs_authorization" -> TtsFailure.INVALID_KEY
    "detected_unusual_activity" -> TtsFailure.PLAN
    "voice_not_found" -> TtsFailure.VOICE_UNAVAILABLE
    // Busy for a moment, which the same request gets past later.
    "too_many_concurrent_requests", "system_busy" -> TtsFailure.FAILED
    else -> when (code) {
        401 -> TtsFailure.INVALID_KEY
        402, 403 -> TtsFailure.PLAN
        429 -> TtsFailure.QUOTA
        else -> TtsFailure.FAILED
    }
}
