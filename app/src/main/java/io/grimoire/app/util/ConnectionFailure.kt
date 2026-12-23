package io.grimoire.app.util

import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** How a request failed before the other side answered it. */
enum class ConnectionFailure { OFFLINE, TIMEOUT }

/** The connection problem behind this failure, also where a source wrapped it, or null when there is none. */
fun Throwable.connectionFailure(): ConnectionFailure? {
    // A cause chain can loop; no real one is this long.
    generateSequence(this) { it.cause }.take(10).forEach { failure ->
        when (failure) {
            is UnknownHostException, is NoRouteToHostException, is ConnectException -> return ConnectionFailure.OFFLINE
            is SocketTimeoutException -> return ConnectionFailure.TIMEOUT
        }
    }
    return null
}
