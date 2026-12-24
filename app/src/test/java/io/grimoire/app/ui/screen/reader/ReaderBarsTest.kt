package io.grimoire.app.ui.screen.reader

import org.junit.Assert.assertEquals
import org.junit.Test
import io.grimoire.app.data.tts.TtsPlaybackState

class ReaderBarsTest {
    @Test
    fun `stop is only there while speech plays or is paused`() {
        assertEquals(
            setOf(TtsPlaybackState.PLAYING, TtsPlaybackState.PAUSED),
            TtsPlaybackState.entries.filter(::canStopReadAloud).toSet(),
        )
    }
}
