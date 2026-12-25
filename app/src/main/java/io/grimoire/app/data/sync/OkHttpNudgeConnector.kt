package io.grimoire.app.data.sync

import io.grimoire.reading.sync.NudgeConnector
import io.grimoire.reading.sync.NudgeRefusedException
import io.grimoire.reading.sync.NudgeSocket
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Sync Nudge WebSockets with the app's HTTP client. It follows no redirect, and its
 * failures never carry the URL, which holds a single-use ticket.
 */
class OkHttpNudgeConnector(client: OkHttpClient) : NudgeConnector {
    private val client = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        // The service's own ping keeps the socket: see SyncNudgeClient.
        .pingInterval(0, TimeUnit.MILLISECONDS)
        .build()

    override suspend fun connect(url: String): NudgeSocket = suspendCancellableCoroutine { continuation ->
        val socket = Socket()
        val request = try {
            Request.Builder().url(url).build()
        } catch (_: IllegalArgumentException) {
            continuation.resumeWithException(IOException("The nudge socket's address does not read"))
            return@suspendCancellableCoroutine
        }
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                // A waiter cancelled between here and its dispatch never gets the socket: close it.
                if (continuation.isActive) continuation.resume(socket) { _ -> socket.close() } else webSocket.cancel()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                socket.incoming.trySend(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(NORMAL, null)
                socket.incoming.close()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                socket.incoming.close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                socket.incoming.close()
                // OkHttp's own message may name the request: say only what kind of failure it was.
                val failure = if (response?.code == TOO_MANY) NudgeRefusedException() else {
                    IOException("The nudge socket failed (${t.javaClass.simpleName})")
                }
                if (continuation.isActive) continuation.resumeWithException(failure)
            }
        }
        socket.socket = client.newWebSocket(request, listener)
        continuation.invokeOnCancellation { socket.socket?.cancel() }
    }

    private class Socket : NudgeSocket {
        @Volatile var socket: WebSocket? = null
        override val incoming = Channel<String>(Channel.UNLIMITED)

        override fun send(text: String): Boolean = socket?.send(text) ?: false

        override fun close() {
            incoming.close()
            socket?.let { if (!it.close(NORMAL, null)) it.cancel() }
        }

        override fun toString() = "NudgeSocket"
    }

    private companion object {
        const val NORMAL = 1000

        /** The account holds as many sockets as it may. */
        const val TOO_MANY = 429
    }
}
