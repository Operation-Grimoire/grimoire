package io.grimoire.app.data.sync

import kotlinx.coroutines.runBlocking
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
}
