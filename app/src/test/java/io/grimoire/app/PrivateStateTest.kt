package io.grimoire.app

import androidx.compose.runtime.saveable.SaveableStateRegistry
import io.grimoire.app.data.preferences.IncognitoManager
import org.junit.Assert.*
import org.junit.Test

class PrivateStateTest {
    @Test fun backgroundingDoesNotRestoreADismissedDialogInTheSameActivityOrAfterRotation() {
        val privacy = IncognitoManager().apply { set(true) }
        val memory = PrivateScreenMemory()
        val parent = SaveableStateRegistry(null) { true }
        val live = PublicScreenState(parent, privacy, memory)
        val dialog = live.registerProvider("pendingHide") { 5L }
        assertTrue(parent.performSave().isEmpty())
        assertNull(live.consumeRestored("pendingHide"))
        memory.discardSaved()
        dialog.unregister()
        assertTrue(parent.performSave().isEmpty())
        memory.startActivity()
        assertNull(PublicScreenState(parent, privacy, memory).consumeRestored("pendingHide"))
    }

    @Test fun aPrivateRouteSurvivesRotationInMemoryButNeverReachesSavedState() {
        val registry = SaveableStateRegistry(null) { true }
        val privacy = IncognitoManager()
        val memory = PrivateScreenMemory()
        val guarded = PublicScreenState(registry, privacy, memory)
        guarded.registerProvider("chapter") { "chapter five" }
        privacy.set(true)
        assertTrue(registry.performSave().isEmpty())
        memory.startActivity()
        assertEquals("chapter five", PublicScreenState(registry, privacy, memory).consumeRestored("chapter"))
        assertNull(PublicScreenState(registry, privacy, PrivateScreenMemory()).consumeRestored("chapter"))
        assertTrue(registry.performSave().isEmpty())
        memory.startActivity()
        val first = privacy.period.value
        privacy.toggle()
        assertFalse(first.canRecordIn(privacy.period.value))
        privacy.set(true)
        assertNull(guarded.consumeRestored("chapter"))
    }
}
