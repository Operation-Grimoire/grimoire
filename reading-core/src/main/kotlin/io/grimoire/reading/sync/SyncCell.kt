package io.grimoire.reading.sync

import io.grimoire.reading.sync.SyncHttpClient.Companion.text
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Where an account's data lives: the answer of `GET /v1/bootstrap`. A client asks after
 * sign-in, keeps it with the session, and sends every later request to [apiUrl] and opens
 * its socket at [wsUrl]. It never builds an address from [homeRegion].
 *
 * Both addresses are checked when made ([SyncUrls]); an unsafe one throws
 * [IllegalArgumentException].
 */
class SyncBootstrap(homeRegion: String, apiUrl: String, wsUrl: String) {
    val homeRegion: String = homeRegion
    val apiUrl: String = SyncUrls.requireApiUrl(apiUrl)
    val wsUrl: String = SyncUrls.requireWsUrl(wsUrl)

    override fun equals(other: Any?): Boolean =
        other is SyncBootstrap && other.homeRegion == homeRegion && other.apiUrl == apiUrl && other.wsUrl == wsUrl

    override fun hashCode(): Int = (homeRegion.hashCode() * 31 + apiUrl.hashCode()) * 31 + wsUrl.hashCode()

    override fun toString() = "SyncBootstrap(homeRegion=$homeRegion, apiUrl=$apiUrl, wsUrl=$wsUrl)"
}

/**
 * A single-use ticket to open the Sync Nudge WebSocket: the answer of `POST /v1/ws-ticket`.
 * It lasts about 30 seconds and opens one socket, so a client asks for a new one before
 * every connect and reconnect.
 *
 * The [ticket] is a credential: [toString] leaves it out, and nothing here puts it in a
 * message or a log. [wsUrl] is null when the service named none, or one that is not safe
 * ([SyncUrls.isWsUrl]); the client then uses the session's.
 */
class WsTicket(wsUrl: String?, val ticket: String, val expiresAt: String?) {
    val wsUrl: String? = wsUrl?.takeIf(SyncUrls::isWsUrl)?.trimEnd('/')

    /**
     * The address to open: [wsUrl], else [fallback], with the ticket as its only query
     * parameter. Null when neither address is safe. Never log what this returns.
     */
    fun connectUrl(fallback: String?): String? {
        val base = wsUrl ?: fallback?.takeIf(SyncUrls::isWsUrl)?.trimEnd('/') ?: return null
        return "$base?ticket=${SyncHttpClient.percent(ticket)}"
    }

    override fun toString() = "WsTicket(wsUrl=$wsUrl, ticket=<redacted>, expiresAt=$expiresAt)"
}

/**
 * The cell endpoints of the service over HTTP: `GET /v1/bootstrap` and
 * `POST /v1/ws-ticket`. They share the sync client's headers, error mapping and 1-shot
 * forced token refresh on [RemoteFailure.SIGNED_OUT]. Failures are [SyncRemoteException]s.
 *
 * [endpoint] is the service's address: the default API before bootstrap, the cell's
 * [SyncBootstrap.apiUrl] after.
 */
class HttpCellRemote(
    endpoint: String,
    token: suspend (forceRefresh: Boolean) -> String?,
    transport: SyncTransport,
) {
    private val http = SyncHttpClient(endpoint, token, transport, canRefresh = true)

    constructor(session: SyncSession, transport: SyncTransport) : this(session.endpoint, session::idToken, transport)

    /** Where the account lives. An answer with an unsafe address is unreadable ([RemoteFailure.UNAVAILABLE]). */
    suspend fun bootstrap(): SyncBootstrap = http.read(http.call("GET", "/v1/bootstrap")) { body ->
        SyncBootstrap(
            homeRegion = body.required("homeRegion"),
            apiUrl = body.required("apiUrl"),
            wsUrl = body.required("wsUrl"),
        )
    }

    /**
     * A fresh ticket for this device's socket. [deviceId] is this device's registered id,
     * so the service never nudges a device about its own pushes.
     */
    suspend fun wsTicket(deviceId: String): WsTicket {
        val request = buildJsonObject { put("deviceId", JsonPrimitive(deviceId)) }
        return try {
            http.read(http.call("POST", "/v1/ws-ticket", request)) { body ->
                WsTicket(body.text("wsUrl"), body.required("ticket"), body.text("expiresAt"))
            }
        } catch (failure: SyncRemoteException) {
            // Nothing the service said about the request carries the ticket, but keep the
            // answer's own words out of a failure of the one call that returns a credential.
            throw SyncRemoteException(
                failure.failure,
                "The service gave no WebSocket ticket (${failure.failure})",
                retryAfterSeconds = failure.retryAfterSeconds,
                quotaCode = failure.quotaCode,
            ).also { it.pause = failure.pause }
        }
    }

    private fun JsonObject.required(name: String): String =
        text(name)?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("No $name")
}
