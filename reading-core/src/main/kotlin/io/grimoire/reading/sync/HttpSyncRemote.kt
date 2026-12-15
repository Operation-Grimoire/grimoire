package io.grimoire.reading.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException

/**
 * The sync service over HTTP, as version [API_VERSION] of its API defines it.
 *
 * [endpoint] is the service's address: HTTPS, or plain HTTP to this device itself,
 * so that the token never crosses a network in the clear. [token] gives the bearer
 * token for each request, or null when nobody is signed in. [transport] is the
 * platform's HTTP client.
 *
 * This class holds what goes over the wire and how each failure reads to the
 * engine, and nothing else: it keeps no state and sends nothing twice.
 */
class HttpSyncRemote(
    endpoint: String,
    private val token: suspend () -> String?,
    private val transport: SyncTransport,
) : SyncRemote {
    private val endpoint = endpoint.trimEnd('/')

    init {
        val address = try {
            URI(this.endpoint)
        } catch (_: URISyntaxException) {
            null
        }
        val host = address?.host
        require(host != null && address.rawUserInfo == null && address.rawQuery == null && address.rawFragment == null) {
            "The sync service's address is a scheme and a host, with a port and a path if it has them"
        }
        val scheme = address.scheme?.lowercase()
        require(scheme == "https" || (scheme == "http" && loopback(host))) {
            "The sync service is reached over HTTPS. Plain HTTP is for this device's own address only"
        }
    }

    override suspend fun register(deviceId: String, device: SyncDevice) {
        call("PUT", "/v1/devices/${percent(deviceId)}", registrationJson(device))
    }

    override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
        read(call("POST", "/v1/sync/push", pushJson(deviceId, clientToken, edits)), ::readPush)

    override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
        val query = buildString {
            append("deviceId=").append(percent(deviceId))
            if (cursor != null) append("&cursor=").append(percent(cursor))
            append("&maxResults=").append(limit.coerceIn(1, MAX_PAGE))
        }
        return read(call("GET", "/v1/sync/changes?$query"), ::readPull)
    }

    /** Sends one request and returns the body of a success. */
    private suspend fun call(method: String, path: String, body: JsonObject? = null): String {
        val response = try {
            val bearer = token() ?: throw SyncRemoteException(RemoteFailure.SIGNED_OUT, "Nobody is signed in")
            val headers = buildMap {
                put("authorization", "Bearer $bearer")
                put("crucible-version", API_VERSION)
                put("accept", JSON)
                if (body != null) put("content-type", JSON)
            }
            transport.send(SyncHttpRequest(method, endpoint + path, headers, body?.toString()))
        } catch (failure: IOException) {
            throw SyncRemoteException(RemoteFailure.UNAVAILABLE, failure.message, failure)
        }
        if (response.status !in 200..299) throw refusal(response)
        return response.body
    }

    /**
     * An answer that does not read is not a refusal: the service may have applied
     * the request. It is reported as [RemoteFailure.UNAVAILABLE], so the engine
     * sets no edit aside for it and asks again later.
     */
    private fun <T> read(body: String, answer: (JsonObject) -> T): T = try {
        answer(Json.parseToJsonElement(body) as? JsonObject ?: throw IllegalArgumentException("Not an object"))
    } catch (failure: IllegalArgumentException) {
        throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "An answer this version cannot read: ${failure.message}", failure)
    }

    private fun refusal(response: SyncHttpResponse): SyncRemoteException {
        val error = try {
            Json.parseToJsonElement(response.body) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        }
        // The name can come with its namespace.
        val type = error?.text("__type")?.substringAfterLast('#')
        val reason = error?.text("reason")
        val failure = when (type) {
            "ValidationException" ->
                if (reason == "device_not_registered") RemoteFailure.DEVICE_NOT_REGISTERED else RemoteFailure.INVALID
            "AccessDeniedException" ->
                if (reason == "unauthenticated") RemoteFailure.SIGNED_OUT else RemoteFailure.ACCOUNT_UNAVAILABLE
            "ConflictException" -> when (reason) {
                "cursor_expired" -> RemoteFailure.CURSOR_EXPIRED
                "request_in_flight" -> RemoteFailure.REQUEST_IN_FLIGHT
                "client_token_mismatch" -> RemoteFailure.TOKEN_MISMATCH
                else -> RemoteFailure.UNAVAILABLE
            }
            "ServiceQuotaExceededException" -> RemoteFailure.QUOTA_EXCEEDED
            // The service is busy or failed, whatever status that came with: nothing is wrong with the request.
            "ThrottlingException", "InternalServerException" -> RemoteFailure.UNAVAILABLE
            // Another error of the service's, one a later service added, or the word
            // of something between here and it. Only a status that can be about what
            // the request holds reads as invalid: the engine may then send a push
            // again one edit at a time. The rest is worth the same request later.
            else -> when (response.status) {
                401 -> RemoteFailure.SIGNED_OUT
                400, 413, 414, 422, 431 -> RemoteFailure.INVALID
                else -> RemoteFailure.UNAVAILABLE
            }
        }
        val said = error?.text("message") ?: "No message"
        // The service names each field it refused by its path: "mutations/3/putNovel/snapshot/author".
        // Only a request it found invalid names edits.
        val unreadable = if (type != "ValidationException" || failure != RemoteFailure.INVALID) emptyList() else {
            (error["fieldList"] as? JsonArray).orEmpty()
                .mapNotNull { field -> (field as? JsonObject)?.text("name")?.let(EDIT_FIELD::matchEntire) }
                .mapNotNull { it.groupValues[1].toIntOrNull() }
                .distinct()
        }
        return SyncRemoteException(
            failure, "$said (HTTP ${response.status}${reason?.let { ", $it" } ?: ""})", unreadable = unreadable,
        )
    }

    companion object {
        /** The version of the service's API this class speaks, sent with every request. */
        const val API_VERSION = "2026-12-01"

        /** The most records the service returns in one pull. */
        private const val MAX_PAGE = 500
        private const val JSON = "application/json"

        /** The path of a field inside one edit of a push. */
        private val EDIT_FIELD = Regex("""mutations/(\d+)(/.*)?""")
        private val LOOPBACK_V4 = Regex("""127(\.\d{1,3}){3}""")

        private fun loopback(host: String): Boolean =
            host.equals("localhost", ignoreCase = true) || host == "[::1]" || LOOPBACK_V4.matches(host)

        private fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

        /** Percent-encodes all but the characters a URL never needs encoded. */
        private fun percent(text: String): String = buildString {
            for (byte in text.toByteArray(Charsets.UTF_8)) {
                val char = byte.toInt().toChar()
                if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in "-._~") append(char)
                else append('%').append("0123456789ABCDEF"[(byte.toInt() shr 4) and 15]).append("0123456789ABCDEF"[byte.toInt() and 15])
            }
        }
    }
}
