package io.grimoire.app.ui.screen.library

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddenCategoriesUnlockStateTest {
    @Test fun `an old PIN in another script can be typed and submitted unchanged`() = runTest {
        val oldPin = "١٢٣٤"
        val checked = mutableListOf<String>()
        var unlocked = false
        val state = HiddenCategoriesUnlockState(
            scope = this,
            incorrectPinMessage = "Incorrect PIN",
            unlock = { HiddenCategoriesUnlock(false, { checked += it; it == oldPin }, {}) },
            onUnlocked = { unlocked = true },
        )

        state.onPinChange("a$oldPin ")
        assertEquals(oldPin, state.pin)
        state.submit()
        testScheduler.advanceUntilIdle()

        assertEquals(listOf(oldPin), checked)
        assertTrue(unlocked)
    }

    @Test fun `typing stops at the longest PIN`() = runTest {
        val state = HiddenCategoriesUnlockState(this, "", { error("not submitted") }, {})
        state.onPinChange("1234567890")
        assertEquals("12345678", state.pin)
    }

    @Test fun `a new PIN takes only ASCII digits`() {
        assertEquals("", pinDigits("١٢٣٤"))
        assertEquals("12345678", pinDigits("12-34 567890"))
    }
}
