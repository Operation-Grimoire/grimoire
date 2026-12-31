package io.grimoire.app.ui.screen.library

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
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

    private fun refuseAPin(changed: Boolean) {
        compose.setContent {
            CompositionLocalProvider(LocalHiddenPinChanged provides changed) {
                // The dialog's content without its window, where a text field never comes to rest here.
                val state = rememberHiddenCategoriesUnlockState(HiddenCategoriesUnlock(false, { false }, {})) {}
                Column {
                    HiddenCategoriesUnlockForm(state, biometricEnabled = false)
                    HiddenCategoriesUnlockButton(state)
                }
            }
        }
        compose.onNodeWithText(context.getString(R.string.library_pin)).performTextInput("2468")
        compose.onNodeWithText(context.getString(R.string.library_unlock)).performClick()
        compose.waitForIdle()
    }

    @Test fun anOldPinAfterAChangeSaysOnlyThatThePinChanged() {
        refuseAPin(changed = true)
        compose.onNodeWithText(context.getString(R.string.hidden_pin_changed)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.library_incorrect_pin)).assertDoesNotExist()
        // Still shown as refused.
        compose.onNodeWithText(context.getString(R.string.library_pin))
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
    }

    @Test fun aSecondWrongPinAfterAChangeIsSaidToBeWrong() {
        refuseAPin(changed = true)
        compose.onNodeWithText(context.getString(R.string.library_pin)).performTextInput("1357")
        compose.onNodeWithText(context.getString(R.string.library_unlock)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(context.getString(R.string.library_incorrect_pin)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.hidden_pin_changed)).assertDoesNotExist()
    }

    @Test fun otherwiseAWrongPinIsSaidToBeWrong() {
        refuseAPin(changed = false)
        compose.onNodeWithText(context.getString(R.string.library_incorrect_pin)).assertIsDisplayed()
    }
}
