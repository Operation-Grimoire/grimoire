package io.grimoire.app.data.sync

import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** Network loss and return with faked clock and faked connectivity. */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncRunnerReconnectTest {
    private class FakeNetwork(initial: NetworkState = NetworkState.USABLE) : SyncNetwork {
        private val _state = MutableStateFlow(initial)
        override val state: StateFlow<NetworkState> = _state.asStateFlow()
        fun set(next: NetworkState) { _state.value = next }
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
        // Captive portal: unvalidated try fails.
        remote.failures += RemoteFailure.UNAVAILABLE
        network.set(NetworkState.UNVALIDATED)
        advanceTimeBy(SyncRunner.UNVALIDATED_WAIT - 1)
        assertEquals(emptyList<String>(), remote.calls)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, remote.pulls())
        assertTrue(runner.status.value is SyncStatus.Failed)

        // User signs into captive portal after 35s -> network becomes USABLE -> syncs within settle.
        advanceTimeBy(35_000L)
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

        // Running the worker again when already synced makes zero extra calls.
        remote.calls.clear()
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

    @Test fun offlineEditStillPushesWithoutTapWhenFetchRunsFirstAfterReconnect() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        // Go offline and make an edit; watch() finishes its settle delay while offline.
        network.set(NetworkState.OFFLINE)
        runCurrent()
        install.exec("UPDATE novels SET userRating = 4")
        changes.emit(Unit)
        advanceTimeBy(SyncRunner.SETTLE + 5_000L)
        assertEquals(emptyList<String>(), remote.calls)

        // Record every status transition after reconnect: "Last synced" (Synced) must never be emitted while edits still wait.
        val seenSyncedWithUnsent = mutableListOf<SyncStatus>()
        network.set(NetworkState.USABLE)
        // Simulate a fetch (nudge) arriving right as the connection returns, before settle completes.
        runner.nudge()
        advanceTimeBy(SyncRunner.RECONNECT_SETTLE + 1)
        if ((runner.status.value as? SyncStatus.Synced)?.report?.unsent == true) {
            seenSyncedWithUnsent += runner.status.value
        }

        assertTrue("Never reported Synced while edits were still unsent", seenSyncedWithUnsent.isEmpty())
        assertTrue("Final status is Synced after pushing", runner.status.value is SyncStatus.Synced)
        assertFalse((runner.status.value as SyncStatus.Synced).report.unsent)
        assertTrue("Offline rating was pushed without tapping Sync now", remote.calls.any { it.startsWith("push") })
        assertEquals(0L, count("sync_outbox WHERE rejection IS NULL"))
    }

    @Test fun fetchRunningFirstWhileOnlineWithSettledOutboxEditImmediatelyFollowsUpWithPush() = runTest {
        val network = FakeNetwork(NetworkState.USABLE)
        val runner = synced(network)

        // Simulate a settled edit sitting in sync_changes (as after an offline spell or missed watch).
        install.exec("UPDATE novels SET userRating = 3")
        // Do NOT emit on `changes` (watch() is idle); a nudge triggers fetch() first.
        val statuses = mutableListOf<SyncStatus>()
        runner.nudge()
        runCurrent()
        statuses += runner.status.value

        // fetch() drained sync_changes into sync_outbox, saw report.unsent == true, and triggered push immediately.
        assertTrue(remote.calls.contains("pull"))
        assertTrue("Edit drained by fetch() was pushed automatically", remote.calls.any { it.startsWith("push") })
        assertEquals(0L, count("sync_outbox WHERE rejection IS NULL"))
        val finalStatus = runner.status.value as SyncStatus.Synced
        assertFalse(finalStatus.report.unsent)
    }

    private companion object {
        const val INTERVAL = 15 * 60_000L
    }
}
