package io.grimoire.app.data.backup

import io.grimoire.app.data.local.SOURCE_ID_MIGRATION_KEY_PREFIX
import io.grimoire.app.data.preferences.AUTO_UPLOAD_SOURCE_BOOKS
import io.grimoire.app.data.preferences.CLOUD_INTRO_SEEN_KEY
import io.grimoire.app.data.preferences.READING_HISTORY_CLEARED_AT_KEY
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey

internal fun restoreBackupPreferences(prefs: MutablePreferences, preferences: List<BackupPreference>) {
    for (p in preferences) {
        if (p.key in localExtensionPreferences ||
            p.key == AUTO_UPLOAD_SOURCE_BOOKS ||
            p.key == CLOUD_INTRO_SEEN_KEY ||
            p.key == READING_HISTORY_CLEARED_AT_KEY ||
            p.key.startsWith(AUTOMATIC_BACKUP_REGISTRY_PREFIX) ||
            p.key.startsWith(SOURCE_ID_MIGRATION_KEY_PREFIX)) continue
        if (p.key.startsWith("source.") && p.type != "s" && p.type != "b") continue
        val expected = expectedBackupPreferenceType(p.key) ?: prefs.asMap().entries
            .firstOrNull { it.key.name == p.key }?.value?.let(::storedPreferenceType)
        if (expected != null && p.type != expected) continue
        when (p.type) {
            "b" -> p.value?.toBooleanStrictOrNull()?.let { prefs[booleanPreferencesKey(p.key)] = it }
            "i" -> p.value?.toIntOrNull()?.let { prefs[intPreferencesKey(p.key)] = it }
            "l" -> p.value?.toLongOrNull()?.let { prefs[longPreferencesKey(p.key)] = it }
            "f" -> p.value?.toFloatOrNull()?.let { prefs[floatPreferencesKey(p.key)] = it }
            "d" -> p.value?.toDoubleOrNull()?.let { prefs[doublePreferencesKey(p.key)] = it }
            "s" -> p.value?.let { prefs[stringPreferencesKey(p.key)] = it }
            "ss" -> p.stringSet?.let { prefs[stringSetPreferencesKey(p.key)] = it.toSet() }
        }
    }
}
