package io.grimoire.app.ui.screen.browse

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.grimoire.app.R
import io.grimoire.app.testing.ScreenTest
import org.junit.Assert.assertEquals
import org.junit.Test

class MissingSourceChaptersTest : ScreenTest() {
    @Test fun itSaysWhyThereAreNoChaptersAndOffersTheSource() {
        val canInstall = mutableStateOf(true)
        val done = mutableListOf<String>()
        compose.setContent {
            MissingSourceChapters(
                sourceName = "Example", canInstall = canInstall.value, installState = null,
                onInstall = { done += "install" }, onOpenExtensions = { done += "extensions" },
            )
        }
        compose.onNodeWithText(context.getString(R.string.novel_source_missing_chapters, "Example")).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.action_install)).performClick()
        compose.runOnIdle { canInstall.value = false }
        compose.onNodeWithText(context.getString(R.string.action_open_extensions)).performClick()
        assertEquals(listOf("install", "extensions"), done)
    }
}
