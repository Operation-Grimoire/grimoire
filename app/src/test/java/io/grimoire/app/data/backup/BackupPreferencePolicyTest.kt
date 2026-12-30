package io.grimoire.app.data.backup

import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupPreferencePolicyTest {
    @Test fun `credentials never travel including unknown extension settings`() {
        listOf("tts_elevenlabs_api_key", "hidden_pin_hash", "hidden_pin_salt",
            "hidden_biometric_enabled", "download_problems", "cloud_intro_seen",
            "source.uninstalled.extension.password",
            "source.unknown.future_setting").forEach { assertFalse(it, shouldExportPreference(it)) }
    }

    @Test fun `device-only cloud intro mark is not overwritten by backups`() {
        val restored = mutablePreferencesOf()
        restoreBackupPreferences(
            restored,
            listOf(BackupPreference("cloud_intro_seen", "b", "true")),
        )
        assertFalse(restored.contains(androidx.datastore.preferences.core.booleanPreferencesKey("cloud_intro_seen")))
    }

    @Test fun `restore cannot reset seeding or import approvals and sync choices`() {
        val seeded = androidx.datastore.preferences.core.booleanPreferencesKey("default_repos_seeded")
        val prefs = mutablePreferencesOf(seeded to true)
        val keys = listOf("extension_tofu_trusted_signers", "sync_extensions_enabled",
            "extension_sync_owner", "sync_extensions_answered", "local_extension_dismissals",
            "local_extension_turned_down", "local_extension_removed")
        restoreBackupPreferences(prefs, keys.map { BackupPreference(it, "s", "injected") } +
            BackupPreference(seeded.name, "b", "false"))
        assertEquals(true, prefs[seeded])
        assertEquals(1, prefs.asMap().size)
        (keys + seeded.name).forEach { assertFalse(shouldExportPreference(it)) }
    }

    @Test fun `portable preferences remain available`() {
        listOf("reader_font_size", "library_sort", "include_hidden_in_all").forEach {
            assertTrue(it, shouldExportPreference(it))
        }
    }

    @Test fun `older backups keep their credential entries for restore`() {
        val backup = Json.decodeFromString<BackupFile>("""{
            "version": 2, "createdAt": 1,
            "preferences": [
                {"key":"source.old.extension.password","type":"s","value":"test-password"},
                {"key":"hidden_pin_hash","type":"s","value":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"},
                {"key":"hidden_pin_salt","type":"s","value":"test-salt"}
            ]
        }""")
        val restored = mutablePreferencesOf()
        restoreBackupPreferences(restored, backup.preferences)
        assertEquals("test-password", restored[stringPreferencesKey("source.old.extension.password")])
        assertEquals("a".repeat(64), restored[stringPreferencesKey("hidden_pin_hash")])
        assertEquals("test-salt", restored[stringPreferencesKey("hidden_pin_salt")])
    }

}
