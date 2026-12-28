package io.grimoire.app.data.sync

import io.grimoire.reading.sync.SyncHttpRequest
import io.grimoire.reading.sync.SyncHttpResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** [OkHttpSyncTransport] against a server on this machine that answers what a test tells it to. */
class OkHttpSyncTransportTest {
    private class Asked(val line: String, val headers: Map<String, String>, val body: String)

    /** One answer for each connection: a status, the headers and the body. */
    private class Server(private val answer: (Asked) -> Triple<Int, Map<String, String>, ByteArray>?) : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val asked = CopyOnWriteArrayList<Asked>()
        val url get() = "http://127.0.0.1:${socket.localPort}"

        init {
            thread(isDaemon = true) {
                while (true) {
                    val connection = try {
                        socket.accept()
                    } catch (_: IOException) {
                        return@thread
                    }
                    thread(isDaemon = true) { connection.use(::serve) }
                }
            }
        }

        private fun serve(connection: Socket) {
            val input = connection.getInputStream()
            val line = line(input)
            val headers = generateSequence { line(input).takeIf { it.isNotEmpty() } }
                .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
            val body = ByteArray(headers["content-length"]?.toInt() ?: 0).also { bytes ->
                var read = 0
                while (read < bytes.size) read += input.read(bytes, read, bytes.size - read).also { check(it >= 0) }
            }
            val request = Asked(line, headers, body.toString(Charsets.UTF_8))
            asked += request
            // Null: the server never answers, and holds the connection until the other side lets go.
            val (status, named, bytes) = answer(request) ?: run {
                while (input.read() >= 0) Unit
                return
            }
            val said = mapOf("content-length" to "${bytes.size}", "connection" to "close") + named
            val head = "HTTP/1.1 $status Said\r\n" + said.entries.joinToString("") { "${it.key}: ${it.value}\r\n" } + "\r\n"
            connection.getOutputStream().apply {
                write(head.toByteArray(Charsets.ISO_8859_1))
                write(bytes)
                flush()
            }
        }

        private fun line(input: InputStream): String {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val next = input.read()
                if (next < 0 || next == '\n'.code) break
                if (next != '\r'.code) bytes.write(next)
            }
            return bytes.toString("ISO-8859-1")
        }

        override fun close() = socket.close()
    }

    private val client = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()
    private val transport = OkHttpSyncTransport(client)
    private val servers = ArrayList<Server>()

    private fun server(answer: (Asked) -> Triple<Int, Map<String, String>, ByteArray>?) = Server(answer).also { servers += it }

    private fun said(status: Int, body: String, headers: Map<String, String> = emptyMap()) =
        Triple(status, headers, body.toByteArray(Charsets.UTF_8))

    private fun send(request: SyncHttpRequest): SyncHttpResponse = runBlocking { transport.send(request) }

    @After fun stop() {
        servers.forEach { it.close() }
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test fun aRequestGoesOutAsItIsGivenAndItsAnswerComesBack() {
        val server = server { asked ->
            if (asked.line.startsWith("GET")) {
                said(200, """{"changes":[],"name":"漢字 😀"}""")
            } else {
                said(409, """{"__type":"ConflictException"}""")
            }
        }
        val headers = mapOf("authorization" to "Bearer t-1", "crucible-version" to "2026-12-01", "accept" to "application/json")

        val pulled = send(SyncHttpRequest("GET", "${server.url}/v1/sync/changes?deviceId=dev_a&maxResults=200", headers))
        assertEquals(200, pulled.status)
        assertEquals("""{"changes":[],"name":"漢字 😀"}""", pulled.body)

        val pushed = send(
            SyncHttpRequest("POST", "${server.url}/v1/sync/push", headers + ("content-type" to "application/json"), """{"name":"漢字 😀"}"""),
        )
        assertEquals(409, pushed.status)
        assertEquals("""{"__type":"ConflictException"}""", pushed.body)
        send(SyncHttpRequest("PUT", "${server.url}/v1/devices/dev_a", headers + ("content-type" to "application/json"), "{}"))

        val (get, post, put) = server.asked
        assertEquals("GET /v1/sync/changes?deviceId=dev_a&maxResults=200 HTTP/1.1", get.line)
        assertEquals("POST /v1/sync/push HTTP/1.1", post.line)
        assertEquals("PUT /v1/devices/dev_a HTTP/1.1", put.line)
        for (asked in server.asked) for ((name, value) in headers) assertEquals(value, asked.headers[name])
        assertEquals("", get.body)
        assertNull(get.headers["content-type"])
        assertEquals("""{"name":"漢字 😀"}""", post.body)
        // The type the request names, and nothing the client adds to it.
        assertEquals("application/json", post.headers["content-type"])
        assertEquals("{}", put.body)
    }

    @Test fun responseHeadersIncludingRetryAfterAreForwarded() {
        val server = server {
            said(
                429,
                """{"__type":"ThrottlingException","message":"Slow down"}""",
                mapOf("Retry-After" to "45", "X-Request-Id" to "req-1"),
            )
        }
        val answer = send(SyncHttpRequest("GET", "${server.url}/v1/sync/changes?deviceId=dev_a&maxResults=200", emptyMap()))
        assertEquals(429, answer.status)
        assertEquals("45", answer.headers["retry-after"])
        assertEquals("req-1", answer.headers["x-request-id"])
    }

    /** A request that somebody was asked for goes out once, however soon the service wants it again. */
    @Test fun aRequestThatGoesOnceIsNotRepeated() {
        for (status in listOf(408, 503)) {
            val server = server { said(status, "Later", mapOf("Retry-After" to "0")) }
            assertEquals(status, send(SyncHttpRequest("POST", server.url, emptyMap(), "{}", once = true)).status)
            assertEquals(1, server.asked.size)
        }
    }

    @Test fun aRedirectIsAnAnswerAndIsNotFollowed() {
        val elsewhere = server { said(200, "{}") }
        for (status in listOf(301, 302, 307, 308)) {
            val server = server { said(status, "Moved", mapOf("location" to "${elsewhere.url}/v1/sync/push")) }
            val answer = send(
                SyncHttpRequest("POST", "${server.url}/v1/sync/push", mapOf("authorization" to "Bearer t-1"), """{"mutations":[]}"""),
            )
            assertEquals(status, answer.status)
            assertEquals("Moved", answer.body)
        }
        assertEquals(0, elsewhere.asked.size)
    }

    @Test fun noAnswerIsAFailureToReachTheService() {
        // The answer stops before it is whole.
        val cut = server { Triple(200, mapOf("content-length" to "100"), ByteArray(10)) }
        // More than the service ever says.
        val endless = server { Triple(200, emptyMap(), ByteArray(16 * 1024 * 1024 + 1)) }
        // Nothing listens there: the server that did has stopped.
        val gone = server { said(200, "{}") }.also { it.close() }
        for ((what, server) in listOf("cut short" to cut, "too long" to endless, "nothing" to gone)) {
            try {
                send(SyncHttpRequest("GET", "${server.url}/v1/account", emptyMap()))
                fail("An answer from the server that says $what")
            } catch (_: IOException) {
            }
        }
        // The longest answer it takes.
        val long = server { Triple(200, emptyMap(), ByteArray(16 * 1024 * 1024) { 'a'.code.toByte() }) }
        assertEquals(16 * 1024 * 1024, send(SyncHttpRequest("GET", long.url, emptyMap())).body.length)
    }

    @Test fun aSyncThatIsCancelledLetsGoOfItsRequest() {
        val arrived = CountDownLatch(1)
        val server = server {
            arrived.countDown()
            null
        }
        runBlocking {
            val sending = launch {
                transport.send(SyncHttpRequest("GET", "${server.url}/v1/account", emptyMap()))
                fail("An answer")
            }
            assertTrue(withContext(Dispatchers.IO) { arrived.await(10, TimeUnit.SECONDS) })
            sending.cancelAndJoin()
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (client.dispatcher.runningCallsCount() > 0 && System.nanoTime() < deadline) Thread.sleep(20)
        assertEquals(0, client.dispatcher.runningCallsCount())
    }
}
