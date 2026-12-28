package io.grimoire.reading.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.IOException

/**
 * Shared HTTP request/response handling for [HttpSyncRemote] and [HttpAccountRemote]:
 * endpoint validation, standard headers, 1-shot forced token refresh on [RemoteFailure.SIGNED_OUT],
 * JSON response decoding, and error mapping.
 */
internal class SyncHttpClient(
    endpoint: String,
    private val token: suspend (forceRefresh: Boolean) -> String?,
    private val transport: SyncTransport,
    private val canRefresh: Boolean,
) {
    internal val endpoint = SyncUrls.requireApiUrl(endpoint)

    /**
     * Sends one request and returns the body of a 2xx answer. When [canRefresh] is true
     * and the service answers [RemoteFailure.SIGNED_OUT], asks [token] once with
     * `forceRefresh = true` and retries the request once.
     */
    suspend fun call(
        method: String,
        path: String,
        body: JsonObject? = null,
        /** Runs when the token is there and nothing but the request itself is left, for each request sent. */
        beforeSend: (suspend () -> Unit)? = null,
        /** An error of the operation's own, read before the ones every request shares; null passes. */
        special: ((SyncHttpResponse) -> Exception?)? = null,
    ): String {
        val bearer = fetchToken(forceRefresh = false)
            ?: throw SyncRemoteException(RemoteFailure.SIGNED_OUT, "Nobody is signed in")
        val first = sendOnce(method, path, body, bearer, beforeSend)
        if (first.status in 200..299) return first.body
        special?.invoke(first)?.let { throw it }
        val failure = refusal(first, path, bearer)
        if (failure.failure != RemoteFailure.SIGNED_OUT || !canRefresh) throw failure

        val refreshed = fetchToken(forceRefresh = true) ?: throw failure
        val second = sendOnce(method, path, body, refreshed, beforeSend)
        if (second.status in 200..299) return second.body
        special?.invoke(second)?.let { throw it }
        throw refusal(second, path, refreshed)
    }

    private suspend fun fetchToken(forceRefresh: Boolean): String? = try {
        token(forceRefresh)
    } catch (failure: IOException) {
        throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "Sync transport unavailable")
    }

    private suspend fun sendOnce(
        method: String, path: String, body: JsonObject?, bearer: String, beforeSend: (suspend () -> Unit)?,
        accountLookup: Boolean = false,
    ): SyncHttpResponse = try {
        val headers = buildMap {
            put("authorization", "Bearer $bearer")
            put("crucible-version", API_VERSION)
            put("accept", JSON)
            if (body != null) put("content-type", JSON)
        }
        val dispatch = currentCoroutineContext()[SyncDispatch]
        val request = SyncHttpRequest(
            method, endpoint + path, headers, body?.toString(), once = accountLookup || beforeSend != null || dispatch?.once == true,
        )
        dispatch?.check?.invoke(!accountLookup)
        beforeSend?.invoke()
        transport.send(request)
    } catch (failure: IOException) {
        throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "Sync transport unavailable")
    }

    /**
     * An answer that does not read is not a refusal: the service may have applied
     * the request. It is reported as [RemoteFailure.UNAVAILABLE], so the engine
     * sets no edit aside for it and asks again later.
     */
    fun <T> read(body: String, answer: (JsonObject) -> T): T = try {
        answer(Json.parseToJsonElement(body) as? JsonObject ?: throw IllegalArgumentException("Not an object"))
    } catch (failure: IllegalArgumentException) {
        throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "Unreadable sync response")
    }

    // One read with the same credentials. A refused read must never recurse, refresh the
    // session or replace the original failure. Keep the session fence and cancellation.
    private suspend fun entitledDevices(bearer: String): Long? = try {
        val answer = sendOnce("GET", ACCOUNT, null, bearer, null, accountLookup = true)
        if (answer.status in 200..299) read(answer.body, ::readAccountSummary).entitledDevices else null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (ended: SessionAbortedException) {
        throw ended
    } catch (changed: SyncAccountException) {
        throw changed
    } catch (_: Exception) {
        null
    }

    private suspend fun refusal(response: SyncHttpResponse, path: String, bearer: String): SyncRemoteException {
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
            "AccessDeniedException" -> when (reason) {
                "unauthenticated" -> RemoteFailure.SIGNED_OUT
                "account_not_provisioned" -> RemoteFailure.ACCOUNT_NOT_PROVISIONED
                "account_deleting" -> RemoteFailure.ACCOUNT_DELETING
                else -> RemoteFailure.ACCOUNT_UNAVAILABLE
            }
            "ConflictException" -> when (reason) {
                "cursor_expired" -> RemoteFailure.CURSOR_EXPIRED
                "request_in_flight" -> RemoteFailure.REQUEST_IN_FLIGHT
                "client_token_mismatch" -> RemoteFailure.TOKEN_MISMATCH
                else -> RemoteFailure.UNAVAILABLE
            }
            "ServiceQuotaExceededException", "PlanLimitException" -> RemoteFailure.QUOTA_EXCEEDED
            // The service is busy or failed, whatever status that came with: nothing is wrong with the request.
            "ThrottlingException", "InternalServerException" -> RemoteFailure.UNAVAILABLE
            // Another error of the service's, one a later service added, or the word
            // of something between here and it. Only a status that can be about what
            // the request holds reads as invalid: the engine may then send a push
            // again one edit at a time. The rest is worth the same request later.
            else -> when (response.status) {
                401 -> RemoteFailure.SIGNED_OUT
                402 -> RemoteFailure.QUOTA_EXCEEDED
                400, 413, 414, 422, 431 -> RemoteFailure.INVALID
                else -> RemoteFailure.UNAVAILABLE
            }
        }
        // The service names each field it refused by its path: "mutations/3/putNovel/snapshot/author".
        // Only a request it found invalid names edits.
        val unreadable = if (type != "ValidationException" || failure != RemoteFailure.INVALID) emptyList() else {
            (error["fieldList"] as? JsonArray).orEmpty()
                .mapNotNull { field -> (field as? JsonObject)?.text("name")?.let(EDIT_FIELD::matchEntire) }
                .mapNotNull { it.groupValues[1].toIntOrNull() }
                .distinct()
        }
        val retryAfterSeconds = if (type == "ThrottlingException" || response.status == 429) {
            error?.number("retryAfterSeconds")?.takeIf { it >= 0 }
                ?: response.header("retry-after")?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
        } else null
        val quotaCode = if (failure == RemoteFailure.QUOTA_EXCEEDED) {
            error?.text("quotaCode")?.takeIf { it.isNotEmpty() }
                ?: reason?.takeIf { it.isNotEmpty() }
        } else null
        return SyncRemoteException(
            failure = failure,
            message = "$failure (HTTP ${response.status})",
            unreadable = unreadable,
            retryAfterSeconds = retryAfterSeconds,
            quotaCode = quotaCode?.takeIf { CODE.matches(it) },
            throttled = type == "ThrottlingException",
        ).also {
            if (response.status == 402) {
                val devices = if (quotaCode == "devices" && path != ACCOUNT) entitledDevices(bearer) else null
                it.pause = SyncPause.forQuota(it.quotaCode, devices, error?.number("bookStorageLimitBytes"))
            }
        }
    }

    companion object {
        /** The version of the service's API this client speaks, sent with every request. */
        const val API_VERSION = "2026-12-01"
        private val CODE = Regex("[a-z_]{1,64}")
        private const val ACCOUNT = "/v1/account"
        private const val JSON = "application/json"

        /** The path of a field inside one edit of a push. */
        private val EDIT_FIELD = Regex("""mutations/(\d+)(/.*)?""")
        internal fun JsonObject.text(name: String): String? =
            (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

        internal fun JsonObject.number(name: String): Long? =
            (get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

        internal fun SyncHttpResponse.header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        /** Percent-encodes all but the characters a URL never needs encoded. */
        fun percent(text: String): String = buildString {
            for (byte in text.toByteArray(Charsets.UTF_8)) {
                val char = byte.toInt().toChar()
                if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in "-._~") append(char)
                else append('%').append("0123456789ABCDEF"[(byte.toInt() shr 4) and 15]).append("0123456789ABCDEF"[byte.toInt() and 15])
            }
        }
    }
}
