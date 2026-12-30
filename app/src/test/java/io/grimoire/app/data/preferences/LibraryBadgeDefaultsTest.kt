package io.grimoire.app.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryBadgeDefaultsTest {
    private fun store(stored: Preferences) = DataStorePreferenceStore(
        object : DataStore<Preferences> {
            override val data = flowOf(stored)
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                error("No writes expected")
        },
    )

    private fun preferences(stored: Preferences) = LibraryPreferences(store(stored))

    @Test fun fiveColumnsAreOnlyAvailableInTheLibrary() = runBlocking {
        val stored = store(mutablePreferencesOf(
            androidx.datastore.preferences.core.intPreferencesKey("library_grid_columns") to 5,
            androidx.datastore.preferences.core.intPreferencesKey("browse_grid_columns") to 5,
        ))
        assertEquals(5, LibraryPreferences(stored).gridColumns.changes().first())
        assertEquals(3, BrowsePreferences(stored).gridColumns.changes().first())
    }

    @Test fun invalidSavedGridSizesFallBackOnRead() = runBlocking {
        val grid = androidx.datastore.preferences.core.intPreferencesKey("library_grid_columns")
        for (value in listOf(0, -1, Int.MAX_VALUE)) {
            assertEquals(3, preferences(mutablePreferencesOf(grid to value)).gridColumns.changes().first())
        }
    }

    @Test
    fun `a cover shows how far a novel is read until more is asked for`() = runBlocking {
        val prefs = preferences(emptyPreferences())
        assertTrue(prefs.showUnreadBadge.changes().first())
        assertTrue(prefs.showReadBadge.changes().first())
        val others = listOf(
            prefs.showDownloadedBadge, prefs.showLockedBadge,
            prefs.showRatingBadge, prefs.showEpubBadge,
        )
        assertEquals(List(4) { false }, others.map { it.changes().first() })
    }

    @Test
    fun `badges the user chose stay`() = runBlocking {
        val prefs = preferences(mutablePreferencesOf(
            booleanPreferencesKey("library_show_unread_badge") to false,
            booleanPreferencesKey("library_show_read_badge") to false,
            booleanPreferencesKey("library_show_downloaded_badge") to true,
        ))
        assertFalse(prefs.showUnreadBadge.changes().first())
        assertFalse(prefs.showReadBadge.changes().first())
        assertTrue(prefs.showDownloadedBadge.changes().first())
    }
}
