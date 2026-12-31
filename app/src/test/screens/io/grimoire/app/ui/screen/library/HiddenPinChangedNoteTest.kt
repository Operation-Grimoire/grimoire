package io.grimoire.app.ui.screen.library

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import io.grimoire.app.R
import io.grimoire.app.testing.ScreenTest
import org.junit.Test

class HiddenPinChangedNoteTest : ScreenTest() {
    @Test fun itIsSaidOnlyAfterThePinChanged() {
        var changed = androidx.compose.runtime.mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalHiddenPinChanged provides changed.value) { HiddenPinChangedNote() }
        }
        val note = context.getString(R.string.hidden_pin_changed)
        compose.onNodeWithText(note).assertDoesNotExist()
        compose.runOnIdle { changed.value = true }
        compose.onNodeWithText(note).assertIsDisplayed()
    }

    @Test fun aRemovedPinIsSaidToBeRemoved() {
        compose.setContent {
            CompositionLocalProvider(LocalHiddenPinChanged provides true, LocalHiddenPinRemoved provides true) {
                HiddenPinChangedNote()
            }
        }
        compose.onNodeWithText(context.getString(R.string.hidden_pin_removed)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.hidden_pin_changed)).assertDoesNotExist()
    }
}
