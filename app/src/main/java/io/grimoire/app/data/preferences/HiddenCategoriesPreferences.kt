package io.grimoire.app.data.preferences

import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class HiddenCategoriesPreferences @Inject constructor(store: PreferenceStore) {
    /**
     * The PIN as versions before synced PINs kept it: hex SHA-256 of [pinSalt] and the
     * PIN. Re-hashed into [pinLock] at the next unlock, then cleared.
     */
    val pinHash = store.getString("hidden_pin_hash", "")
    val pinSalt = store.getString("hidden_pin_salt", "")

    /** The PIN's PBKDF2 hash, as sync carries it ("algorithm:iterations:salt:verifier"), or empty for none. */
    val pinLock = store.getString("hidden_pin_lock", "")

    /**
     * Which synced lock [pinLock] last agreed with: "account:seq", or empty. Never synced:
     * it tells this device's own changes from the ones sync brought.
     */
    val syncedLock = store.getString("hidden_pin_synced", "")

    /**
     * A PIN set or removed here could not be queued for sync. Until it is, the PIN here is
     * the newest choice, over anything sync holds. Never synced.
     */
    val pinUnsent = store.getBoolean("hidden_pin_unsent", false)

    /**
     * Another device or the website changed or removed the PIN, and it has not been entered or set
     * here since. Never synced.
     */
    val pinChanged = store.getBoolean("hidden_pin_changed", false)

    /** Stays on this device. */
    val biometricEnabled = store.getBoolean("hidden_biometric_enabled", false)
}
