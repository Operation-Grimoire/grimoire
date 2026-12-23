package io.grimoire.app.data.tts

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException

class TtsFailureTest {
    @Test fun `an ElevenLabs response is told by its status before its code`() {
        assertEquals(TtsFailure.QUOTA, elevenLabsFailure(401, "quota_exceeded"))
        assertEquals(TtsFailure.INVALID_KEY, elevenLabsFailure(401, "invalid_api_key"))
        assertEquals(TtsFailure.INVALID_KEY, elevenLabsFailure(401, null))
        assertEquals(TtsFailure.PLAN, elevenLabsFailure(402, null))
        assertEquals(TtsFailure.PLAN, elevenLabsFailure(401, "detected_unusual_activity"))
        assertEquals(TtsFailure.VOICE_UNAVAILABLE, elevenLabsFailure(404, "voice_not_found"))
        assertEquals(TtsFailure.FAILED, elevenLabsFailure(429, "system_busy"))
        assertEquals(TtsFailure.QUOTA, elevenLabsFailure(429, null))
        assertEquals(TtsFailure.FAILED, elevenLabsFailure(500, null))
    }

    @Test fun `an exception keeps what is known about it`() {
        assertEquals(TtsFailure.PLAN, TtsException(TtsFailure.PLAN).toTtsFailure())
        assertEquals(TtsFailure.OFFLINE, UnknownHostException("api").toTtsFailure())
        assertEquals(TtsFailure.FAILED, IOException("reset").toTtsFailure())
    }

    @Test fun `voices named after their language are told apart by a number`() {
        fun voice(id: String, name: String) = TtsVoice(id, name, TtsEngineType.DEVICE)
        val names = listOf(voice("a", "English"), voice("b", "English"), voice("c", "German")).withDistinctNames()
        assertEquals(listOf("English 1", "English 2", "German"), names.map { it.displayName })
        assertEquals(listOf("a", "b", "c"), names.map { it.id })
    }
}
