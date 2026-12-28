package io.grimoire.reading.sync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** What happens around the account read that follows a 402. */
class PausedAccountTest {
    private val now = 1_700_000_000_000L
    private val db = SqliteSyncStore()
    private val posts = ArrayList<String>()
    private val seen = ArrayList<Pair<String, String?>>()
    private var paused = false
    private var devices: Long = 0
    private val reached = CompletableDeferred<Unit>()
    private var answer: CompletableDeferred<Unit>? = null
    private val forced = ArrayList<Boolean>()
    private val features = """"features":{"extensions":true},"serverTime":"2026-12-25T00:00:00Z""""

    private val transport = SyncTransport { request ->
        seen += "${request.method} ${request.url.substringAfter("example.org")}".substringBefore('?') to request.headers["authorization"]
        when {
            request.url.endsWith("/v1/account") -> {
                reached.complete(Unit)
                answer?.await()
                SyncHttpResponse(200, """{"account":{"status":"active","createdAt":"now","entitlements":{"devices":$devices},
                    "usage":{"novels":0,"chapterStates":0,"categories":0,"sources":0,"devices":1}}}""")
            }
            request.method == "PUT" -> SyncHttpResponse(200, "{}")
            request.method == "POST" -> {
                posts += request.body!!
                if (paused) refusal else SyncHttpResponse(503, "{}")
            }
            paused -> refusal
            else -> SyncHttpResponse(200, """{"changes":[],"cursor":"c1.1.0","upToDate":true,$features}""")
        }
    }
    private val refusal = SyncHttpResponse(402, """{"__type":"ServiceQuotaExceededException","quotaCode":"devices"}""")

    private fun engine(store: SyncStore = db) = SyncEngine(
        "owner", SyncDevice(SyncDevice.Platform.ANDROID, "1"), store,
        HttpSyncRemote.withRefresh("https://sync.example.org", { forced += it; "token-owner" }, transport),
        SyncClock.wallOnly { now }, Random(3), extensionsEnabled = { true },
    )

    private val edit = SyncEdit.PutCategory("cat_good", "Good", 0, false)

    @Test fun signOutDuringTheAccountReadEndsQuietlyAndKeepsTheFrozenPush() = runBlocking {
        val engine = engine()
        engine.sync()
        engine.queue(edit)
        paused = true
        answer = CompletableDeferred()
        val running = async { runCatching { engine.sync() } }
        withTimeout(5_000) { reached.await() }
        withTimeout(5_000) { engine.invalidateExtensionSession(dropEdits = false) }
        withTimeout(5_000) { running.await() }
        val frozen = db.outbox.values.single()
        assertNotNull(frozen.batch)
        assertNull(frozen.rejection)
        assertEquals(1, posts.size)
        // The next process sends the very same request.
        answer = null
        val again = runCatching { engine(SqliteSyncStore(db.database)).sync() }.exceptionOrNull() as SyncRemoteException
        assertEquals(SyncPause.PLAN_ENDED, again.pause)
        assertEquals(1, posts.distinct().size)
        assertTrue(forced.none { it })
        assertTrue(seen.all { it.second == "Bearer token-owner" })
    }

    @Test fun libraryWorkDuringTheAccountReadOfAnExtensionPushDoesNotHideTheRefusal() = runBlocking {
        val engine = engine()
        engine.sync()
        engine.queueRepoAdd("https://repo.example.org/index.json", ExtensionPlatform.ANDROID)
        paused = true
        answer = CompletableDeferred()
        val running = async { runCatching { engine.sync() } }
        withTimeout(5_000) { reached.await() }
        answer = null
        engine.signalLibraryWork()
        val failure = withTimeout(5_000) { running.await() }.exceptionOrNull() as SyncRemoteException
        assertEquals("devices", failure.quotaCode)
        assertEquals(SyncPause.PLAN_ENDED, failure.pause)
        assertNotNull(db.outbox.values.single().batch)
    }

    @Test fun oneRefusedSyncAsksForTheAccountOnceOrTwiceAndNeverRefreshesTheToken() = runBlocking {
        val engine = engine()
        engine.sync()
        engine.queue(edit)
        paused = true
        devices = 10
        seen.clear()
        val failure = runCatching { engine.sync() }.exceptionOrNull() as SyncRemoteException
        assertEquals(SyncPause.DEVICE, failure.pause)
        assertTrue(seen.toString(), seen.count { it.first == "GET /v1/account" } in 1..2)
        assertTrue(forced.none { it })
    }

    @Test fun otherLimitsNeverReadTheAccountAndNeverPause() = runBlocking {
        for (body in listOf(
            """{"quotaCode":"novels"}""", """{"quotaCode":"sources"}""", """{"reason":"history_window"}""", "{}", "no json",
            """{"quotaCode":"book_storage","bookStorageLimitBytes":500}""", """{"quotaCode":"book_storage"}""",
        )) {
            var requests = 0
            val wire = SyncTransport { requests++; SyncHttpResponse(402, body) }
            val remote = HttpAccountRemote("https://sync.example.org", { "t" }, wire)
            val failure = runCatching { remote.deleteDevice("dev_a") }.exceptionOrNull() as SyncRemoteException
            assertEquals(body, RemoteFailure.QUOTA_EXCEEDED, failure.failure)
            assertNull(body, failure.pause)
            assertEquals(body, 1, requests)
        }
    }

    @Test fun aRefusedLiveTicketKeepsItsReason() = runBlocking {
        val wire = SyncTransport { request ->
            if (request.method == "POST") refusal else transport.send(request)
        }
        val failure = runCatching { HttpCellRemote("https://sync.example.org", { "t" }, wire).wsTicket("dev") }
            .exceptionOrNull() as SyncRemoteException
        assertEquals(SyncPause.PLAN_ENDED, failure.pause)
        assertTrue(failure.failure in SyncNudgeClient.STOPPING)
    }
}
