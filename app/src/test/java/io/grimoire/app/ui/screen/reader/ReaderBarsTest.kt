package io.grimoire.app.ui.screen.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import io.grimoire.app.data.tts.TtsPlaybackState
import io.grimoire.ui.reader.ReaderBottomBarHeight

class ReaderBarsTest {
    @Test
    fun `the end of a chapter can scroll clear of the bottom bar`() {
        assertTrue(ReaderPagePadding.calculateBottomPadding() >= ReaderBottomBarHeight)
    }

    @Test
    fun `stop is only there while speech plays or is paused`() {
        assertEquals(
            setOf(TtsPlaybackState.PLAYING, TtsPlaybackState.PAUSED),
            TtsPlaybackState.entries.filter(::canStopReadAloud).toSet(),
        )
    }
}
