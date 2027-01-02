package io.grimoire.app.data.backup

import io.grimoire.app.data.local.SOURCE_ID_MIGRATION_KEY_PREFIX
import io.grimoire.app.data.preferences.AUTO_DOWNLOAD_LOCKER_BOOKS
import io.grimoire.app.data.preferences.AUTO_UPLOAD_SOURCE_BOOKS
import io.grimoire.app.data.preferences.CLOUD_INTRO_SEEN_KEY
import io.grimoire.app.data.preferences.DOWNLOAD_PROBLEMS_KEY
import io.grimoire.app.data.preferences.READING_HISTORY_CLEARED_AT_KEY

internal val localExtensionPreferences = setOf(
    "default_repos_seeded",
    "extension_tofu_trusted_signers",
    "extension_sync_owner",
    "sync_extensions_enabled",
    "sync_extensions_answered",
    "local_extension_dismissals",
    "local_extension_turned_down",
    "local_extension_removed",
)

internal val deviceOnlyPreferences = localExtensionPreferences + setOf(
    "tts_elevenlabs_api_key",
    "backup_folder_uri",
    "backup_enabled",
    "backup_last_auto_at",
    "backup_last_auto_file",
    "backup_last_auto_success",
    "backup_last_auto_message",
    "backup_notified_failure",
    "hidden_pin_lock",
    "hidden_pin_synced",
    "hidden_pin_unsent",
    "hidden_pin_changed",
    "library_selected_category_id",
    "downloads_paused",
    "library_update_last_run_at",
    "library_update_last_run_message",
    "library_update_last_run_success",
    "library_updates_last_seen_at",
    "library_first_lists_failed",
    "library_first_lists_empty",
    "library_first_lists_resting",
    "onboarding_done",
    "schedule_prefs_migrated_v1",
    "tts_device_voice_by_language",
    "hidden_pin_hash",
    "hidden_pin_salt",
    "hidden_biometric_enabled",
    DOWNLOAD_PROBLEMS_KEY,
    READING_HISTORY_CLEARED_AT_KEY,
    AUTO_UPLOAD_SOURCE_BOOKS,
    AUTO_DOWNLOAD_LOCKER_BOOKS,
    CLOUD_INTRO_SEEN_KEY,
)

// Source settings have no persisted password metadata. Exclude the entire namespace,
// including settings for extensions that are currently uninstalled.
internal fun shouldExportPreference(key: String): Boolean =
    !key.startsWith("source.") && !key.startsWith(AUTOMATIC_BACKUP_REGISTRY_PREFIX) &&
        !key.startsWith(SOURCE_ID_MIGRATION_KEY_PREFIX) && key !in deviceOnlyPreferences
