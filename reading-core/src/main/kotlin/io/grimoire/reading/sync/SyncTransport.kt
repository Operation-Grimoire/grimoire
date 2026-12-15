package io.grimoire.reading.sync

/** One request to the sync service. A [body] is JSON. */
class SyncHttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: String? = null,
)

/** What the service answered, whatever the status. */
class SyncHttpResponse(
    val status: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
)

/**
 * Carries one request to the sync service. A platform gives [HttpSyncRemote] the
 * HTTP client it already has.
 *
 * It returns the answer whatever its status, and throws [java.io.IOException] when
 * no answer arrived.
 */
fun interface SyncTransport {
    suspend fun send(request: SyncHttpRequest): SyncHttpResponse
}
