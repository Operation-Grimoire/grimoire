package io.grimoire.app.data.backup

import io.grimoire.app.data.local.SOURCE_ID_MIGRATION_KEY_PREFIX
import io.grimoire.app.data.preferences.gridColumnRange
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey

internal fun restoreBackupPreferences(prefs: MutablePreferences, preferences: List<BackupPreference>) {
    restoreOlderLock(prefs, preferences)
    for (p in preferences) {
        if (p.key in deviceOnlyPreferences ||
            p.key.startsWith(AUTOMATIC_BACKUP_REGISTRY_PREFIX) ||
            p.key.startsWith(SOURCE_ID_MIGRATION_KEY_PREFIX)) continue
        val range = gridColumnRange(p.key)
        if (range != null && p.value?.toIntOrNull()?.let { it in range } != true) continue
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

// Only older files can carry a PIN. Never combine pieces from different devices or
// displace a local lock, including an account change that has yet to be sent.
private fun restoreOlderLock(prefs: MutablePreferences, values: List<BackupPreference>) {
    val lock = stringPreferencesKey("hidden_pin_lock")
    val hash = stringPreferencesKey("hidden_pin_hash")
    val salt = stringPreferencesKey("hidden_pin_salt")
    if (!prefs[lock].isNullOrEmpty() || !prefs[hash].isNullOrEmpty() ||
        !prefs[stringPreferencesKey("hidden_pin_synced")].isNullOrEmpty() ||
        prefs[booleanPreferencesKey("hidden_pin_unsent")] == true) return
    fun value(key: Preferences.Key<String>) = values.singleOrNull { it.key == key.name && it.type == "s" }?.value.orEmpty()
    val saved = value(lock)
    if (HiddenCategoriesAuthManager.decodeLock(saved) != null) {
        prefs[lock] = saved
    } else {
        val oldHash = value(hash)
        val oldSalt = value(salt)
        if (oldSalt.isNotEmpty() && oldHash.matches(Regex("[0-9a-f]{64}"))) {
            prefs[hash] = oldHash
            prefs[salt] = oldSalt
        }
    }
}
