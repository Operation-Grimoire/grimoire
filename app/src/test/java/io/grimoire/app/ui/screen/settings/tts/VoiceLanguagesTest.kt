package io.grimoire.app.ui.screen.settings.tts

import io.grimoire.app.data.tts.TtsEngineType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceLanguagesTest {
    @Test fun `the list holds the library, the languages with a voice and the device's`() {
        assertEquals(
            listOf("English", "French", "Japanese"),
            voiceLanguages(library = listOf("Japanese", "ja", "english"), customized = setOf("fr"), device = "en"),
        )
    }

    @Test fun `a language the app does not know keeps its own name`() {
        assertEquals(listOf("English", "Klingon"), voiceLanguages(listOf("Klingon", " "), emptySet(), "en"))
    }

    @Test fun `showing all keeps the ones shown already`() {
        val all = allVoiceLanguages(listOf("English", "Klingon"))
        assertTrue(all.containsAll(listOf("English", "Klingon", "Japanese")))
        assertEquals(all.distinct(), all)
    }

    @Test fun `speeds follow what the engine accepts`() {
        assertEquals(70..120, TtsEngineType.ELEVENLABS.speeds)
        assertEquals(50..300, TtsEngineType.DEVICE.speeds)
    }
}
