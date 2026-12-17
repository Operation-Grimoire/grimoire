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

    /** Stays on this device. */
    val biometricEnabled = store.getBoolean("hidden_biometric_enabled", false)
}
