package io.grimoire.app.data.backup

import io.grimoire.app.data.local.SOURCE_ID_MIGRATION_KEY_PREFIX
import io.grimoire.app.data.preferences.CLOUD_INTRO_SEEN_KEY
import io.grimoire.app.data.preferences.DOWNLOAD_PROBLEMS_KEY
import io.grimoire.app.data.preferences.READING_HISTORY_CLEARED_AT_KEY

private val deviceOnlyPreferences = setOf(
    "tts_elevenlabs_api_key",
    "hidden_pin_hash",
    "hidden_pin_salt",
    "hidden_biometric_enabled",
    DOWNLOAD_PROBLEMS_KEY,
    READING_HISTORY_CLEARED_AT_KEY,
    CLOUD_INTRO_SEEN_KEY,
)

// Source settings have no persisted password metadata. Exclude the entire namespace,
// including settings for extensions that are currently uninstalled.
internal fun shouldExportPreference(key: String): Boolean =
    !key.startsWith("source.") && !key.startsWith(AUTOMATIC_BACKUP_REGISTRY_PREFIX) &&
        !key.startsWith(SOURCE_ID_MIGRATION_KEY_PREFIX) && key !in deviceOnlyPreferences
