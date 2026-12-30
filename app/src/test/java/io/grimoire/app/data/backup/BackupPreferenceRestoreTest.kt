package io.grimoire.app.data.backup

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import io.grimoire.app.data.preferences.READING_HISTORY_CLEARED_AT_KEY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class BackupPreferenceRestoreTest {
    @Test fun `wrong types cannot poison current readers even on a fresh device`() {
        val prefs = mutablePreferencesOf()
        restoreBackupPreferences(prefs, listOf(
            BackupPreference("reader_font_size", "s", "old-string"),
            BackupPreference("source.uninstalled.password", "b", "true"),
            BackupPreference("tour_completed_reader", "b", "true"),
            BackupPreference("theme_mode", "s", "DARK"),
        ))
        assertNull(prefs[intPreferencesKey("reader_font_size")])
        assertNull(prefs[stringPreferencesKey("source.uninstalled.password")])
        assertNull(prefs[intPreferencesKey("tour_completed_reader")])
        assertEquals("DARK", prefs[stringPreferencesKey("theme_mode")])
    }

    @Test fun `bad entries are skipped independently and valid legacy credentials still restore`() {
        val prefs = mutablePreferencesOf(intPreferencesKey("reader_font_size") to 20,
            booleanPreferencesKey("extension_private_flag") to false,
            booleanPreferencesKey("source.installed.content_languages_override") to false)
        restoreBackupPreferences(prefs, listOf(
            BackupPreference("reader_font_size", "s", "bad"),
            BackupPreference("extension_private_flag", "s", "bad"),
            BackupPreference("source.installed.content_languages_override", "s", "bad"),
            BackupPreference("download_concurrency", "i", "not-a-number"),
            BackupPreference("hidden_pin_hash", "s", "a".repeat(64)),
            BackupPreference("hidden_pin_salt", "s", "test-salt"),
            BackupPreference("source.uninstalled.password", "s", "test-password"),
            BackupPreference("reader_paragraph_spacing", "i", "24"),
        ))
        assertEquals(20, prefs[intPreferencesKey("reader_font_size")])
        assertFalse(prefs[booleanPreferencesKey("extension_private_flag")]!!)
        assertFalse(prefs[booleanPreferencesKey("source.installed.content_languages_override")]!!)
        assertNull(prefs[intPreferencesKey("download_concurrency")])
        assertEquals("a".repeat(64), prefs[stringPreferencesKey("hidden_pin_hash")])
        assertEquals("test-password", prefs[stringPreferencesKey("source.uninstalled.password")])
        assertEquals(24, prefs[intPreferencesKey("reader_paragraph_spacing")])
    }

    @Test fun `dotted legacy extension keys and unloaded source flags retain their scalar types`() {
        val prefs = mutablePreferencesOf()
        restoreBackupPreferences(prefs, listOf(
            BackupPreference("source.uninstalled.oauth.content_languages_override", "s", "test-value"),
            BackupPreference("source.uninstalled.content_languages_override", "b", "true"),
        ))
        assertEquals("test-value", prefs[stringPreferencesKey("source.uninstalled.oauth.content_languages_override")])
        assertEquals(true, prefs[booleanPreferencesKey("source.uninstalled.content_languages_override")])
    }


    @Test fun `migration completion from another device never restores or exports`() {
        val prefs = mutablePreferencesOf()
        listOf("source_ids_pkg_derived_v1", "source_ids_pkg_derived_v2").forEach { key ->
            assertFalse(shouldExportPreference(key))
            restoreBackupPreferences(prefs, listOf(BackupPreference(key, "b", "true")))
            assertNull(prefs[booleanPreferencesKey(key)])
        }
    }

    @Test fun `reading history clear timestamp never exports and never overwrites local clear on restore`() {
        assertFalse(shouldExportPreference(READING_HISTORY_CLEARED_AT_KEY))
        val key = longPreferencesKey(READING_HISTORY_CLEARED_AT_KEY)
        val prefs = mutablePreferencesOf(key to 5000L)
        restoreBackupPreferences(prefs, listOf(BackupPreference(READING_HISTORY_CLEARED_AT_KEY, "l", "100")))
        assertEquals(5000L, prefs[key])
    }

}
