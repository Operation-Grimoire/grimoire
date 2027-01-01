package io.grimoire.app.data.sync

import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.reading.resolveResume
import io.grimoire.app.data.reading.selectContinueChapter
import io.grimoire.reading.sync.Choice
import io.grimoire.reading.sync.EditResult
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** Network loss and return with faked clock and faked connectivity. */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncRunnerReconnectTest {
    private class FakeNetwork(initial: NetworkState = NetworkState.USABLE) : SyncNetwork {
        private var gen = 0L
        private val _snapshot = MutableStateFlow(NetworkSnapshot(initial, gen))
        override val snapshot: StateFlow<NetworkSnapshot> = _snapshot.asStateFlow()

        fun set(next: NetworkState) {
            val prev = _snapshot.value
            if (prev.state == NetworkState.OFFLINE && next != NetworkState.OFFLINE) gen++
            _snapshot.value = NetworkSnapshot(next, gen)
        }

        /** Simulates a make-before-break default network switch (e.g. Wi-Fi -> mobile, or VPN toggle). */
        fun switchNetwork(next: NetworkState = NetworkState.USABLE) {
            gen++
            _snapshot.value = NetworkSnapshot(next, gen)
        }
    }

    private val remote = StandInRemote()
    private val install = LibraryInstall(remote, Random(1), Random(2))
    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    private val connection = SyncConnection(SyncSession("owner", "http://127.0.0.1:1") { "token" }, INTERVAL)
    private var offlineEnqueues = 0
    private var offlineWork: () -> Unit = {}

    private fun TestScope.runner(network: FakeNetwork) = SyncRunner(
        database = install.database,
        scope = backgroundScope,
        device = SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
        remoteFor = { remote },
        changes = changes,
        clock = SyncClock.wallOnly { testScheduler.currentTime },
        random = Random(1),
        network = network,
        onOfflineWait = { offlineEnqueues++; offlineWork() },
    )

    private suspend fun TestScope.synced(network: FakeNetwork = FakeNetwork()): SyncRunner {
        val novel = install.save(NovelEntity(sourceId = 17, url = "/n/1", title = "Novel 1", favorite = true))
        install.save(ChapterEntity(novelId = novel, url = "/c/1", name = "Chapter 1"))
        val runner = runner(network)
        runner.start(connection)
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
        remote.calls.clear()
        return runner
    }

    private fun count(table: String): Long = install.database.sql.query("SELECT COUNT(*) FROM $table") { it.long(0)!! }.single()

    @Test fun signOutChangeEditionSignInKeepsThePrivatePlaceOnTheRightChapter() = runTest {
        val novel = NovelEntity(sourceId = 17, url = "/tales", title = "Book", favorite = true).let { it.copy(id = install.save(it)) }
        val a = io.grimoire.app.data.book.story("Forest")
        val b = io.grimoire.app.data.book.story("River")
        val runner = runner(FakeNetwork(NetworkState.USABLE))
        runner.start(connection)
        runCurrent()
        install.download(novel, io.grimoire.app.data.book.bookOf(a, b))
        runner.syncNow()
        runCurrent()
        runner.leave()
        SyncIncognito.set(install.database.sql, true)
        install.exec("UPDATE chapters SET readProgress=0.73 WHERE name='Forest'")
        SyncIncognito.set(install.database.sql, false)
        install.download(novel, io.grimoire.app.data.book.bookOf(b, a))
        remote.sent.clear()
        runner.start(connection)
        runCurrent()
        runner.syncNow()
        runCurrent()
        assertEquals(73L, install.long("SELECT round(readProgress*100) FROM chapters WHERE chapterNumber=2 AND name='Forest'"))
        assertFalse(remote.sent.any { (it.edit as? SyncEdit.PutChapterState)?.progress?.fraction == 0.73 })
        runner.leave()
    }

    @Test fun nineMinutesOfflineWithEditsSyncsWithinAFewSecondsOfReconnectWithoutGrowingBackoff() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        // Go offline for 9 minutes and make local changes while another device also edits.
        network.set(NetworkState.OFFLINE)
        runCurrent()
        assertEquals(SyncStatus.Offline(waiting = false), runner.status.value)
        assertFalse(runner.canFetch)
        assertEquals("Nothing to send", 0, offlineEnqueues)

        install.exec("UPDATE chapters SET read = 1, readProgress = 1.0")
        changes.emit(Unit)
        advanceTimeBy(9 * 60_000L)

        // Zero failed network calls while offline; Settings truthfully reports offline with changes waiting.
        assertEquals(emptyList<String>(), remote.calls)
        assertEquals(SyncStatus.Offline(waiting = true), runner.status.value)
        assertTrue(offlineEnqueues > 0)

        // Another device changed a category while we were offline.
        remote.changes += SyncRecord.Category("cat_remote", "Remote", 1, false, seq = 50, hlc = Hlc(100, 0, "dev_other"))

        // Connection returns: unvalidated briefly, then usable.
        network.set(NetworkState.UNVALIDATED)
        advanceTimeBy(500)
        network.set(NetworkState.USABLE)
        advanceTimeBy(SyncRunner.RECONNECT_SETTLE - 1)
        assertEquals("Debounce holds until settle finishes", emptyList<String>(), remote.calls)

        advanceTimeBy(1)
        runCurrent()
        assertTrue("Synced within a few seconds of reconnect", runner.status.value is SyncStatus.Synced)
        assertTrue(remote.calls.any { it.startsWith("push") })
        assertTrue(remote.pulls() >= 1)
        assertEquals(1, (runner.status.value as SyncStatus.Synced).report.pulled)
        assertEquals(0L, count("sync_outbox WHERE rejection IS NULL"))
    }

    private var works = 0

    /**
     * Android closes the network to an app in the background, opens it for the app's work, and closes it a moment later.
     * Work that could not send is tried again after a wait that doubles, and takes the place of new work until then.
     */
    private fun TestScope.inTheBackground(runner: SyncRunner, network: FakeNetwork, incognito: () -> Boolean = { false }) {
        var work: Job? = null
        offlineWork = {
            askForWork(incognito) {
                if (work?.isActive != true) {
                    work = backgroundScope.launch {
                        var wait = 30_000L
                        while (true) {
                            works++
                            network.set(NetworkState.USABLE)
                            val result = sendAfterLeaving(runner, incognito)
                            backgroundScope.launch {
                                delay(5_000)
                                network.set(NetworkState.OFFLINE)
                            }
                            if (result != SyncRunner.Sending.LATER) break
                            delay(wait)
                            wait *= 2
                        }
                    }
                }
            }
        }
    }

    @Test fun inTheBackgroundOneWorkSendsWhatWaitsAndNoneFollows() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)
        inTheBackground(runner, network)

        network.set(NetworkState.OFFLINE)
        advanceTimeBy(60_000)
        assertEquals("Nothing waits", 0, works)
        assertEquals(emptyList<String>(), remote.calls)

        install.exec("UPDATE novels SET userRating = 9")
        changes.emit(Unit)
        advanceTimeBy(60_000)
        assertEquals(1, works)
        assertEquals(listOf("push 1", "pull"), remote.calls)
        assertEquals(SyncStatus.Offline(waiting = false), runner.status.value)
    }

    /** An account at its daily limit: the change stays, and no sync of the next hour can send it. */
    private suspend fun TestScope.withAChangeThatCannotBeSent(network: FakeNetwork): SyncRunner {
        val runner = synced(network)
        remote.pushRefusals += SyncRemoteException(
            RemoteFailure.UNAVAILABLE, "Too many changes today", retryAfterSeconds = 3_600, throttled = true,
        )
        install.exec("UPDATE novels SET userRating = 9")
        changes.emit(Unit)
        advanceTimeBy(SyncRunner.SETTLE + 1)
        remote.calls.clear()
        return runner
    }

    @Test fun whatCannotBeSentIsTriedLessAndLessOften() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        inTheBackground(withAChangeThatCannotBeSent(network), network)
        network.set(NetworkState.OFFLINE)
        advanceTimeBy(10 * 60_000L)
        assertEquals(1L, count("sync_outbox WHERE rejection IS NULL"))
        // At once, and after 30 s, 1, 2 and 4 minutes more.
        assertTrue("$works works", works in 2..5)
        assertTrue("${remote.calls}", remote.calls.size <= 2 * works)
    }

    /** The work sends nothing from Incognito and is over at once, so there what waits must ask for none. */
    @Test fun whatWaitsInIncognitoAsksForNoWork() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        inTheBackground(withAChangeThatCannotBeSent(network), network) { true }
        network.set(NetworkState.OFFLINE)
        advanceTimeBy(10 * 60_000L)
        assertEquals(1L, count("sync_outbox WHERE rejection IS NULL"))
        assertEquals(0, works)
        assertEquals(emptyList<String>(), remote.calls)
    }

    /** A book file to upload is no change of the library: who asked for it asks once, and the work runs the sync that uploads. */
    @Test fun anUploadAskedForOfflineGetsOneWork() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)
        network.set(NetworkState.OFFLINE)
        runCurrent()
        inTheBackground(runner, network)
        runner.changed()
        advanceTimeBy(10 * 60_000L)
        assertEquals(1, works)
        assertEquals(1, remote.pulls())
    }

    @Test fun tenSecondsOfflineWithEditsSyncsWithinAFewSecondsOfReconnect() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        network.set(NetworkState.OFFLINE)
        runCurrent()
        install.exec("UPDATE novels SET userRating = 9")
        changes.emit(Unit)
        advanceTimeBy(10_000L)
        assertEquals(emptyList<String>(), remote.calls)

        network.set(NetworkState.USABLE)
        advanceTimeBy(SyncRunner.RECONNECT_SETTLE + 1)
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertEquals(listOf("push 1", "pull"), remote.calls)
    }

    @Test fun failureAsNetworkDropsMidFlightDoesNotGrowBackoff() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        val inFlight = CompletableDeferred<Unit>()
        remote.hold = inFlight
        runner.syncNow()
        runCurrent()
        assertEquals(SyncStatus.Syncing, runner.status.value)

        // Network drops while the request is in flight, causing UNAVAILABLE.
        network.set(NetworkState.OFFLINE)
        remote.hold = null
        inFlight.completeExceptionally(SyncRemoteException(RemoteFailure.UNAVAILABLE))
        runCurrent()

        assertTrue("Treated as offline, not exponential backoff", runner.status.value is SyncStatus.Offline)
        remote.calls.clear()

        // Make an edit while offline and wait 5 minutes -> no retries.
        install.exec("UPDATE novels SET userRating = 8")
        changes.emit(Unit)
        advanceTimeBy(5 * 60_000L)
        assertEquals(emptyList<String>(), remote.calls)

        // Reconnect -> syncs promptly.
        network.set(NetworkState.USABLE)
        advanceTimeBy(SyncRunner.RECONNECT_SETTLE + 1)
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertEquals(listOf("push 1", "pull"), remote.calls)
    }

    @Test fun grownBackoffFromDeadUpstreamResetsWhenNetworkReturns() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        // Upstream broken while Android still reports USABLE: backoff grows to 4 minutes (30s, 60s, 120s, 240s).
        repeat(4) { remote.failures += RemoteFailure.UNAVAILABLE }
        runner.syncNow()
        advanceTimeBy(30_000L + 60_000L + 120_000L + 1)
        assertEquals(4, remote.pulls())
        val failed = runner.status.value as SyncStatus.Failed
        assertEquals(failed.at + 240_000L, failed.next)
        remote.calls.clear()

        // Device switches networks (drops offline for 35s, then comes back on a working network).
        network.set(NetworkState.OFFLINE)
        advanceTimeBy(35_000L)
        assertEquals(emptyList<String>(), remote.calls)
        assertTrue(runner.status.value is SyncStatus.Offline)

        network.set(NetworkState.USABLE)
        advanceTimeBy(SyncRunner.RECONNECT_SETTLE + 1)
        assertTrue("Backoff was reset on reconnect", runner.status.value is SyncStatus.Synced)
        assertEquals(1, remote.pulls())
    }

    @Test fun flappingNetworkDoesNotCauseABurst() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        // Rapid flaps shorter than settle cause zero requests.
        repeat(20) {
            network.set(NetworkState.OFFLINE)
            advanceTimeBy(500)
            network.set(NetworkState.USABLE)
            advanceTimeBy(SyncRunner.RECONNECT_SETTLE - 500)
        }
        network.set(NetworkState.OFFLINE)
        runCurrent()
        assertEquals(emptyList<String>(), remote.calls)

        // When the service itself is down (503/UNAVAILABLE), repeated offline/online flaps respect SPACING.
        repeat(20) { remote.failures += RemoteFailure.UNAVAILABLE }
        network.set(NetworkState.USABLE)
        advanceTimeBy(SyncRunner.RECONNECT_SETTLE + 1)
        assertEquals(1, remote.pulls())

        repeat(5) {
            network.set(NetworkState.OFFLINE)
            advanceTimeBy(1_000)
            network.set(NetworkState.USABLE)
            advanceTimeBy(SyncRunner.RECONNECT_SETTLE + 1_000)
        }
        // Only ~20s elapsed since the failed online attempt (< SPACING = 30s): still just 1 call.
        assertEquals(1, remote.pulls())
    }

    @Test fun serverRetryAfterIsRespectedAcrossReconnect() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        remote.pushRefusals += SyncRemoteException(RemoteFailure.UNAVAILABLE, "busy", retryAfterSeconds = 120)
        install.exec("UPDATE novels SET userRating = 7")
        changes.emit(Unit)
        advanceTimeBy(SyncRunner.SETTLE + 1)
        val failed = runner.status.value as SyncStatus.Failed
        assertEquals(failed.at + 120_000L, failed.next)
        remote.calls.clear()

        // Going offline and coming back after 20s must NOT cut the 120s Retry-After short.
        network.set(NetworkState.OFFLINE)
        advanceTimeBy(20_000L)
        network.set(NetworkState.USABLE)
        advanceTimeBy(SyncRunner.RECONNECT_SETTLE + 10_000L)
        assertEquals(emptyList<String>(), remote.calls)
        assertTrue(runner.status.value is SyncStatus.Failed)

        // Once the full 120s Retry-After elapses, sync runs.
        advanceTimeBy(90_000L)
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertEquals(listOf("push 1", "pull"), remote.calls)
    }

    @Test fun dailyLimitAndHaltedSignInAreRespectedOnReconnect() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        // Daily limit: pushes wait, only fetches run on reconnect.
        install.exec("UPDATE chapters SET readProgress = 0.5")
        remote.pushRefusals += SyncRemoteException(RemoteFailure.UNAVAILABLE, "limit", retryAfterSeconds = 3_600, throttled = true)
        runner.syncNow()
        runCurrent()
        assertTrue((runner.status.value as SyncStatus.Synced).sendsAt != null)
        remote.calls.clear()

        network.set(NetworkState.OFFLINE)
        advanceTimeBy(5_000L)
        network.set(NetworkState.USABLE)
        advanceTimeBy(SyncRunner.RECONNECT_SETTLE + 1)
        assertEquals(listOf("pull"), remote.calls)
        assertTrue((runner.status.value as SyncStatus.Synced).sendsAt != null)

        // Halted sign-in: reconnect must neither overwrite the status nor wake sync.
        remote.failures += RemoteFailure.SIGNED_OUT
        runner.syncNow()
        runCurrent()
        assertEquals(RemoteFailure.SIGNED_OUT, (runner.status.value as SyncStatus.Failed).failure)
        remote.calls.clear()

        network.set(NetworkState.OFFLINE)
        advanceTimeBy(5_000L)
        assertEquals(RemoteFailure.SIGNED_OUT, (runner.status.value as SyncStatus.Failed).failure)
        network.set(NetworkState.USABLE)
        advanceTimeBy(SyncRunner.RECONNECT_SETTLE + 60_000L)
        assertEquals(emptyList<String>(), remote.calls)
        assertEquals(RemoteFailure.SIGNED_OUT, (runner.status.value as SyncStatus.Failed).failure)
    }

    @Test fun unvalidatedNetworkTriesAfterGraceAndCaptivePortalLoginSyncsImmediately() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        network.set(NetworkState.OFFLINE)
        runCurrent()
        // Captive portal blocks until the user signs in: unvalidated try fails (30s backoff), 30s retry also fails (60s backoff).
        repeat(2) { remote.failures += RemoteFailure.UNAVAILABLE }
        network.set(NetworkState.UNVALIDATED)
        advanceTimeBy(SyncRunner.UNVALIDATED_WAIT - 1)
        assertEquals(emptyList<String>(), remote.calls)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, remote.pulls())
        assertTrue(runner.status.value is SyncStatus.Failed)

        // User signs into captive portal after 35s (60s backoff is running) -> network becomes USABLE -> syncs within settle.
        advanceTimeBy(35_000L)
        assertTrue(runner.status.value is SyncStatus.Failed)
        advanceTimeBy(SyncRunner.SPACING)
        remote.calls.clear()
        network.set(NetworkState.USABLE)
        advanceTimeBy(SyncRunner.RECONNECT_SETTLE + 1)
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertEquals(1, remote.pulls())
    }

    @Test fun reconnectWorkerSyncsAfterOfflineEvenWithoutLocalEditsAndSkipsIfAlreadySynced() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        // Went offline with no local edits, remote has news.
        network.set(NetworkState.OFFLINE)
        runCurrent()
        remote.changes += SyncRecord.Category("cat_news", "News", 1, false, seq = 60, hlc = Hlc(100, 0, "dev_other"))

        // Network returns and WorkManager invokes sendAfterLeaving immediately before settle finishes.
        network.set(NetworkState.USABLE)
        assertEquals(SyncRunner.Sending.DONE, sendAfterLeaving(runner) { false })
        assertEquals(1, remote.pulls())
        assertTrue(runner.status.value is SyncStatus.Synced)

        // Advancing past RECONNECT_SETTLE must not fire a redundant second reconnect sync.
        remote.calls.clear()
        advanceTimeBy(SyncRunner.RECONNECT_SETTLE + 1_000L)
        assertEquals(emptyList<String>(), remote.calls)

        // Running the worker again when already synced makes zero extra calls.
        assertEquals(SyncRunner.Sending.DONE, sendAfterLeaving(runner) { false })
        assertEquals(emptyList<String>(), remote.calls)
    }

    @Test fun sendWaitingRespectsServerRetryAfter() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        remote.pushRefusals += SyncRemoteException(RemoteFailure.UNAVAILABLE, "busy", retryAfterSeconds = 120)
        install.exec("UPDATE novels SET userRating = 6")
        changes.emit(Unit)
        advanceTimeBy(SyncRunner.SETTLE + 1)
        remote.calls.clear()

        assertEquals(SyncRunner.Sending.LATER, sendAfterLeaving(runner) { false })
        assertEquals(emptyList<String>(), remote.calls)
    }

    @Test fun networkReturningBeforeHungInFlightRequestFailsDoesNotDeadlockInOffline() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        val inFlight = CompletableDeferred<Unit>()
        remote.hold = inFlight
        install.exec("UPDATE novels SET userRating = 8")
        runner.syncNow()
        runCurrent()
        assertEquals(SyncStatus.Syncing, runner.status.value)

        // Signal drops briefly and returns to USABLE + settles while the stale socket is still hanging!
        network.set(NetworkState.OFFLINE)
        advanceTimeBy(500)
        network.set(NetworkState.USABLE)
        advanceTimeBy(SyncRunner.RECONNECT_SETTLE + 1_000L)

        // Now the stale OkHttp call finally times out with UNAVAILABLE.
        remote.hold = null
        inFlight.completeExceptionally(SyncRemoteException(RemoteFailure.UNAVAILABLE))
        runCurrent()
        advanceTimeBy(SyncRunner.RECONNECT_SETTLE + 1)

        // Must NOT deadlock in Offline; retries on the live network and pushes the pending edit.
        assertTrue("Expected Synced, got ${runner.status.value}", runner.status.value is SyncStatus.Synced)
        assertEquals(0L, count("sync_outbox WHERE rejection IS NULL"))
    }

    @Test fun offlineAndOnlineWhileHaltedDoesNotTrapLaterOnlineRetryInOffline() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        // Halt on SIGNED_OUT.
        remote.failures += RemoteFailure.SIGNED_OUT
        runner.syncNow()
        runCurrent()
        assertEquals(RemoteFailure.SIGNED_OUT, (runner.status.value as SyncStatus.Failed).failure)

        // Connectivity drops and returns while halted.
        network.set(NetworkState.OFFLINE)
        advanceTimeBy(5_000L)
        network.set(NetworkState.USABLE)
        advanceTimeBy(SyncRunner.RECONNECT_SETTLE + 1_000L)
        assertEquals(RemoteFailure.SIGNED_OUT, (runner.status.value as SyncStatus.Failed).failure)

        // User resolves auth and taps Sync now, hitting a transient online 503.
        remote.calls.clear()
        remote.failures += RemoteFailure.UNAVAILABLE
        runner.syncNow()
        runCurrent()

        val failed = runner.status.value as? SyncStatus.Failed
        assertTrue("Expected online Failed backoff, got ${runner.status.value}", failed != null && failed.next != null)

        // Backoff must retry automatically and succeed (not stuck in Offline).
        advanceTimeBy(SyncRunner.RETRY_BASE + 1)
        assertTrue("Expected Synced after backoff retry, got ${runner.status.value}", runner.status.value is SyncStatus.Synced)
    }

    @Test fun switchingBetweenTwoUsableNetworksResetsBackoffWithoutBurstAndEmitsReconnected() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)
        var reconnectEvents = 0
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            runner.reconnected.collect { reconnectEvents++ }
        }

        // Grow backoff on broken Wi-Fi (still classified USABLE).
        repeat(4) { remote.failures += RemoteFailure.UNAVAILABLE }
        runner.syncNow()
        advanceTimeBy(30_000L + 60_000L + 120_000L + 1)
        assertEquals(4, remote.pulls())
        advanceTimeBy(SyncRunner.SPACING + 1_000L)
        remote.calls.clear()

        // Rapid make-before-break switches shorter than RECONNECT_SETTLE must coalesce (no burst).
        repeat(5) {
            network.switchNetwork(NetworkState.USABLE)
            advanceTimeBy(SyncRunner.RECONNECT_SETTLE - 500)
        }
        assertEquals(emptyList<String>(), remote.calls)

        // Final switch settles -> resets backoff, syncs once, and notifies nudge client.
        advanceTimeBy(600)
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertEquals(1, remote.pulls())
        assertEquals(1, reconnectEvents)
        collector.cancel()
    }

    @Test fun reconnectWithinSpacingLeavesOfflineStatusAndShowsRetryingNextTime() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        repeat(2) { remote.failures += RemoteFailure.UNAVAILABLE }
        runner.syncNow()
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Failed)

        // Drop offline 2s later, return 2s later (still inside SPACING = 30s).
        advanceTimeBy(2_000L)
        network.set(NetworkState.OFFLINE)
        advanceTimeBy(2_000L)
        assertTrue(runner.status.value is SyncStatus.Offline)
        network.set(NetworkState.USABLE)
        advanceTimeBy(SyncRunner.RECONNECT_SETTLE + 100L)

        // Must NOT stay displaying Offline while online during the remaining SPACING gap.
        val status = runner.status.value
        assertTrue("Expected retrying Failed status during SPACING gap, got $status", status is SyncStatus.Failed && status.next != null)

        // After SPACING elapses, retries and succeeds once remote recovers.
        remote.failures.clear()
        advanceTimeBy(SyncRunner.SPACING)
        assertTrue("Expected Synced after spacing gap, got ${runner.status.value}", runner.status.value is SyncStatus.Synced)
    }

    @Test fun offlineEditStillPushesWithoutTapWhenFetchRunsFirstAfterReconnect() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        // Collect EVERY intermediate emission of runner.status.
        val statuses = mutableListOf<SyncStatus>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            runner.status.collect { statuses += it }
        }
        statuses.clear()

        // Edit waits in sync_changes (e.g. made during a brief drop before reconnect watch fired)
        // and the first call back online is a chapter-open fetch (runner.latest()), NOT a push.
        install.exec("UPDATE novels SET userRating = 4")
        assertTrue(runner.latest())
        runCurrent()
        collector.cancel()

        assertEquals("Fetch ran first before any push: ${remote.calls}", "pull", remote.calls.firstOrNull())
        assertTrue("Offline rating drained by fetch() was pushed automatically: ${remote.calls}", remote.calls.contains("push 1"))
        assertTrue(
            "Never emitted Synced while edits were still unsent: $statuses",
            statuses.none { it is SyncStatus.Synced && it.report.unsent },
        )
        assertTrue("Final status is Synced after pushing", runner.status.value is SyncStatus.Synced)
        assertFalse((runner.status.value as SyncStatus.Synced).report.unsent)
        assertEquals(0L, count("sync_outbox WHERE rejection IS NULL"))
    }

    @Test fun fetchRunningFirstWhileOnlineWithSettledOutboxEditImmediatelyFollowsUpWithPush() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        // Collect EVERY intermediate status emission from the flow.
        val statuses = mutableListOf<SyncStatus>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            runner.status.collect { statuses += it }
        }
        statuses.clear()

        // Settled edit sitting in sync_changes while watch() is idle; nudge triggers fetch() FIRST.
        install.exec("UPDATE novels SET userRating = 3")
        runner.nudge()
        runCurrent()
        collector.cancel()

        // First call was pull (fetch), immediately followed by push 1 + pull (follow-up sync).
        assertEquals("pull", remote.calls.firstOrNull())
        assertTrue("Edit drained by fetch() was pushed automatically: ${remote.calls}", remote.calls.contains("push 1"))
        assertEquals(0L, count("sync_outbox WHERE rejection IS NULL"))
        assertTrue(
            "Never showed Synced while fetch left unsent edits: $statuses",
            statuses.none { it is SyncStatus.Synced && it.report.unsent },
        )
        // Only the final status after push is Synced.
        assertEquals(1, statuses.count { it is SyncStatus.Synced })
        val finalStatus = runner.status.value as SyncStatus.Synced
        assertFalse(finalStatus.report.unsent)
    }

    @Test fun randomOrdersOfOfflineOnlineFailureHaltAndSyncNowAlwaysSyncWhenUsableAndUnheld() = runTest {
        val rng = Random(42)
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        repeat(25) { round ->
            var halted = false
            repeat(12) { step ->
                when (rng.nextInt(8)) {
                    0 -> network.set(NetworkState.OFFLINE)
                    1 -> network.set(NetworkState.UNVALIDATED)
                    2 -> network.set(NetworkState.USABLE)
                    3 -> network.switchNetwork(NetworkState.USABLE)
                    4 -> remote.failures += RemoteFailure.UNAVAILABLE
                    5 -> remote.pushRefusals += SyncRemoteException(RemoteFailure.UNAVAILABLE, "busy", retryAfterSeconds = 5)
                    6 -> {
                        remote.failures += RemoteFailure.SIGNED_OUT
                        halted = true
                    }
                    7 -> {
                        install.exec("UPDATE novels SET userRating = ?", 1 + ((round + step) % 10))
                        runner.syncNow()
                    }
                }
                advanceTimeBy(rng.nextInt(3_000).toLong())
            }

            // Now stabilize: network usable, upstream healthy, no holds; clear halt via syncNow if halted.
            remote.failures.clear()
            remote.pushRefusals.clear()
            install.exec("UPDATE novels SET userRating = ?", 1 + (round % 10))
            network.switchNetwork(NetworkState.USABLE)
            advanceTimeBy(SyncRunner.RECONNECT_SETTLE + SyncRunner.SPACING + 10_000L)
            if (halted || (runner.status.value as? SyncStatus.Failed)?.next == null) {
                runner.syncNow()
                advanceTimeBy(SyncRunner.RECONNECT_SETTLE + 1_000L)
            }
            assertTrue(
                "Round $round stuck in ${runner.status.value} instead of Synced",
                runner.status.value is SyncStatus.Synced,
            )
            assertEquals("Round $round left unsent edits", 0L, count("sync_outbox WHERE rejection IS NULL"))
        }
    }

    @Test fun sendWaitingRespectsServerRetryAfterOn429WithoutThrottledMark() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        // Gateway/pull/push 429 with retryAfterSeconds and throttled = false sets heldUntil without Session.full.
        install.exec("UPDATE novels SET userRating = 8")
        remote.pushRefusals += SyncRemoteException(
            RemoteFailure.UNAVAILABLE,
            "gateway 429",
            retryAfterSeconds = 120,
            throttled = false,
        )
        runner.syncNow()
        runCurrent()
        val failed = runner.status.value as SyncStatus.Failed
        assertEquals(RemoteFailure.UNAVAILABLE, failed.failure)
        remote.calls.clear()

        // Automatic background retry (SendOnLeaveWorker -> sendWaiting) must NOT break the server's Retry-After.
        advanceTimeBy(30_000L)
        assertEquals(SyncRunner.Sending.LATER, runner.sendWaiting())
        runCurrent()
        assertEquals(emptyList<String>(), remote.calls)
        assertEquals(1L, count("sync_outbox WHERE rejection IS NULL"))

        // Once the named 120 s wait expires, sendWaiting sends the waiting edit cleanly.
        advanceTimeBy(90_001L)
        assertEquals(SyncRunner.Sending.DONE, runner.sendWaiting())
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertEquals(0L, count("sync_outbox WHERE rejection IS NULL"))
    }

    @Test fun signOutClearsMirroredResumesAndMissingExtensionGetsNoAdoptedPreference() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)
        val novelRow = install.long("SELECT id FROM novels WHERE url = '/n/1'")!!
        val chapters = (1..12).map { c ->
            val ch = ChapterEntity(novelId = novelRow, url = "/c/$c", name = "Chapter $c", chapterNumber = c.toFloat())
            val id = install.save(ch)
            ch.copy(id = id)
        }
        val novelId = SyncIds.novelId(17L, "/n/1")
        // Missing-extension novel: remote resume stored with historyRowId = NULL, appliedLastReadAt != NULL.
        install.exec(
            "INSERT OR REPLACE INTO sync_resumes (id, chapterId, seq, hlc, generation) VALUES (?, ?, 1, ?, 0)",
            novelId, SyncIds.chapterId(novelId, "/c/5"), "1000:0:dev_other",
        )
        install.exec(
            "INSERT OR REPLACE INTO ${LibraryMirror.MIRRORED_RESUMES} " +
                "(novelId, historyRowId, chapterUrl, openedAt, previousOpenedAt, appliedLastReadAt, previousLastReadAt) " +
                "VALUES (?, NULL, '/c/5', 1000, NULL, 1000, 0)",
            novelRow,
        )
        val missingExtTarget = runner.resumeTargetFor(17L, "/n/1")
        assertNotNull(missingExtTarget)
        assertFalse("Missing-extension row must not get preferOverHistory", missingExtTarget!!.preferOverHistory)

        // Adopted Case 1 resume uses ADOPTED_HISTORY_ROW_ID and gets preferOverHistory = true while signed in.
        install.exec(
            "INSERT OR REPLACE INTO ${LibraryMirror.MIRRORED_RESUMES} " +
                "(novelId, historyRowId, chapterUrl, openedAt, previousOpenedAt, appliedLastReadAt, previousLastReadAt) " +
                "VALUES (?, ?, '/c/11', 2000, NULL, NULL, NULL)",
            novelRow, LibraryMirror.ADOPTED_HISTORY_ROW_ID,
        )
        val adoptedTarget = runner.resumeTargetFor(17L, "/n/1")
        assertNotNull(adoptedTarget)
        assertTrue(adoptedTarget!!.preferOverHistory)

        // Sign out: sync_mirrored_resumes is emptied, and reading locally after sign-out advances Continue.
        runner.leave()
        assertEquals(0L, count(LibraryMirror.MIRRORED_RESUMES))
        assertNull(runner.resumeTargetFor(17L, "/n/1"))

        val resolvedAfterSignOut = resolveResume(
            sourceId = 17L,
            novelUrl = "/n/1",
            chapters = chapters,
            latestHistoryChapterUrl = "/c/12",
            latestHistoryOpenedAt = 9_000L,
            syncedResume = null,
            preferSyncedResume = false,
        )
        assertEquals("/c/12", selectContinueChapter(chapters, resolvedAfterSignOut)?.url)

        // Pre-fix install recovery: even if a stale adopted sync_mirrored_resumes row was left over from
        // signing out on an earlier build (with sync_state empty), resumeTargetFor returns null so Continue
        // is never frozen. Using ADOPTED_HISTORY_ROW_ID makes this assertion depend on the sync_state guard.
        install.exec(
            "INSERT OR REPLACE INTO ${LibraryMirror.MIRRORED_RESUMES} " +
                "(novelId, historyRowId, chapterUrl, openedAt, previousOpenedAt, appliedLastReadAt, previousLastReadAt) " +
                "VALUES (?, ?, '/c/11', 2000, NULL, NULL, NULL)",
            novelRow, LibraryMirror.ADOPTED_HISTORY_ROW_ID,
        )
        assertNull(runner.resumeTargetFor(17L, "/n/1"))
    }

    /** The other device has an edition without a preface, so its numbers are one lower than here. */
    @Test fun continueFollowsAChapterOfAnotherEditionByItsNameOnly() = runTest {
        val runner = synced(FakeNetwork(NetworkState.USABLE))
        val novelRow = install.long("SELECT id FROM novels WHERE url = '/n/1'")!!
        for ((index, title) in listOf("Preface", "Forest", "Chapter 3", "Harbor").withIndex()) {
            install.identify(install.save(ChapterEntity(novelId = novelRow, url = "/n/1/$index", name = title, chapterNumber = index + 1f)), title)
        }
        val novelId = SyncIds.novelId(17L, "/n/1")
        suspend fun opened(position: Int, title: String?): String? {
            install.exec(
                "INSERT OR REPLACE INTO sync_resumes (id, chapterId, chapterTitle, chapterNumber, seq, hlc, generation) VALUES (?, ?, ?, ?, 1, ?, 0)",
                novelId, SyncIds.chapterId(novelId, "/n/1/$position"), title, position + 1.0, "1000:0:dev_other",
            )
            val target = runner.resumeTargetFor(17L, "/n/1")?.resume ?: return null
            return (0..3).map { "/n/1/$it" }.singleOrNull { SyncIds.chapterId(novelId, it) == target.chapterId }
        }
        assertEquals("/n/1/3", opened(2, "Harbor"))
        assertEquals("/n/1/3", opened(3, "Harbor"))
        assertEquals("A number says nothing about another edition", null, opened(1, "Chapter 3"))
        assertEquals("No such chapter here", null, opened(1, "Epilogue"))
        assertEquals("Without a title the address counts", "/n/1/1", opened(1, null))
    }

    @Test fun adoptedFinishWithoutRemoteResumeAdvancesPastChapterInsteadOfRevertingToOwnOlderResume() = runTest {
        suspend fun runScenario(
            chapter2AlreadyRead: Boolean,
            otherDeviceSyncedChapter2: Boolean,
            remoteAlsoOpenedChapter7: Boolean = false,
        ): String? {
            val service = LinkedHashMap<RecordRef, SyncRecord>()
            var seq = 0L
            val sharedRemote = object : SyncRemote {
                override suspend fun register(deviceId: String, device: SyncDevice) = Unit

                override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse {
                    val results = edits.map { stamped ->
                        val edit = stamped.edit
                        val hlc = stamped.hlc
                        val record: SyncRecord = when (edit) {
                            is SyncEdit.PutNovel -> {
                                val old = service[edit.target] as? SyncRecord.Novel
                                    ?: SyncRecord.Novel(edit.novelId, edit.sourceId, edit.novelUrl, false, 0, seq = 0, hlc = hlc)
                                val moved = edit.membership != null && edit.membership!!.inLibrary != old.inLibrary
                                old.copy(
                                    inLibrary = edit.membership?.inLibrary ?: old.inLibrary,
                                    membershipRevision = old.membershipRevision + if (moved) 1 else 0,
                                    snapshot = edit.snapshot ?: old.snapshot,
                                    overrides = edit.overrides ?: old.overrides,
                                    categoryId = edit.category?.let { (it as? Choice.Set)?.value } ?: old.categoryId.takeIf { edit.category == null },
                                    rating = edit.rating?.let { (it as? Choice.Set)?.value } ?: old.rating.takeIf { edit.rating == null },
                                    seq = ++seq,
                                    hlc = hlc,
                                )
                            }
                            is SyncEdit.PutChapterState -> {
                                val old = service[edit.target] as? SyncRecord.ChapterState
                                val hasLabel = edit.chapterTitle != null || edit.chapterNumber != null
                                SyncRecord.ChapterState(
                                    edit.chapterId,
                                    edit.novelId,
                                    edit.chapterUrl,
                                    edit.read?.read ?: old?.read ?: false,
                                    listOfNotNull(old?.firstReadAt, edit.firstReadAt).minOrNull(),
                                    edit.progress ?: old?.progress,
                                    ++seq,
                                    hlc,
                                    if (hasLabel) edit.chapterTitle else old?.chapterTitle,
                                    if (hasLabel) edit.chapterNumber else old?.chapterNumber,
                                )
                            }
                            is SyncEdit.PutResume -> SyncRecord.Resume(
                                edit.novelId, edit.chapterId, edit.anchor, ++seq, hlc,
                                edit.chapterTitle, edit.chapterNumber,
                            )
                            else -> error("Unexpected edit $edit")
                        }
                        service[record.ref] = record
                        EditResult.Accepted(EditResult.Outcome.APPLIED, record)
                    }
                    return PushResponse(results, testScheduler.currentTime)
                }

                override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                    val after = cursor?.toLong() ?: 0L
                    val pulled = service.values.filter { it.seq > after }.sortedBy { it.seq }
                    val nextCursor = (pulled.lastOrNull()?.seq ?: after).toString()
                    return PullResponse(pulled, nextCursor, upToDate = true, serverTime = testScheduler.currentTime)
                }
            }

            val installA = LibraryInstall(sharedRemote, Random(11), Random(12))
            val installB = LibraryInstall(sharedRemote, Random(21), Random(22))
            val netA = FakeNetwork(NetworkState.USABLE)
            val netB = FakeNetwork(NetworkState.USABLE)
            val changesA = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
            val runnerA = SyncRunner(
                database = installA.database,
                scope = backgroundScope,
                device = SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
                remoteFor = { sharedRemote },
                changes = changesA,
                clock = SyncClock.wallOnly { testScheduler.currentTime },
                random = Random(11),
                network = netA,
            )
            val runnerB = SyncRunner(
                database = installB.database,
                scope = backgroundScope,
                device = SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
                remoteFor = { sharedRemote },
                changes = MutableSharedFlow(extraBufferCapacity = 16),
                clock = SyncClock.wallOnly { testScheduler.currentTime },
                random = Random(21),
                network = netB,
            )

            try {
                // Both devices start with the same novel and 7 chapters.
                val novelA = installA.save(NovelEntity(sourceId = 17, url = "/n/1", title = "Novel 1", favorite = true))
                val novelB = installB.save(NovelEntity(sourceId = 17, url = "/n/1", title = "Novel 1", favorite = true))
                for (c in 1..7) {
                    val ch = ChapterEntity(
                        novelId = novelA,
                        url = "/c/$c",
                        name = "Chapter $c",
                        chapterNumber = c.toFloat(),
                        read = c == 2 && chapter2AlreadyRead,
                        readProgress = if (c == 2 && chapter2AlreadyRead) 1f else 0f,
                        firstReadAt = if (c == 2 && chapter2AlreadyRead) 1_000L else null,
                    )
                    installA.save(ch)
                    installB.save(ch.copy(novelId = novelB))
                }
                runnerA.start(connection)
                runnerB.start(connection)
                advanceTimeBy(1_000L)
                runCurrent()

                // One device syncs chapter 2 as the latest resume, and both devices are in sync.
                advanceTimeBy(1_000L)
                if (otherDeviceSyncedChapter2) {
                    installB.open(novelB, "/c/2", testScheduler.currentTime)
                    runnerB.syncNow()
                    runCurrent()
                    runnerA.syncNow()
                    runCurrent()
                } else {
                    installA.open(novelA, "/c/2", testScheduler.currentTime)
                    runnerA.syncNow()
                    runCurrent()
                    runnerB.syncNow()
                    runCurrent()
                }

                // Device A goes offline (advance past SPACING so reconnect syncs immediately).
                netA.set(NetworkState.OFFLINE)
                runCurrent()
                advanceTimeBy(35_000L)

                // Device B marks chapter 5 read from the chapter list (without sending a resume, unless requested).
                advanceTimeBy(5_000L)
                val bReadAt = testScheduler.currentTime
                installB.exec(
                    "UPDATE chapters SET read = 1, readProgress = 1.0, firstReadAt = ? WHERE novelId = ? AND url = '/c/5'",
                    bReadAt, novelB,
                )
                if (remoteAlsoOpenedChapter7) {
                    advanceTimeBy(1_000L)
                    installB.open(novelB, "/c/7", testScheduler.currentTime)
                }
                runnerB.syncNow()
                runCurrent()

                // Device A, still offline, opens chapter 5.
                advanceTimeBy(5_000L)
                val aOpenedAt = testScheduler.currentTime
                installA.open(novelA, "/c/5", aOpenedAt)
                changesA.tryEmit(Unit)
                runCurrent()

                // Device A reconnects and syncs.
                netA.set(NetworkState.USABLE)
                advanceTimeBy(3_000L)
                runCurrent()
                assertTrue("Expected A synced, got ${runnerA.status.value}", runnerA.status.value is SyncStatus.Synced)

                val target = runnerA.resumeTargetFor(17L, "/n/1")
                val chaptersA = installA.database.sql.query(
                    "SELECT id, novelId, url, name, chapterNumber, read, readProgress, firstReadAt FROM chapters WHERE novelId = ? ORDER BY chapterNumber ASC",
                    listOf(novelA),
                ) { row ->
                    ChapterEntity(
                        id = row.long(0)!!,
                        novelId = row.long(1)!!,
                        url = row.text(2)!!,
                        name = row.text(3)!!,
                        chapterNumber = row.double(4)!!.toFloat(),
                        read = row.long(5)!! != 0L,
                        readProgress = row.double(6)!!.toFloat(),
                        firstReadAt = row.long(7),
                    )
                }
                val latestHistory = installA.database.sql.query(
                    "SELECT chapterUrl, openedAt FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1",
                    listOf(novelA),
                ) { it.text(0)!! to it.long(1)!! }.firstOrNull()
                val resolved = resolveResume(
                    sourceId = 17L,
                    novelUrl = "/n/1",
                    chapters = chaptersA,
                    latestHistoryChapterUrl = latestHistory?.first,
                    latestHistoryOpenedAt = latestHistory?.second,
                    syncedResume = target?.resume,
                    preferSyncedResume = target?.preferOverHistory == true,
                )
                return selectContinueChapter(chaptersA, resolved)?.url
            } finally {
                runnerA.stop()
                runnerB.stop()
            }
        }

        // Device A synced ch 2 (unread), goes offline; B marks ch 5 read from list; A opens ch 5 offline, reconnects.
        assertEquals("/c/6", runScenario(chapter2AlreadyRead = false, otherDeviceSyncedChapter2 = false))

        // Same scenario with ch 2 already read (ch 3 unread): must lead to ch 6, not ch 3.
        assertEquals("/c/6", runScenario(chapter2AlreadyRead = true, otherDeviceSyncedChapter2 = false))

        // Devices the other way round (B synced ch 2; A goes offline, B marks ch 5 read from list, A opens ch 5 offline, reconnects).
        assertEquals("/c/6", runScenario(chapter2AlreadyRead = false, otherDeviceSyncedChapter2 = true))
        assertEquals("/c/6", runScenario(chapter2AlreadyRead = true, otherDeviceSyncedChapter2 = true))

        // When B really moved further on and sent a remote resume (ch 7), the adopted remote resume still wins.
        assertEquals("/c/7", runScenario(chapter2AlreadyRead = false, otherDeviceSyncedChapter2 = false, remoteAlsoOpenedChapter7 = true))
    }

    @Test fun switchingBetweenTwoUsableNetworksWithinSpacingRetriesWhenSpacingEnds() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        // Fail 4 times in a row -> backoff grows to 30s, 60s, 120s, 240s (4 minutes).
        repeat(4) {
            remote.pushRefusals += SyncRemoteException(RemoteFailure.UNAVAILABLE, "broken wifi")
            install.exec("UPDATE novels SET userRating = ${it + 1}")
            runner.syncNow()
            runCurrent()
        }
        val failed = runner.status.value as SyncStatus.Failed
        val fullWait = failed.next!! - testScheduler.currentTime
        assertTrue("Expected multi-minute backoff, got $fullWait ms", fullWait >= 120_000L)
        remote.calls.clear()

        // 5 seconds after the failure (inside the 30 s SPACING window), switch to working mobile data.
        advanceTimeBy(5_000L)
        network.switchNetwork(NetworkState.USABLE)

        // Must NOT burst during the remaining 25 s of SPACING (2 s settle + 23 s spacing left).
        advanceTimeBy(24_999L)
        assertEquals("No burst before 30 s spacing finishes", emptyList<String>(), remote.calls)

        // Right when the 30 s spacing ends, sync retries and succeeds instead of sleeping the 4-minute backoff.
        advanceTimeBy(1L)
        runCurrent()
        assertTrue("Expected Synced at 30 s spacing end, got ${runner.status.value}", runner.status.value is SyncStatus.Synced)
        assertTrue(remote.calls.any { it.startsWith("push") })
        assertEquals(0L, count("sync_outbox WHERE rejection IS NULL"))
    }

    @Test fun coldStartAwaitsExtensionScanWithTimeoutWithoutHoldingUpSync() = runTest {
        // Fast scan: awaitSourceNames finishes in 100 ms, so the very first cold-start sync sends sourceName.
        var scannedName: String? = null
        install.save(NovelEntity(sourceId = 17, url = "/n/fast", title = "Fast Novel", favorite = true))
        val fastRunner = SyncRunner(
            database = install.database,
            scope = backgroundScope,
            device = SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
            remoteFor = { remote },
            changes = changes,
            clock = SyncClock.wallOnly { testScheduler.currentTime },
            random = Random(1),
            sourceNameFor = { if (it == 17L) scannedName else null },
            network = FakeNetwork(NetworkState.USABLE),
            awaitSourceNames = {
                withTimeoutOrNull(1_500L) {
                    delay(100L)
                    scannedName = "Royal Road"
                }
            },
        )
        fastRunner.start(connection)
        advanceTimeBy(200L)
        runCurrent()
        assertTrue(fastRunner.status.value is SyncStatus.Synced)
        val sentSnapshot = remote.sent.map { it.edit }
            .filterIsInstance<SyncEdit.PutNovel>()
            .single { it.novelUrl == "/n/fast" }
            .snapshot
        assertEquals("Royal Road", sentSnapshot?.sourceName)
        fastRunner.stop()

        // Slow scan (> 1.5 s timeout): sync proceeds after 1.5 s instead of hanging on extension scan.
        val slowInstall = LibraryInstall(StandInRemote(), Random(3), Random(4))
        slowInstall.save(NovelEntity(sourceId = 17, url = "/n/slow", title = "Slow Novel", favorite = true))
        val slowRunner = SyncRunner(
            database = slowInstall.database,
            scope = backgroundScope,
            device = SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
            remoteFor = { StandInRemote() },
            changes = MutableSharedFlow(extraBufferCapacity = 4),
            clock = SyncClock.wallOnly { testScheduler.currentTime },
            random = Random(3),
            sourceNameFor = { null },
            network = FakeNetwork(NetworkState.USABLE),
            awaitSourceNames = {
                withTimeoutOrNull(1_500L) { delay(30_000L) }
            },
        )
        slowRunner.start(connection)
        advanceTimeBy(1_600L)
        runCurrent()
        assertTrue("Sync must not hang on a slow extension scan", slowRunner.status.value is SyncStatus.Synced)
        slowRunner.stop()
    }

    @Test fun newerRemoteResumeWinsOverAdoptedMarkerInIncognitoAndWhenChapterNotYetFetched() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)
        val novel = install.long("SELECT id FROM novels WHERE url = '/n/1'")!!
        install.exec("UPDATE chapters SET chapterNumber = 1.0 WHERE novelId = ? AND url = '/c/1'", novel)
        for (c in 2..10) {
            install.save(ChapterEntity(novelId = novel, url = "/c/$c", name = "Chapter $c", chapterNumber = c.toFloat()))
        }
        runner.syncNow()
        runCurrent()
        val novelId = io.grimoire.reading.sync.SyncIds.novelId(17L, "/n/1")
        val ch3 = io.grimoire.reading.sync.SyncIds.chapterId(novelId, "/c/3")
        val ch5 = io.grimoire.reading.sync.SyncIds.chapterId(novelId, "/c/5")
        val ch8 = io.grimoire.reading.sync.SyncIds.chapterId(novelId, "/c/8")
        val ch12 = io.grimoire.reading.sync.SyncIds.chapterId(novelId, "/c/12")

        // Local history is newer (20_000) than the adopted marker at /c/5 (5_000).
        install.open(novel, "/c/3", 20_000L)
        install.exec("DELETE FROM sync_changes")
        install.exec(
            "INSERT OR REPLACE INTO ${LibraryMirror.MIRRORED_RESUMES} " +
                "(novelId, historyRowId, chapterUrl, openedAt, previousOpenedAt, appliedLastReadAt, previousLastReadAt) " +
                "VALUES (?, ?, '/c/5', 5000, NULL, NULL, NULL)",
            novel, LibraryMirror.ADOPTED_HISTORY_ROW_ID,
        )

        fun continueUrl(target: SyncRunner.SyncedResume?): String? {
            val chapters = install.database.sql.query(
                "SELECT id, novelId, url, name, chapterNumber, read, readProgress, firstReadAt, locked FROM chapters WHERE novelId = ?",
                listOf(novel),
            ) { r ->
                ChapterEntity(
                    id = r.long(0)!!, novelId = r.long(1)!!, url = r.text(2)!!, name = r.text(3)!!,
                    chapterNumber = r.double(4)!!.toFloat(), read = r.long(5)!! != 0L,
                    readProgress = r.double(6)!!.toFloat(), firstReadAt = r.long(7), locked = r.long(8)!! != 0L,
                )
            }
            val latest = install.database.sql.query(
                "SELECT chapterUrl, openedAt FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1",
                listOf(novel),
            ) { it.text(0)!! to it.long(1)!! }.firstOrNull()
            val resolved = resolveResume(
                sourceId = 17L,
                novelUrl = "/n/1",
                chapters = chapters,
                latestHistoryChapterUrl = latest?.first,
                latestHistoryOpenedAt = latest?.second,
                syncedResume = target?.resume,
                preferSyncedResume = target?.preferOverHistory == true,
                fallbackSyncedChapterUrl = target?.fallbackChapterUrl,
                fallbackSyncedOpenedAt = target?.fallbackOpenedAt,
            )
            return selectContinueChapter(chapters, resolved)?.url
        }

        // An older remote resume (2_000 < 5_000) must not beat the adopted marker.
        remote.changes += SyncRecord.Resume(novelId, ch3, null, seq = 10, hlc = Hlc(2_000L, 0, "dev_other"))
        runner.syncNow()
        runCurrent()
        val olderTarget = runner.resumeTargetFor(17L, "/n/1")
        assertEquals(ch5, olderTarget?.resume?.chapterId)
        assertEquals(true, olderTarget?.preferOverHistory)
        assertEquals("/c/5", continueUrl(olderTarget))

        // Case 1: Newer remote resume (/c/8 at 10_000) arrives while Incognito is on, so the
        // adopted marker in sync_mirrored_resumes stays at /c/5. resumeTargetFor still picks /c/8.
        val incognito = IncognitoSwitch(install.database)
        incognito.set(true)
        remote.changes += SyncRecord.Resume(novelId, ch8, null, seq = 11, hlc = Hlc(10_000L, 0, "dev_other"))
        runner.syncNow()
        runCurrent()
        assertEquals("/c/5", install.text("SELECT chapterUrl FROM ${LibraryMirror.MIRRORED_RESUMES} WHERE novelId = ?", novel))
        val incognitoTarget = runner.resumeTargetFor(17L, "/n/1")
        assertEquals(ch8, incognitoTarget?.resume?.chapterId)
        assertEquals(true, incognitoTarget?.preferOverHistory)
        assertEquals("/c/8", continueUrl(incognitoTarget))
        incognito.set(false)

        // Case 2: Newer remote resume (/c/12 at 15_000) arrives before /c/12 exists in chapters.
        // Keep the safe marker until the list tells us whether /c/12 has exactly one owner.
        remote.changes += SyncRecord.Resume(novelId, ch12, null, seq = 12, hlc = Hlc(15_000L, 0, "dev_other"))
        runner.syncNow()
        runCurrent()
        assertEquals("/c/5", install.text("SELECT chapterUrl FROM ${LibraryMirror.MIRRORED_RESUMES} WHERE novelId = ?", novel))
        val missingTarget = runner.resumeTargetFor(17L, "/n/1")
        assertEquals(ch5, missingTarget?.resume?.chapterId)
        assertEquals(true, missingTarget?.preferOverHistory)
        assertNull(missingTarget?.fallbackChapterUrl)
        assertEquals("/c/5", continueUrl(missingTarget))

        // Refresh adds chapters 11 and 12: Continue immediately resolves to /c/12, and the next sync updates the marker too.
        install.save(ChapterEntity(novelId = novel, url = "/c/11", name = "Chapter 11", chapterNumber = 11f))
        install.save(ChapterEntity(novelId = novel, url = "/c/12", name = "Chapter 12", chapterNumber = 12f))
        assertEquals("/c/12", continueUrl(runner.resumeTargetFor(17L, "/n/1")))
        runner.syncNow()
        runCurrent()
        assertEquals("/c/12", install.text("SELECT chapterUrl FROM ${LibraryMirror.MIRRORED_RESUMES} WHERE novelId = ?", novel))
        assertEquals("/c/12", continueUrl(runner.resumeTargetFor(17L, "/n/1")))

        // A second live owner must also stop a previously cached offer.
        install.save(ChapterEntity(novelId = novel, url = "/c/12", name = "Another chapter", chapterNumber = 13f))
        assertNull(runner.resumeTargetFor(17L, "/n/1"))
        assertNull(runner.openedElsewhere(17L, "/n/1"))
        runner.stop()
    }

    private companion object {
        const val INTERVAL = 15 * 60_000L
    }
}
