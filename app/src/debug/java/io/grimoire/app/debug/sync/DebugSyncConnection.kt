package io.grimoire.app.debug.sync

import io.grimoire.app.data.sync.SyncConnection
import io.grimoire.reading.sync.SyncSession

/** What a developer gave `adb` to sync with: an address, an account name and the one token there is. */
internal data class DebugSyncConnection(
    val endpoint: String,
    val token: String,
    val account: String,
    val intervalMillis: Long = SyncConnection.DEFAULT_INTERVAL,
) {
    /** The connection as the runner takes it. Nothing can refresh the token: a refused one stays refused. */
    val connection = SyncConnection(
        SyncSession(account, endpoint) { forceRefresh -> token.takeUnless { forceRefresh } }, intervalMillis,
    )

    /** The token stays out of logs. */
    override fun toString() = "DebugSyncConnection(endpoint=$endpoint, account=$account, intervalMillis=$intervalMillis)"
}
