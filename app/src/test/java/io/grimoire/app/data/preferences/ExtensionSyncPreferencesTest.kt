package io.grimoire.app.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ExtensionSyncPreferencesTest {
    @Test fun upgradeDefaultsOffAndEveryAccountStartsClean() = runBlocking {
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        }
        val prefs = ExtensionSyncPreferences(store)
        assertEquals(ExtensionChoices(), prefs.choices.first())
        prefs.answer(false)
        prefs.dismiss(setOf("repo", "package"))
        prefs.dismiss(setOf("second"))
        val recreated = ExtensionSyncPreferences(store)
        assertEquals(ExtensionChoices(false, true, setOf("repo", "package", "second"), setOf("repo", "package", "second")), recreated.choices.first())
        recreated.enrolled("repo")
        assertEquals(setOf("package", "second"), prefs.choices.first().dismissed)
        recreated.removed("second")
        assertEquals(ExtensionChoices(false, true, setOf("package", "second"), setOf("package")), prefs.choices.first())
        recreated.answer(true)
        assertEquals(true, prefs.choices.first().enabled)
        recreated.clear()
        assertEquals(ExtensionChoices(), prefs.choices.first())
        assertEquals(emptyPreferences(), store.data.value)
        recreated.newSignIn()
        assertEquals(ExtensionChoices(true, true), prefs.choices.first())
    }
}
