package io.grimoire.app.data.sync

import io.grimoire.reading.sync.NudgeRefusedException
import io.grimoire.reading.sync.NudgeSocket
import io.grimoire.reading.sync.NudgeTiming
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncNudgeClient
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.WsTicket
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Random

/** The nudge socket on Android: held only in the foreground, for a live session, and never a sync failure. */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncNudgesTest {
    private class FakeSocket : NudgeSocket {
        override val incoming = Channel<String>(Channel.UNLIMITED)
        val sent = ArrayList<String>()
        var closed = false
        override fun send(text: String) = !closed && sent.add(text)
        override fun close() {
            closed = true
            incoming.close()
        }
    }

    private val remote = StandInRemote().apply { cursor = "c1.1.10" }
    private val install = LibraryInstall(remote, Random(1), Random(2))
    private val timing = NudgeTiming()
    private val sockets = ArrayList<FakeSocket>()
    private val urls = ArrayList<String>()

    /** The device id of each ticket asked for, in order. */
    private val tickets = ArrayList<String>()
    private val ticketFailures = ArrayDeque<Exception>()
    private var connectFailure: Exception? = null

    private fun session(wsUrl: String? = WS) = object : SyncSession {
        override val accountId = "owner"
        override val endpoint = "https://api.example"
        override val wsUrl = wsUrl
        override suspend fun idToken(forceRefresh: Boolean) = "token"
    }

    private fun TestScope.setUp(network: SyncNetwork = SyncNetwork.AlwaysUsable): Pair<SyncRunner, SyncNudges> {
        val runner = SyncRunner(
            install.database, backgroundScope, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
            remoteFor = { remote },
            changes = emptyFlow(),
            clock = SyncClock.wallOnly { testScheduler.currentTime },
            random = Random(3),
            network = network,
        )
        val nudges = SyncNudges(runner, backgroundScope) { live ->
            SyncNudgeClient(
                ticket = {
                    ticketFailures.removeFirstOrNull()?.let { throw it }
                    tickets += live.deviceId
                    WsTicket(null, "ticket-${tickets.size}", null)
                },
                wsUrl = live.session.wsUrl,
                connector = { url ->
                    connectFailure?.let { throw it }
                    urls += url
                    FakeSocket().also { sockets += it }
                },
                cursorSeq = runner::cursorSeq,
                pull = runner::nudge,
                random = Random(5),
                timing = timing,
                fetch = runner::nudge,
            )
        }
        nudges.start()
        return runner to nudges
    }

    private fun open() = sockets.filterNot { it.closed }

    @Test fun theSocketIsHeldOnlyInTheForegroundOfALiveSession() = runTest {
        val (runner, nudges) = setUp()
        nudges.foreground()
        runCurrent()
        // Not signed in: nothing to hold.
        assertEquals(0, sockets.size)
        runner.start(SyncConnection(session(), INTERVAL))
        runCurrent()
        assertEquals(1, open().size)
        val deviceId = runner.live.value!!.deviceId
        assertEquals(listOf(deviceId), tickets)
        assertEquals(listOf("$WS?ticket=ticket-1"), urls)

        nudges.background()
        runCurrent()
        assertEquals(0, open().size)
        advanceTimeBy(timing.backoffMax * 4)
        assertEquals(1, sockets.size)

        // Back again: a new ticket, and a catch-up pull.
        val pulls = remote.pulls()
        nudges.foreground()
        runCurrent()
        assertEquals(1, open().size)
        assertEquals(listOf("$WS?ticket=ticket-1", "$WS?ticket=ticket-2"), urls)
        advanceTimeBy(1)
        assertEquals(pulls + 1, remote.pulls())
    }

    @Test fun aSessionWithoutASocketAddressHoldsNone() = runTest {
        val (runner, nudges) = setUp()
        nudges.foreground()
        runner.start(SyncConnection(session(wsUrl = null), INTERVAL))
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertEquals(0, sockets.size)
        assertEquals(0, tickets.size)
    }

    @Test fun nudgesPastTheCursorPullOncePerBurst() = runTest {
        val (runner, nudges) = setUp()
        nudges.foreground()
        runner.start(SyncConnection(session(), INTERVAL))
        runCurrent()
        advanceTimeBy(1)
        val pulls = remote.pulls()
        val socket = open().single()
        // The cursor stands at 10.
        socket.incoming.trySend("""{"type":"sync","seq":10}""")
        runCurrent()
        advanceTimeBy(timing.coalesce + 1)
        assertEquals(pulls, remote.pulls())
        repeat(5) { socket.incoming.trySend("""{"type":"sync","seq":${11 + it}}""") }
        runCurrent()
        advanceTimeBy(timing.coalesce + 1)
        assertEquals(pulls + 1, remote.pulls())
        assertTrue(runner.status.value is SyncStatus.Synced)
    }

    @Test fun aReconnectAsksAFreshTicketAndCatchesUp() = runTest {
        val (runner, nudges) = setUp()
        nudges.foreground()
        runner.start(SyncConnection(session(), INTERVAL))
        runCurrent()
        advanceTimeBy(1)
        val pulls = remote.pulls()
        // API Gateway closes a socket after two hours.
        open().single().close()
        runCurrent()
        advanceTimeBy(timing.backoffBase + 1)
        assertEquals(2, tickets.size)
        assertEquals("$WS?ticket=ticket-2", urls.last())
        assertEquals(pulls + 1, remote.pulls())
    }

    @Test fun aFailingTicketOrSocketIsNoSyncFailure() = runTest {
        val (runner, nudges) = setUp()
        ticketFailures += SyncRemoteException(RemoteFailure.UNAVAILABLE)
        ticketFailures += IOException("offline")
        connectFailure = IOException("refused")
        nudges.foreground()
        runner.start(SyncConnection(session(), INTERVAL))
        runCurrent()
        repeat(6) { advanceTimeBy(timing.backoffMax) }
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertEquals(0, sockets.size)
        connectFailure = null
        advanceTimeBy(timing.backoffMax)
        assertEquals(1, open().size)
        assertTrue(runner.status.value is SyncStatus.Synced)
    }

    @Test fun aDevicePauseStopsTheSocketAndFallbackFetchUntilASuccessfulSync() = runTest {
        val (runner, nudges) = setUp()
        nudges.foreground()
        runner.start(SyncConnection(session(), INTERVAL))
        runCurrent()
        assertEquals(1, open().size)
        remote.refusal = SyncRemoteException(RemoteFailure.QUOTA_EXCEEDED, quotaCode = "devices")
        runner.nudge()
        runCurrent()
        assertNull(runner.live.value)
        assertEquals(0, open().size)
        val pulls = remote.pulls()
        nudges.background()
        runCurrent()
        nudges.foreground()
        advanceTimeBy(5 * 60_000L)
        assertEquals(pulls, remote.pulls())
        assertEquals(1, tickets.size)
        runner.syncNow()
        runCurrent()
        assertEquals(1, open().size)
        assertEquals(2, tickets.size)
    }

    @Test fun aHaltOrStopClosesTheSocket() = runTest {
        val (runner, nudges) = setUp()
        nudges.foreground()
        runner.start(SyncConnection(session(), INTERVAL))
        runCurrent()
        assertEquals(1, open().size)
        // The service refuses the account: the sync halts, and the socket goes.
        remote.failures += RemoteFailure.ACCOUNT_DELETING
        runner.syncNow()
        runCurrent()
        assertTrue((runner.status.value as SyncStatus.Failed).failure == RemoteFailure.ACCOUNT_DELETING)
        assertNull(runner.live.value)
        assertEquals(0, open().size)
        advanceTimeBy(timing.backoffMax * 4)
        assertEquals(1, sockets.size)

        // A person asks again and it syncs: the socket comes back. Then sign-out stops it.
        runner.syncNow()
        runCurrent()
        assertEquals(1, open().size)
        runner.leave()
        runCurrent()
        assertEquals(0, open().size)
        advanceTimeBy(timing.backoffMax * 4)
        assertEquals(2, sockets.size)
    }

    @Test fun aRefusedTicketStopsTheSocketButNotTheSync() = runTest {
        val (runner, nudges) = setUp()
        ticketFailures += SyncRemoteException(RemoteFailure.SIGNED_OUT)
        nudges.foreground()
        runner.start(SyncConnection(session(), INTERVAL))
        runCurrent()
        advanceTimeBy(timing.backoffMax * 4)
        assertEquals(0, sockets.size)
        assertTrue(runner.status.value is SyncStatus.Synced)
        // The next return to the app tries again.
        nudges.background()
        runCurrent()
        nudges.foreground()
        runCurrent()
        assertEquals(1, open().size)
    }

    /** The account holds as many sockets as it may: the service answers 429 to each new one. */
    @Test fun withoutASocketTheAppAsksForNewsEachMinuteWhileItIsOpen() = runTest {
        val (runner, nudges) = setUp()
        connectFailure = NudgeRefusedException()
        nudges.foreground()
        runner.start(SyncConnection(session(), INTERVAL))
        runCurrent()
        // At the first refusal, and then each minute.
        advanceTimeBy(1)
        val pulls = remote.pulls()
        advanceTimeBy(5 * 60_000L)
        assertEquals(pulls + 5, remote.pulls())
        assertTrue("${tickets.size} tries", tickets.size <= 5)
        assertEquals(testScheduler.currentTime - 1, (runner.status.value as SyncStatus.Synced).at)

        // Nobody looks at the app: nothing is asked.
        nudges.background()
        advanceTimeBy(60 * 60_000L)
        assertEquals(pulls + 5, remote.pulls())
    }

    /** After a wait of minutes, whoever opens the app has the news and a socket at once. */
    @Test fun comingBackTriesForASocketAndFetchesAtOnce() = runTest {
        val (runner, nudges) = setUp()
        connectFailure = NudgeRefusedException()
        nudges.foreground()
        runner.start(SyncConnection(session(), INTERVAL))
        advanceTimeBy(30 * 60_000L + 1)
        nudges.background()
        runCurrent()
        val tries = tickets.size
        val pulls = remote.pulls()
        nudges.foreground()
        advanceTimeBy(1)
        assertEquals(tries + 1, tickets.size)
        assertEquals("Refused again: the news comes without it", pulls + 1, remote.pulls())

        nudges.background()
        runCurrent()
        connectFailure = null
        nudges.foreground()
        advanceTimeBy(1)
        assertEquals(1, open().size)
        assertEquals(pulls + 2, remote.pulls())
    }

    @Test fun aSocketTheServiceGaveUpIsReplacedAndTheNewsFetched() = runTest {
        val (runner, nudges) = setUp()
        nudges.foreground()
        runner.start(SyncConnection(session(), INTERVAL))
        advanceTimeBy(timing.pingInterval + 2)
        val pulls = remote.pulls()
        open().single().incoming.trySend("""{"type":"reconnect"}""")
        advanceTimeBy(1)
        assertEquals(2, sockets.size)
        assertEquals(1, open().size)
        assertEquals("A new ticket, for the same device", listOf(runner.live.value!!.deviceId), tickets.distinct())
        assertTrue(remote.pulls() > pulls)
    }

    @Test fun anAccountThatMayHoldNoSocketIsStillAskedForNews() = runTest {
        val (runner, nudges) = setUp()
        ticketFailures += SyncRemoteException(RemoteFailure.QUOTA_EXCEEDED)
        nudges.foreground()
        runner.start(SyncConnection(session(), INTERVAL))
        runCurrent()
        val pulls = remote.pulls()
        advanceTimeBy(3 * 60_000L + 1)
        assertEquals(pulls + 3, remote.pulls())
        assertEquals(0, sockets.size)
    }

    @Test fun networkReturnAndSwitchReconnectTheSocketRightAway() = runTest {
        var gen = 0L
        val snap = kotlinx.coroutines.flow.MutableStateFlow(NetworkSnapshot(NetworkState.USABLE, gen))
        val network = object : SyncNetwork { override val snapshot = snap }
        val (runner, nudges) = setUp(network)
        nudges.foreground()
        runner.start(SyncConnection(session(), INTERVAL))
        runCurrent()
        assertEquals(1, open().size)

        // Drop offline and fail socket reconnects so SyncNudgeClient enters long backoff.
        connectFailure = IOException("offline")
        snap.value = NetworkSnapshot(NetworkState.OFFLINE, gen)
        open().single().close()
        runCurrent()
        advanceTimeBy(timing.backoffMax * 2)
        assertEquals(0, open().size)

        // Network returns: SyncNudges wakes the client once reconnect settles.
        connectFailure = null
        snap.value = NetworkSnapshot(NetworkState.USABLE, ++gen)
        advanceTimeBy(SyncRunner.RECONNECT_SETTLE + 1)
        assertEquals(1, open().size)
        val beforeSwitch = open().single()

        // Make-before-break switch between two USABLE networks renews the open (potentially zombie) socket.
        snap.value = NetworkSnapshot(NetworkState.USABLE, ++gen)
        advanceTimeBy(SyncRunner.RECONNECT_SETTLE + 1)
        assertTrue(beforeSwitch.closed)
        assertEquals(1, open().size)
        assertTrue(open().single() !== beforeSwitch)
    }

    private companion object {
        const val WS = "wss://ws.example"
        /** Longer than any test, so no scheduled sync is counted as a pull. */
        const val INTERVAL = 24 * 60 * 60_000L
    }
}
