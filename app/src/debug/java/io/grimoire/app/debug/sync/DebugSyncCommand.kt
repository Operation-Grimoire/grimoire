package io.grimoire.app.debug.sync

import io.grimoire.app.data.sync.SyncConnection

/** A command sent to the debug build over `adb shell am broadcast`. */
internal sealed interface DebugSyncCommand {
    data class Start(val connection: DebugSyncConnection) : DebugSyncCommand
    data object Now : DebugSyncCommand
    data object Stop : DebugSyncCommand
    data object Leave : DebugSyncCommand
    data object Status : DebugSyncCommand

    companion object {
        const val PREFIX = "io.grimoire.app.debug.SYNC_"
        const val START = "${PREFIX}START"
        const val NOW = "${PREFIX}NOW"
        const val STOP = "${PREFIX}STOP"
        const val LEAVE = "${PREFIX}LEAVE"
        const val STATUS = "${PREFIX}STATUS"

        const val ENDPOINT = "endpoint"
        const val TOKEN = "token"
        const val ACCOUNT = "account"
        const val INTERVAL_SECONDS = "interval"

        /** The account a debug device syncs for when the command names none. */
        const val DEFAULT_ACCOUNT = "local"

        /**
         * The command of [action], with its string [extra]s. Null for an action that is not
         * one of these. Throws [IllegalArgumentException] for a start that lacks something.
         */
        fun parse(action: String?, extra: (String) -> String?): DebugSyncCommand? = when (action) {
            START -> {
                val endpoint = extra(ENDPOINT)?.trim()
                val token = extra(TOKEN)?.trim()
                require(!endpoint.isNullOrEmpty()) { "--es $ENDPOINT names the service, e.g. http://127.0.0.1:8787" }
                require(!token.isNullOrEmpty()) { "--es $TOKEN gives the bearer token the service printed" }
                val seconds = extra(INTERVAL_SECONDS)?.trim()?.let {
                    requireNotNull(it.toLongOrNull()) { "--es $INTERVAL_SECONDS is a whole number of seconds" }
                }
                Start(
                    DebugSyncConnection(
                        endpoint = endpoint,
                        token = token,
                        account = extra(ACCOUNT)?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_ACCOUNT,
                        intervalMillis = seconds?.times(1000) ?: SyncConnection.DEFAULT_INTERVAL,
                    ),
                )
            }
            NOW -> Now
            STOP -> Stop
            LEAVE -> Leave
            STATUS -> Status
            else -> null
        }
    }
}
