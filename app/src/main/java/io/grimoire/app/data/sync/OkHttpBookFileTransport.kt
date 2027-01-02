package io.grimoire.app.data.sync

import io.grimoire.reading.sync.BookFileTransport
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.source
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Book Locker files over the app's HTTP client, to and from presigned URLs. It sends the
 * headers it is given and nothing of the account's: the client's interceptors are left
 * out, so no token or cookie of another request goes along. It follows no redirect.
 *
 * Each call is one request: whoever repeats one asks again first whether it may go.
 */
class OkHttpBookFileTransport(client: OkHttpClient) : BookFileTransport {
    private val client = client.newBuilder()
        .apply { interceptors().clear(); networkInterceptors().clear() }
        .cookieJar(okhttp3.CookieJar.NO_COOKIES)
        .followRedirects(false)
        .followSslRedirects(false)
        // A connection left over from another request can be closed by now, and OkHttp finds out only by using it.
        // Every file gets a new one.
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .protocols(listOf(Protocol.HTTP_1_1))
        .retryOnConnectionFailure(false)
        // OkHttp repeats a request at once when an answer has "Retry-After: 0". It does not get to see that.
        .addNetworkInterceptor { chain -> chain.proceed(chain.request()).newBuilder().removeHeader("Retry-After").build() }
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    override suspend fun put(url: String, headers: Map<String, String>, length: Long, body: () -> InputStream): Int {
        val type = headers.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
        val content = object : RequestBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = length
            override fun isOneShot(): Boolean = true
            override fun writeTo(sink: BufferedSink) {
                body().source().use { sink.writeAll(it) }
            }
        }
        val request = Request.Builder().url(url)
            .apply {
                // OkHttp writes the length from the body; the rest go exactly as signed.
                headers.forEach { (name, value) -> if (!name.equals("Content-Length", ignoreCase = true)) header(name, value) }
                if (type != null) header("Content-Type", type)
            }
            .put(content)
            .build()
        return execute(client.newCall(request)).use { it.code }
    }

    override suspend fun <T> get(url: String, read: suspend (status: Int, length: Long?, body: InputStream) -> T): T {
        val call = client.newCall(Request.Builder().url(url).get().build())
        return execute(call).use {
            val body = it.body
            val stream = body?.byteStream() ?: java.io.ByteArrayInputStream(ByteArray(0))
            coroutineScope {
                // Reading blocks. Whoever stops the download does not wait for the rest of it, or for a silent server.
                val stop = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { call.cancel() } }
                try {
                    withContext(Dispatchers.IO) { read(it.code, body?.contentLength()?.takeIf { size -> size >= 0 }, stream) }
                } finally {
                    stop.cancel()
                }
            }
        }
    }

    private suspend fun execute(call: Call): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (continuation.isActive) continuation.resume(response) else response.close()
            }
        })
    }
}
