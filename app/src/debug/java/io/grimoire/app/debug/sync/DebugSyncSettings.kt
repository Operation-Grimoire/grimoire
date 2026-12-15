package io.grimoire.app.debug.sync

import android.content.SharedPreferences
import androidx.core.content.edit
import io.grimoire.app.data.sync.SyncConnection

/** The debug build's sync connection, kept so that sync comes back on with the app. */
internal class DebugSyncSettings(private val preferences: SharedPreferences) {
    fun load(): DebugSyncConnection? {
        val endpoint = preferences.getString(ENDPOINT, null) ?: return null
        val token = preferences.getString(TOKEN, null) ?: return null
        val account = preferences.getString(ACCOUNT, null) ?: return null
        return runCatching {
            DebugSyncConnection(endpoint, token, account, preferences.getLong(INTERVAL, SyncConnection.DEFAULT_INTERVAL))
        }.getOrNull()
    }

    fun save(connection: DebugSyncConnection) {
        preferences.edit {
            putString(ENDPOINT, connection.endpoint)
            putString(TOKEN, connection.token)
            putString(ACCOUNT, connection.account)
            putLong(INTERVAL, connection.intervalMillis)
        }
    }

    fun clear() {
        preferences.edit { clear() }
    }

    private companion object {
        const val ENDPOINT = "endpoint"
        const val TOKEN = "token"
        const val ACCOUNT = "account"
        const val INTERVAL = "intervalMillis"
    }
}
