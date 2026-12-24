package io.grimoire.app.ui.settings

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingHighlightTest {
    private val highlight = SettingHighlight()

    @Test fun aRowOnThePageIsFound() = runTest {
        highlight.add(SettingEntry.UpdateOnWifi)
        highlight.add(SettingEntry.AutomaticUpdates)
        assertEquals(SettingEntry.UpdateOnWifi, highlight.find(SettingEntry.UpdateOnWifi))
    }

    @Test fun aRowThatComesOnceThePageHasLoadedIsFound() = runTest {
        val found = async { highlight.find(SettingEntry.Theme) }
        delay(100)
        highlight.add(SettingEntry.Theme)
        assertEquals(SettingEntry.Theme, found.await())
    }

    @Test fun aHiddenRowGivesTheRowItIsUnder() = runTest {
        highlight.add(SettingEntry.ReadAloudSwitch)
        assertEquals(SettingEntry.ReadAloudSwitch, highlight.find(SettingEntry.SpeechApiKey))
    }

    @Test fun aRowThatLeftThePageIsNotFound() = runTest {
        highlight.add(SettingEntry.Theme)
        highlight.remove(SettingEntry.Theme)
        assertNull(highlight.find(SettingEntry.Theme))
    }
}
