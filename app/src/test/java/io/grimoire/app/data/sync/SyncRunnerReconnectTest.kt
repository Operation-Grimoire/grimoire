package io.grimoire.app.data.sync

import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.reading.resolveResume
import io.grimoire.app.data.reading.selectContinueChapter
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

    private fun TestScope.runner(network: FakeNetwork) = SyncRunner(
        database = install.database,
        scope = backgroundScope,
        device = SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
        remoteFor = { remote },
        changes = changes,
        clock = SyncClock.wallOnly { testScheduler.currentTime },
        random = Random(1),
        network = network,
        onOfflineWait = { offlineEnqueues++ },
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

    @Test fun nineMinutesOfflineWithEditsSyncsWithinAFewSecondsOfReconnectWithoutGrowingBackoff() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        // Go offline for 9 minutes and make local changes while another device also edits.
        network.set(NetworkState.OFFLINE)
        runCurrent()
        assertEquals(SyncStatus.Offline(waiting = false), runner.status.value)
        assertFalse(runner.canFetch)
        assertTrue(offlineEnqueues > 0)

        install.exec("UPDATE chapters SET read = 1, readProgress = 1.0")
        changes.emit(Unit)
        advanceTimeBy(9 * 60_000L)

        // Zero failed network calls while offline; Settings truthfully reports offline with changes waiting.
        assertEquals(emptyList<String>(), remote.calls)
        assertEquals(SyncStatus.Offline(waiting = true), runner.status.value)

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

        // Advancing past RECONNECT_SETTLE must NOT fire a redundant second reconnect sync (Finding 11).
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

        // Pre-fix install recovery: even if a stale sync_mirrored_resumes row was left over from signing out
        // on an earlier build (with sync_state empty), resumeTargetFor returns null so Continue is never frozen.
        install.exec(
            "INSERT OR REPLACE INTO ${LibraryMirror.MIRRORED_RESUMES} " +
                "(novelId, historyRowId, chapterUrl, openedAt, previousOpenedAt, appliedLastReadAt, previousLastReadAt) " +
                "VALUES (?, NULL, '/c/11', 2000, NULL, NULL, NULL)",
            novelRow,
        )
        assertNull(runner.resumeTargetFor(17L, "/n/1"))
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

    private companion object {
        const val INTERVAL = 15 * 60_000L
    }
}
