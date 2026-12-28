package io.grimoire.app.data.sync

import io.grimoire.reading.sync.SyncHttpRequest
import io.grimoire.reading.sync.SyncHttpResponse
import io.grimoire.reading.sync.SyncTransport
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The sync service reached with the app's HTTP client.
 *
 * It follows no redirect. The service sends none, and one would take the library,
 * and the sign-in with it, to an address nobody checked. A redirect is returned as
 * the answer it is.
 */
class OkHttpSyncTransport(client: OkHttpClient) : SyncTransport {
    private val client = client.newBuilder().followRedirects(false).followSslRedirects(false).build()

    override suspend fun send(request: SyncHttpRequest): SyncHttpResponse {
        // With no media type of its own, the body goes out under the header the request names.
        val body = request.body?.toByteArray(Charsets.UTF_8)?.toRequestBody(null)?.let { if (request.once) OneShot(it) else it }
        val call = client.newCall(
            Request.Builder().url(request.url)
                .apply { request.headers.forEach { (name, value) -> header(name, value) } }
                .method(request.method, body)
                .build(),
        )
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        // Nobody waits for the answer of a sync that was cancelled: it is not read.
                        if (!continuation.isActive) return
                        val answer = try {
                            val responseHeaders = it.headers.toMultimap().mapValues { (_, values) -> values.joinToString(", ") }
                            SyncHttpResponse(it.code, read(it), responseHeaders)
                        } catch (failure: Throwable) {
                            // Whatever went wrong, the sync hears of it. Left here, it would wait for ever.
                            if (continuation.isActive) continuation.resumeWithException(failure)
                            return
                        }
                        if (continuation.isActive) continuation.resume(answer)
                    }
                }
            })
        }
    }

    private fun read(response: Response): String {
        val body = response.body ?: return ""
        // More than any answer of the service's: this is something else, and not worth the memory.
        if (body.source().request(MAX_ANSWER + 1)) throw IOException("The answer is longer than $MAX_ANSWER bytes")
        return body.string()
    }

    /** OkHttp sends such a body no second time. */
    private class OneShot(private val body: RequestBody) : RequestBody() {
        override fun contentType() = body.contentType()
        override fun contentLength() = body.contentLength()
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
    }

    private companion object {
        const val MAX_ANSWER = 16L * 1024 * 1024
    }
}
