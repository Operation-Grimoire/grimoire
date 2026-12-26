package io.grimoire.reading.sync

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Random

/** The Sync Nudge WebSocket loop, on a fake socket and virtual time. */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncNudgeClientTest {
    private class FakeSocket : NudgeSocket {
        override val incoming = Channel<String>(Channel.UNLIMITED)
        val sent = ArrayList<String>()
        var closed = false

        override fun send(text: String): Boolean {
            if (closed) return false
            sent += text
            return true
        }

        override fun close() {
            closed = true
            incoming.close()
        }

        fun receive(text: String) = incoming.trySend(text)
    }

    private val timing = NudgeTiming()
    private val sockets = ArrayList<FakeSocket>()
    private val urls = ArrayList<String>()
    private val tickets = ArrayList<String>()
    private var pulls = 0
    private var local: Long? = 10
    private var connectFailure: Exception? = null
    private val ticketFailures = ArrayDeque<Exception>()
    private var fetches = 0

    private fun client(wsUrl: String? = "wss://ws.example") = SyncNudgeClient(
        ticket = {
            ticketFailures.removeFirstOrNull()?.let { throw it }
            "ticket-${tickets.size + 1}".also { tickets += it }.let { WsTicket("wss://ws.example", it, null) }
        },
        wsUrl = wsUrl,
        connector = { url ->
            connectFailure?.let { throw it }
            urls += url
            FakeSocket().also { sockets += it }
        },
        cursorSeq = { local },
        pull = { pulls++ },
        random = Random(7),
        timing = timing,
    )

    /** With the fetch that stands in for a missing socket. */
    private fun fetchingClient() = SyncNudgeClient(
        ticket = { "ticket-${tickets.size + 1}".also { tickets += it }.let { WsTicket("wss://ws.example", it, null) } },
        wsUrl = null,
        connector = {
            connectFailure?.let { throw it }
            FakeSocket().also { sockets += it }
        },
        cursorSeq = { local },
        pull = { pulls++ },
        random = Random(7),
        timing = timing,
        fetch = { fetches++ },
    )

    private fun TestScope.started(client: SyncNudgeClient = client()) = backgroundScope.launch { client.run() }.also { runCurrent() }

    @Test fun eachConnectUsesAFreshTicketAndPullsToCatchUp() = runTest {
        started()
        assertEquals(listOf("wss://ws.example?ticket=ticket-1"), urls)
        assertEquals(1, pulls)
        sockets.last().close()
        runCurrent()
        advanceTimeBy(timing.backoffBase + 1)
        assertEquals(listOf("wss://ws.example?ticket=ticket-1", "wss://ws.example?ticket=ticket-2"), urls)
        assertEquals(2, pulls)
        assertEquals(2, tickets.size)
    }

    @Test fun nudgesInABurstBringOnePull() = runTest {
        started()
        pulls = 0
        val socket = sockets.single()
        socket.receive("""{"type":"sync","seq":11}""")
        socket.receive("""{"type":"sync","seq":12}""")
        runCurrent()
        advanceTimeBy(100)
        socket.receive("""{"type":"sync","seq":13}""")
        runCurrent()
        assertEquals(0, pulls)
        advanceTimeBy(timing.coalesce)
        assertEquals(1, pulls)
        advanceTimeBy(10_000)
        assertEquals(1, pulls)
        socket.receive("""{"type":"sync","seq":14}""")
        runCurrent()
        advanceTimeBy(timing.coalesce + 1)
        assertEquals(2, pulls)
    }

    @Test fun aNudgeTheCursorHasReachedIsIgnored() = runTest {
        started()
        pulls = 0
        val socket = sockets.single()
        socket.receive("""{"type":"sync","seq":10}""")
        socket.receive("""{"type":"sync","seq":3}""")
        runCurrent()
        advanceTimeBy(timing.coalesce + 1)
        assertEquals(0, pulls)
        // A device that cannot tell where its cursor is pulls on a nudge.
        local = null
        socket.receive("""{"type":"sync","seq":3}""")
        runCurrent()
        advanceTimeBy(timing.coalesce + 1)
        assertEquals(1, pulls)
    }

    @Test fun unknownAndMalformedFramesAreIgnored() = runTest {
        started()
        pulls = 0
        val socket = sockets.single()
        listOf("""{"type":"later"}""", "{", "[]", """{"type":"sync","seq":"99"}""").forEach(socket::receive)
        runCurrent()
        advanceTimeBy(timing.coalesce + 1)
        assertEquals(0, pulls)
        assertFalse(socket.closed)
    }

    @Test fun aPingEveryNineMinutesKeepsTheSocket() = runTest {
        started()
        val socket = sockets.single()
        advanceTimeBy(timing.pingInterval - 1)
        assertEquals(emptyList<String>(), socket.sent)
        advanceTimeBy(2)
        assertEquals(listOf("""{"action":"ping"}"""), socket.sent)
        socket.receive("""{"type":"pong"}""")
        runCurrent()
        advanceTimeBy(timing.pingInterval + 1)
        assertEquals(2, socket.sent.size)
        socket.receive("""{"type":"pong"}""")
        runCurrent()
        assertFalse(socket.closed)
        assertEquals(1, sockets.size)
    }

    @Test fun aPingWithoutPongReconnectsWithANewTicket() = runTest {
        started()
        val socket = sockets.single()
        advanceTimeBy(timing.pingInterval + timing.pongTimeout + 1)
        assertTrue(socket.closed)
        advanceTimeBy(timing.backoffBase + 1)
        assertEquals(2, sockets.size)
        assertEquals("wss://ws.example?ticket=ticket-2", urls.last())
        assertEquals(2, pulls)
    }

    @Test fun failuresBackOffExponentiallyWithJitterAndNeverStop() = runTest {
        connectFailure = IOException("refused")
        started()
        val waits = ArrayList<Long>()
        var last = testScheduler.currentTime
        repeat(12) {
            val before = tickets.size
            while (tickets.size == before) advanceTimeBy(1)
            waits += testScheduler.currentTime - last
            last = testScheduler.currentTime
        }
        for ((attempt, wait) in waits.withIndex()) {
            val ceiling = minOf(timing.backoffBase shl attempt, timing.backoffMax)
            assertTrue("wait $attempt was $wait", wait in ceiling / 2..ceiling)
        }
        assertTrue(waits.toSet().size > 1)
        assertEquals(0, pulls)
    }

    @Test fun ticketFailuresBackOffAndOnlyAccountRefusalsStop() = runTest {
        ticketFailures += SyncRemoteException(RemoteFailure.UNAVAILABLE)
        ticketFailures += SyncRemoteException(RemoteFailure.DEVICE_NOT_REGISTERED)
        ticketFailures += IOException("offline")
        val job = started()
        advanceTimeBy(60_000)
        assertEquals(1, sockets.size)
        assertTrue(job.isActive)

        for (failure in SyncNudgeClient.STOPPING) {
            ticketFailures += SyncRemoteException(failure)
            var ended: RemoteFailure? = null
            val run = backgroundScope.launch { ended = client().run() }
            runCurrent()
            assertFalse(run.isActive)
            assertEquals(failure, ended)
        }
    }

    @Test fun quotaExceededStopsImmediatelyWithoutReconnecting() = runTest {
        ticketFailures += SyncRemoteException(RemoteFailure.QUOTA_EXCEEDED, "Device limit", quotaCode = "device_limit")
        var ended: RemoteFailure? = null
        val run = backgroundScope.launch { ended = client().run() }
        runCurrent()
        assertFalse(run.isActive)
        assertEquals(RemoteFailure.QUOTA_EXCEEDED, ended)
        assertTrue(sockets.isEmpty())
        advanceTimeBy(timing.backoffMax * 5)
        assertTrue(tickets.isEmpty())
        assertTrue(sockets.isEmpty())
    }

    @Test fun aStableSocketStartsTheBackoffOver() = runTest {
        started()
        repeat(4) {
            sockets.last().close()
            runCurrent()
            advanceTimeBy(timing.backoffMax)
        }
        sockets.last().apply { advanceTimeBy(timing.stable + 1) }.close()
        runCurrent()
        val count = sockets.size
        advanceTimeBy(timing.backoffBase + 1)
        assertEquals(count + 1, sockets.size)
    }

    @Test fun cancellingClosesTheSocketAndStops() = runTest {
        val job = started()
        val socket = sockets.single()
        job.cancel()
        runCurrent()
        assertTrue(socket.closed)
        advanceTimeBy(timing.backoffMax * 10)
        assertEquals(1, sockets.size)
    }

    @Test fun anUnsafeTicketAddressFallsBackToTheSessions() = runTest {
        val client = SyncNudgeClient(
            ticket = { WsTicket("ws://ws.evil.example", "t", null) },
            wsUrl = "wss://ws.example",
            connector = { url -> urls += url; FakeSocket().also { sockets += it } },
            cursorSeq = { local },
            pull = { pulls++ },
            random = Random(1),
            timing = timing,
        )
        started(client)
        assertEquals(listOf("wss://ws.example?ticket=t"), urls)
    }

    @Test fun aRefusedSocketIsAskedForAgainMuchLaterAndLater() = runTest {
        connectFailure = NudgeRefusedException()
        started(fetchingClient())
        assertEquals(1, tickets.size)
        val waits = ArrayList<Long>()
        var last = testScheduler.currentTime
        repeat(7) {
            val before = tickets.size
            while (tickets.size == before) advanceTimeBy(1_000)
            waits += testScheduler.currentTime - last
            last = testScheduler.currentTime
        }
        for ((attempt, wait) in waits.withIndex()) {
            val ceiling = minOf(timing.refusedBase shl attempt, timing.refusedMax)
            assertTrue("wait $attempt was $wait", wait in ceiling / 2..ceiling + 1_000)
        }

        // A slot is free: the socket opens, catches up, and a later refusal starts from the beginning.
        connectFailure = null
        advanceTimeBy(timing.refusedMax + 1)
        assertEquals(1, sockets.size)
        assertEquals(1, pulls)
        connectFailure = NudgeRefusedException()
        sockets.single().close()
        advanceTimeBy(timing.backoffBase + 1)
        val asked = tickets.size
        connectFailure = null
        advanceTimeBy(timing.refusedBase + 1)
        assertEquals(asked + 1, tickets.size)
        assertEquals(2, sockets.size)
    }

    /** Whoever comes back to the app is not made to wait, but one who stays waits longer each time. */
    @Test fun aRefusedSocketIsTriedForAtOnceWhenTheClientRunsAgain() = runTest {
        connectFailure = NudgeRefusedException()
        val client = fetchingClient()
        repeat(4) { time ->
            val run = started(client)
            assertEquals(time + 1, tickets.size)
            assertEquals("What was missed is fetched at once", time + 1, fetches)
            run.cancel()
            runCurrent()
        }
        val from = testScheduler.currentTime
        started(client)
        while (tickets.size < 6) advanceTimeBy(1_000)
        assertTrue(testScheduler.currentTime - from >= timing.refusedMax / 2)
    }

    @Test fun someoneWhoComesBackCutsTheWaitShort() = runTest {
        for (failure in listOf(NudgeRefusedException(), IOException("offline"))) {
            connectFailure = failure
            tickets.clear(); sockets.clear(); fetches = 0; pulls = 0
            val client = fetchingClient()
            val run = started(client)
            // Long enough for the longest waits.
            advanceTimeBy(60 * 60_000L + 1)
            val tries = tickets.size
            fetches = 0
            client.retry()
            runCurrent()
            assertEquals(tries + 1, tickets.size)
            assertEquals(1, fetches)
            connectFailure = null
            client.retry()
            runCurrent()
            assertEquals(1, sockets.size)
            assertEquals(1, pulls)
            // An open socket is left alone, and the one after it is not hurried.
            client.retry()
            runCurrent()
            assertEquals(1, sockets.size)
            assertFalse(sockets.single().closed)
            run.cancel()
            runCurrent()
        }
    }

    @Test fun aSocketTheServiceGaveUpIsReplacedAtOnce() = runTest {
        started()
        val socket = sockets.single()
        advanceTimeBy(timing.pingInterval + 1)
        assertEquals(1, socket.sent.size)
        pulls = 0
        socket.receive("""{"type":"reconnect"}""")
        runCurrent()
        assertTrue(socket.closed)
        assertEquals(2, sockets.size)
        assertEquals("wss://ws.example?ticket=ticket-2", urls.last())
        assertFalse(sockets.last().closed)
        assertTrue("What was missed is fetched", pulls >= 1)
    }

    @Test fun aServiceThatGivesUpEachNewSocketIsNotAskedWithoutAPause() = runTest {
        started()
        repeat(6) { time ->
            sockets.last().receive("""{"type":"reconnect"}""")
            runCurrent()
            assertEquals(time + 1, sockets.size)
            while (sockets.size == time + 1) advanceTimeBy(100)
        }
        // Half of 1, 2, 4, 8, 16 and 32 seconds at the least.
        assertTrue(testScheduler.currentTime >= 31_500)
    }

    @Test fun whileNoSocketIsOpenWhatWasMissedIsFetchedEachMinute() = runTest {
        connectFailure = NudgeRefusedException()
        started(fetchingClient())
        assertEquals("At the first failure", 1, fetches)
        advanceTimeBy(timing.fetch * 5 + 1)
        assertEquals(6, fetches)
        assertEquals(0, pulls)

        // An open socket brings the news itself.
        connectFailure = null
        while (sockets.isEmpty()) advanceTimeBy(1_000)
        fetches = 0
        advanceTimeBy(timing.fetch * 3)
        assertEquals(0, fetches)

        // Lost again, for a reason of the network.
        connectFailure = IOException("offline")
        sockets.single().close()
        runCurrent()
        advanceTimeBy(timing.fetch * 3)
        assertEquals("At the first failure, then each minute", 1 + 3, fetches)
    }

    @Test fun networkReturnedResetsOfflineBackoffWithoutBypassingRefusal() = runTest {
        connectFailure = IOException("offline")
        val client = client()
        started(client)
        // Grow offline backoff across several failures.
        advanceTimeBy(timing.backoffMax * 2)
        val triesBefore = tickets.size

        // Network returns: connects immediately without waiting out the 5-minute backoff.
        connectFailure = null
        client.networkReturned()
        runCurrent()
        assertEquals(triesBefore + 1, tickets.size)
        assertEquals(1, sockets.size)

        // Now suppose the service refuses the socket (429): networkReturned must NOT cut the refusal wait short.
        connectFailure = NudgeRefusedException()
        sockets.last().close()
        runCurrent()
        advanceTimeBy(timing.backoffBase + 1)
        val refusedTries = tickets.size
        connectFailure = null
        client.networkReturned()
        runCurrent()
        assertEquals("429 refusal wait is still respected", refusedTries, tickets.size)
    }

    @Test fun networkReturnedRenewsOpenZombieSocketImmediately() = runTest {
        val client = client()
        started(client)
        val first = sockets.single()
        assertFalse(first.closed)
        pulls = 0

        // Default network switches while the old socket looks open (no TCP FIN/RST arrived).
        client.networkReturned()
        runCurrent()

        assertTrue("Old socket was closed for renewal", first.closed)
        assertEquals("Fresh socket opened immediately without backoff", 2, sockets.size)
        assertFalse(sockets.last().closed)
        assertEquals("Reconnecting pulled missed news", 1, pulls)
    }

    @Test fun networkReturnedDuringInFlightRefusedOpenDoesNotBypass429Hold() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var attempts = 0
        val client = SyncNudgeClient(
            ticket = {
                attempts++
                if (attempts == 1) gate.await()
                WsTicket("wss://ws.example", "t-$attempts", null)
            },
            wsUrl = "wss://ws.example",
            connector = {
                if (attempts == 1) throw NudgeRefusedException()
                FakeSocket().also { sockets += it }
            },
            cursorSeq = { local },
            pull = { pulls++ },
            random = Random(1),
            timing = timing,
        )
        started(client)
        assertEquals(1, attempts)

        // Network returns while the first open() is in flight, then open() gets a 429 refusal.
        client.networkReturned()
        gate.complete(Unit)
        runCurrent()

        // Must stay in the 429 refusal wait instead of immediately retrying.
        assertEquals(1, attempts)
        advanceTimeBy(timing.refusedBase / 2 - 1)
        assertEquals(1, attempts)
    }
}
