package io.grimoire.app.ui.screen.reader

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import io.grimoire.app.testing.ScreenTest
import io.grimoire.ui.reader.ReaderColorTheme
import io.grimoire.ui.reader.ReaderTopBar
import io.grimoire.ui.reader.readerColors
import org.junit.Test

class ReaderIncognitoTest : ScreenTest() {
    @Test fun theControlsSayThatIncognitoIsOn() {
        val word = mutableStateOf<String?>(null)
        compose.setContent {
            ReaderTopBar(visible = true, title = "Chapter 1", colors = ReaderColorTheme.LIGHT.readerColors, onBack = {}, incognito = word.value)
        }
        compose.onNodeWithText("Incognito").assertDoesNotExist()
        compose.runOnIdle { word.value = "Incognito" }
        compose.onNodeWithText("Incognito").assertIsDisplayed()
    }
}
