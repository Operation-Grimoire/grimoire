package io.grimoire.reading.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** `GET /v1/bootstrap`, `POST /v1/ws-ticket` and the address rules they share. */
class SyncCellTest {
    private class Wire : SyncTransport {
        val requests = ArrayList<SyncHttpRequest>()
        private val answers = ArrayDeque<() -> SyncHttpResponse>()

        fun answer(body: String, status: Int = 200) = answers.addLast { SyncHttpResponse(status, body) }
        fun fail(failure: IOException) = answers.addLast { throw failure }

        override suspend fun send(request: SyncHttpRequest): SyncHttpResponse {
            requests += request
            return answers.removeFirst()()
        }
    }

    private fun failure(block: suspend () -> Unit): SyncRemoteException = try {
        runBlocking { block() }
        throw AssertionError("No failure")
    } catch (failure: SyncRemoteException) {
        failure
    }

    private val tokens = ArrayList<Boolean>()
    private fun token(values: List<String?>): suspend (Boolean) -> String? {
        val queue = ArrayDeque(values)
        return { force -> tokens += force; queue.removeFirst() }
    }

    private val unauthenticated = """{"__type":"AccessDeniedException","reason":"unauthenticated","message":"Expired"}"""

    @Test fun bootstrapReadsTheCell() = runBlocking {
        val wire = Wire()
        wire.answer("""{"homeRegion":"us-east-1","apiUrl":"https://api.grimoireapp.org/","wsUrl":"wss://ws.grimoireapp.org"}""")
        val cell = HttpCellRemote("https://api.grimoireapp.org", token(listOf("id-1")), wire).bootstrap()
        assertEquals(SyncBootstrap("us-east-1", "https://api.grimoireapp.org", "wss://ws.grimoireapp.org"), cell)
        assertEquals("https://api.grimoireapp.org", cell.apiUrl)
        val request = wire.requests.single()
        assertEquals("GET", request.method)
        assertEquals("https://api.grimoireapp.org/v1/bootstrap", request.url)
        assertEquals("Bearer id-1", request.headers["authorization"])
        assertEquals(HttpSyncRemote.API_VERSION, request.headers["crucible-version"])
        assertNull(request.body)
    }

    @Test fun bootstrapRefreshesARefusedTokenOnce() = runBlocking {
        val wire = Wire()
        wire.answer(unauthenticated, 401)
        wire.answer("""{"homeRegion":"eu-central-1","apiUrl":"https://eu.example","wsUrl":"wss://ws.eu.example"}""")
        val cell = HttpCellRemote("https://api.example", token(listOf("old", "new")), wire).bootstrap()
        assertEquals("https://eu.example", cell.apiUrl)
        assertEquals(listOf(false, true), tokens)
        assertEquals(listOf("Bearer old", "Bearer new"), wire.requests.map { it.headers["authorization"] })
    }

    @Test fun bootstrapStopsAfterOneRefresh() {
        val wire = Wire()
        wire.answer(unauthenticated, 401)
        wire.answer(unauthenticated, 401)
        val refused = failure { HttpCellRemote("https://api.example", token(listOf("old", "new")), wire).bootstrap() }
        assertEquals(RemoteFailure.SIGNED_OUT, refused.failure)
        assertEquals(2, wire.requests.size)
    }

    @Test fun bootstrapMapsRefusalsAndNetworkFailures() {
        val wire = Wire()
        wire.answer("""{"__type":"AccessDeniedException","reason":"account_deleting"}""", 403)
        assertEquals(RemoteFailure.ACCOUNT_DELETING, failure { HttpCellRemote("https://a.example", token(listOf("t")), wire).bootstrap() }.failure)
        wire.fail(IOException("offline"))
        assertEquals(RemoteFailure.UNAVAILABLE, failure { HttpCellRemote("https://a.example", token(listOf("t")), wire).bootstrap() }.failure)
        wire.answer("""{"__type":"InternalServerException"}""", 500)
        assertEquals(RemoteFailure.UNAVAILABLE, failure { HttpCellRemote("https://a.example", token(listOf("t")), wire).bootstrap() }.failure)
    }

    @Test fun bootstrapRefusesUnsafeOrMissingAddresses() {
        val answers = listOf(
            """{"homeRegion":"us-east-1","apiUrl":"http://api.example","wsUrl":"wss://ws.example"}""",
            """{"homeRegion":"us-east-1","apiUrl":"https://api.example","wsUrl":"ws://ws.example"}""",
            """{"homeRegion":"us-east-1","apiUrl":"https://api.example","wsUrl":"https://ws.example"}""",
            """{"homeRegion":"us-east-1","apiUrl":"https://user@api.example","wsUrl":"wss://ws.example"}""",
            """{"homeRegion":"us-east-1","apiUrl":"https://api.example?x=1","wsUrl":"wss://ws.example"}""",
            """{"homeRegion":"us-east-1","wsUrl":"wss://ws.example"}""",
            """{"homeRegion":"us-east-1","apiUrl":"https://api.example"}""",
            """not json""",
        )
        for (answer in answers) {
            val wire = Wire()
            wire.answer(answer)
            val refused = failure { HttpCellRemote("https://a.example", token(listOf("t")), wire).bootstrap() }
            assertEquals(answer, RemoteFailure.UNAVAILABLE, refused.failure)
        }
    }

    @Test fun addressesAreSecureOrLoopback() {
        assertTrue(SyncUrls.isApiUrl("https://api.grimoireapp.org"))
        assertTrue(SyncUrls.isApiUrl("http://127.0.0.1:8080"))
        assertTrue(SyncUrls.isApiUrl("http://localhost:8080/"))
        assertTrue(SyncUrls.isApiUrl("http://[::1]:8080"))
        assertFalse(SyncUrls.isApiUrl("http://api.grimoireapp.org"))
        assertFalse(SyncUrls.isApiUrl("http://127.0.0.1.example.com"))
        assertFalse(SyncUrls.isApiUrl("wss://api.grimoireapp.org"))
        assertTrue(SyncUrls.isWsUrl("wss://ws.grimoireapp.org"))
        assertTrue(SyncUrls.isWsUrl("ws://127.0.0.1:9000"))
        assertTrue(SyncUrls.isWsUrl("ws://localhost:9000"))
        assertTrue(SyncUrls.isWsUrl("ws://[::1]:9000"))
        assertFalse(SyncUrls.isWsUrl("ws://ws.grimoireapp.org"))
        assertFalse(SyncUrls.isWsUrl("https://ws.grimoireapp.org"))
        assertFalse(SyncUrls.isWsUrl("wss://ws.grimoireapp.org?ticket=x"))
        assertFalse(SyncUrls.isWsUrl("wss://ws.grimoireapp.org#x"))
        assertFalse(SyncUrls.isWsUrl("not a url"))
        assertThrows(IllegalArgumentException::class.java) { SyncBootstrap("us-east-1", "http://api.example", "wss://ws.example") }
        assertThrows(IllegalArgumentException::class.java) { SyncBootstrap("us-east-1", "https://api.example", "ws://ws.example") }
        assertEquals("wss://ws.example", SyncBootstrap("r", "https://a.example/", "wss://ws.example/").wsUrl)
    }

    @Test fun aTicketIsAskedForThisDevice() = runBlocking {
        val wire = Wire()
        wire.answer("""{"wsUrl":"wss://ws.grimoireapp.org","ticket":"s3cr3t+/=","expiresAt":"2026-12-17T01:00:00Z"}""")
        val ticket = HttpCellRemote("https://api.grimoireapp.org", token(listOf("t")), wire).wsTicket("dev_1")
        val request = wire.requests.single()
        assertEquals("POST", request.method)
        assertEquals("https://api.grimoireapp.org/v1/ws-ticket", request.url)
        assertEquals("""{"deviceId":"dev_1"}""", request.body)
        assertEquals("application/json", request.headers["content-type"])
        assertEquals("wss://ws.grimoireapp.org", ticket.wsUrl)
        assertEquals("s3cr3t+/=", ticket.ticket)
        assertEquals("2026-12-17T01:00:00Z", ticket.expiresAt)
        assertEquals("wss://ws.grimoireapp.org?ticket=s3cr3t%2B%2F%3D", ticket.connectUrl("wss://other.example"))
    }

    @Test fun aTicketNeverShowsItself() {
        val ticket = WsTicket("wss://ws.example", "s3cr3t", "2026-12-17T01:00:00Z")
        assertFalse("s3cr3t" in ticket.toString())
        assertTrue("redacted" in ticket.toString())
        // An answer that does not read may quote the body: the failure leaves its words out.
        val wire = Wire()
        wire.answer("""{"wsUrl":"wss://ws.example","ticket":"s3cr3t",""")
        val refused = failure { HttpCellRemote("https://a.example", token(listOf("t")), wire).wsTicket("dev_1") }
        assertEquals(RemoteFailure.UNAVAILABLE, refused.failure)
        assertFalse("s3cr3t" in refused.toString())
        assertNull(refused.cause)
    }

    @Test fun aTicketRefreshesARefusedTokenOnceAndMapsRefusals() = runBlocking {
        val wire = Wire()
        wire.answer(unauthenticated, 401)
        wire.answer("""{"wsUrl":"wss://ws.example","ticket":"t1","expiresAt":"2026-12-17T01:00:00Z"}""")
        assertEquals("t1", HttpCellRemote("https://a.example", token(listOf("old", "new")), wire).wsTicket("dev_1").ticket)
        assertEquals(listOf(false, true), tokens)
        wire.answer("""{"__type":"ValidationException","reason":"device_not_registered"}""", 400)
        val refused = failure { HttpCellRemote("https://a.example", token(listOf("t")), wire).wsTicket("dev_1") }
        assertEquals(RemoteFailure.DEVICE_NOT_REGISTERED, refused.failure)
    }

    @Test fun aTicketWithoutASafeAddressFallsBackToTheSessions() {
        assertEquals("wss://ws.example?ticket=t", WsTicket(null, "t", null).connectUrl("wss://ws.example/"))
        assertNull(WsTicket("ws://ws.evil.example", "t", null).wsUrl)
        assertEquals("wss://ws.example?ticket=t", WsTicket("ws://ws.evil.example", "t", null).connectUrl("wss://ws.example"))
        assertEquals("ws://127.0.0.1:9?ticket=t", WsTicket("ws://127.0.0.1:9", "t", null).connectUrl(null))
        assertNull(WsTicket(null, "t", null).connectUrl(null))
        assertNull(WsTicket(null, "t", null).connectUrl("ws://ws.example"))
    }

    @Test fun framesAndCursorsRead() {
        assertEquals(NudgeFrame.Sync(7597), NudgeFrame.parse("""{"type":"sync","seq":7597}"""))
        assertEquals(NudgeFrame.Pong, NudgeFrame.parse("""{"type":"pong"}"""))
        assertEquals(NudgeFrame.Reconnect, NudgeFrame.parse("""{"type":"reconnect"}"""))
        assertNull(NudgeFrame.parse("""{"type":"sync","seq":"7597"}"""))
        assertNull(NudgeFrame.parse("""{"type":"sync","seq":-1}"""))
        assertNull(NudgeFrame.parse("""{"type":"sync"}"""))
        assertNull(NudgeFrame.parse("""{"type":"other","seq":1}"""))
        assertNull(NudgeFrame.parse("""[1,2]"""))
        assertNull(NudgeFrame.parse("""{"""))
        assertNull(NudgeFrame.parse(""))
        assertEquals("""{"action":"ping"}""", NudgeFrame.PING)
        assertEquals(7597L, cursorSeq("c1.3.7597"))
        assertEquals(12L, cursorSeq("c1.3.12.40"))
        assertNull(cursorSeq(null))
        assertNull(cursorSeq("c2.3.12"))
        assertNull(cursorSeq("c1.3"))
        assertNull(cursorSeq("c1.3.x"))
        assertNull(cursorSeq("opaque"))
    }
}
