package io.grimoire.app.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class MarkAsReadStrategyTest {
    private val paragraphs = intPreferencesKey("reader_mark_as_read_paragraphs_from_end")
    private val strategy = stringPreferencesKey("reader_mark_as_read_strategy")

    private fun preferences(stored: Preferences) = ReaderPreferences(DataStorePreferenceStore(
        object : DataStore<Preferences> {
            override val data = MutableStateFlow(stored)
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        },
    ))

    private suspend fun ReaderPreferences.current() =
        markAsReadStrategy.changes().first() to markAsReadParagraphsFromEnd.changes().first()

    @Test
    fun `a saved 0 paragraphs still marks read only at the end`() = runBlocking {
        // The strategy itself was never saved when the user kept the default one.
        assertEquals(MarkAsReadStrategy.AT_END, preferences(mutablePreferencesOf(paragraphs to 0)).current().first)
        val explicit = preferences(mutablePreferencesOf(paragraphs to 0, strategy to "PARAGRAPHS_FROM_END"))
        assertEquals(MarkAsReadStrategy.AT_END, explicit.current().first)
    }

    @Test
    fun `choosing near the end after a saved 0 takes effect`() = runBlocking {
        val prefs = preferences(mutablePreferencesOf(paragraphs to 0))
        prefs.markAsReadStrategy.set(MarkAsReadStrategy.PARAGRAPHS_FROM_END)
        assertEquals(MarkAsReadStrategy.PARAGRAPHS_FROM_END to 1, prefs.current())
    }

    @Test
    fun `other choices are left alone`() = runBlocking {
        assertEquals(MarkAsReadStrategy.PARAGRAPHS_FROM_END to 3, preferences(emptyPreferences()).current())
        val prefs = preferences(mutablePreferencesOf(paragraphs to 0, strategy to "PERCENT"))
        assertEquals(MarkAsReadStrategy.PERCENT to 0, prefs.current())
        prefs.markAsReadParagraphsFromEnd.set(7)
        prefs.markAsReadStrategy.set(MarkAsReadStrategy.PARAGRAPHS_FROM_END)
        assertEquals(MarkAsReadStrategy.PARAGRAPHS_FROM_END to 7, prefs.current())
    }
}
