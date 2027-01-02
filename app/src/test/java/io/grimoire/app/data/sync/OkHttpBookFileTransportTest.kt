package io.grimoire.app.data.sync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class OkHttpBookFileTransportTest {
    /** Another request of the app, such as a cover, leaves its connection in the pool, and the server closes it. */
    @Test fun aDownloadDoesNotFailOnAConnectionThatIsClosedByNow() = ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
        val answers = thread(isDaemon = true) {
            repeat(2) {
                server.accept().use { socket ->
                    val lines = socket.getInputStream().bufferedReader()
                    while (!lines.readLine().isNullOrEmpty()) Unit
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nbook".toByteArray())
                    socket.getOutputStream().flush()
                }
            }
        }
        val client = OkHttpClient()
        val url = "http://127.0.0.1:${server.localPort}/"
        client.newCall(Request.Builder().url(url).build()).execute().use { it.body!!.string() }
        val book = runBlocking { OkHttpBookFileTransport(client).get(url) { status, _, body -> status to String(body.readBytes()) } }
        assertEquals(200 to "book", book)
        answers.join()
        client.connectionPool.evictAll()
    }

    /** The server gives up a connection just when the upload would use it. An upload is not repeated, so it takes a new one. */
    @Test fun anUploadUsesNoConnectionOfAnotherRequest() = ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
        thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    socket.use {
                        val lines = it.getInputStream().bufferedReader()
                        val first = generateSequence { lines.readLine() }.takeWhile(String::isNotEmpty).toList()
                        if (first.first().startsWith("PUT")) repeat(4) { lines.read() }
                        it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray())
                        it.getOutputStream().flush()
                        lines.readLine() // Closed at the next request.
                    }
                }
            }
        }
        val client = OkHttpClient()
        val url = "http://127.0.0.1:${server.localPort}/"
        client.newCall(Request.Builder().url(url).build()).execute().use { it.body!!.string() }
        assertEquals(1, client.connectionPool.idleConnectionCount())
        val status = runBlocking { OkHttpBookFileTransport(client).put(url, emptyMap(), 4) { "book".byteInputStream() } }
        assertEquals(200, status)
        client.connectionPool.evictAll()
    }

    /** A download that is stopped does not wait for a server that went silent in the middle of the file. */
    @Test fun aStoppedDownloadEndsWhileTheServerIsSilent() = ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
        val silent = CompletableDeferred<Unit>()
        thread(isDaemon = true) {
            val socket = server.accept()
            val lines = socket.getInputStream().bufferedReader()
            while (!lines.readLine().isNullOrEmpty()) Unit
            socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 9\r\n\r\nbook".toByteArray())
            socket.getOutputStream().flush()
        }
        val client = OkHttpClient()
        runBlocking {
            val download = launch(Dispatchers.Default) {
                // It can end as a broken connection. BookLockerSync asks whether it was stopped (LockerShelfTest).
                runCatching {
                    OkHttpBookFileTransport(client).get("http://127.0.0.1:${server.localPort}/") { _, _, body ->
                        repeat(4) { body.read() }
                        silent.complete(Unit)
                        body.read()
                    }
                }
            }
            withTimeout(5_000) { silent.await() }
            withTimeout(5_000) { download.cancelAndJoin() }
        }
        client.connectionPool.evictAll()
    }
}
