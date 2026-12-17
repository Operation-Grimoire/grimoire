package io.grimoire.reading.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** How the engine sends, stores and pulls the hidden-categories lock, on the store [newStore] gives. */
open class HiddenLockEngineTest {
    protected open fun newStore(): TestSyncStore = MemorySyncStore()

    private class Clock(var now: Long) : SyncClock {
        override fun wallMillis() = now
    }

    private var serverNow = START
    private val service = FakeSyncService { serverNow }
    private var seed = 0L

    private inner class Device(val store: TestSyncStore = newStore(), remote: SyncRemote = service.remote) {
        val clock = Clock(START)
        val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, remote, clock, Random(++seed))

        suspend fun sync() = engine.sync()

        /** Makes the sync state without a sync, as a first start does. */
        suspend fun open() = engine.queueChunked(emptyList())

        suspend fun set(lock: HiddenLock): PendingHiddenLock = checkNotNull(store.transaction { queueHiddenLock(lock, clock) })

        val view get() = runBlocking { store.transaction { hiddenLockView() } }
    }

    private val pin = HiddenPin.hash("2468", ByteArray(16) { it.toByte() })
    private val other = HiddenPin.hash("1357", ByteArray(16) { (it + 1).toByte() })

    private fun novel(n: Int) = SyncEdit.PutNovel(SyncIds.novelId(SOURCE, "/n/$n"), SOURCE, "/n/$n", Membership(true, 0), NovelSnapshot("N$n"))

    @Test fun aLockGoesInAPushOfItsOwnAndReachesAnotherDevice() = runBlocking {
        val a = Device()
        val b = Device()
        a.open()
        a.engine.queue(novel(1))
        a.set(HiddenLock.enabled(pin))
        val report = a.sync()

        val alone = service.pushes.first()
        assertTrue(alone.edits.isEmpty())
        assertEquals(HiddenLock.enabled(pin), alone.lock?.lock)
        assertNull(service.pushes[1].lock)
        val record = checkNotNull(service.lock)
        assertEquals(record, report.hiddenLock)
        assertEquals(2, report.pushed)
        assertEquals(record, a.store.lock)
        assertNull(a.store.pendingLock)

        val pulled = b.sync()
        assertEquals(record, pulled.hiddenLock)
        assertEquals(record, b.store.lock)
        assertEquals(HiddenLockView("owner", checkNotNull(b.store.state).deviceId, record, null, false), b.view)
    }

    @Test fun aDeviceWithNoLockSendsNoLock() = runBlocking {
        val a = Device()
        a.engine.queue(novel(1))
        a.sync()
        a.sync()
        assertTrue(service.pushes.all { it.lock == null })
        assertNull(service.lock)
        assertNull(a.store.lock)
    }

    @Test fun aLockChangeAloneMovesTheCursor() = runBlocking {
        val b = Device()
        b.sync()
        val record = service.setLock(HiddenLock.enabled(pin), Hlc(START, 0, "dev_other"))
        val report = b.sync()
        assertEquals(0, report.pulled)
        assertEquals(record, report.hiddenLock)
        assertEquals("c1.1.${record.seq}", b.store.state?.cursor)
        assertEquals(record, b.store.lock)
        // Nothing new: the stored lock is not touched again.
        assertNull(b.sync().hiddenLock)
    }

    @Test fun theNewestStampWinsAndTheLoserStoresTheWinner() = runBlocking {
        val a = Device()
        val b = Device()
        a.sync()
        b.sync()
        // b set its lock first, offline; a set its own later and synced first.
        val older = b.set(HiddenLock.enabled(other))
        a.clock.now += 1_000
        serverNow += 1_000
        a.set(HiddenLock.DISABLED)
        a.sync()
        val winner = checkNotNull(service.lock)
        assertEquals(false, winner.enabled)

        val report = b.sync()
        assertEquals(older.hlc, service.pushes.last().lock?.hlc)
        assertEquals(winner, report.hiddenLock)
        assertEquals(winner, b.store.lock)
        assertNull(b.store.pendingLock)
    }

    @Test fun aLockTheServiceFindsAheadIsRestampedAndSentAgain() = runBlocking {
        val a = Device()
        a.open()
        // The device has never heard from the service, and its clock is an hour ahead.
        a.clock.now = START + HOUR
        a.set(HiddenLock.enabled(pin))
        val report = a.sync()
        assertEquals(2, service.pushes.size)
        assertEquals(service.pushes[0].lock?.lock, service.pushes[1].lock?.lock)
        val stored = checkNotNull(service.lock)
        assertTrue(stored.hlc.wallMillis <= START + Hlc.MAX_AHEAD_MILLIS)
        assertEquals(stored, report.hiddenLock)
        assertEquals(0, report.rejected)
        assertNull(a.store.pendingLock)
        assertEquals(START, a.store.state?.serverTime)
    }

    @Test fun aLockStillRefusedAsAheadIsSetAsideWithoutLooping() = runBlocking {
        val a = Device()
        a.open()
        service.lockAnswer = { HiddenLockResult.Rejected(Rejection.CLOCK_AHEAD, serverNow) }
        a.set(HiddenLock.enabled(pin))
        val report = a.sync()
        assertEquals(3, service.pushes.size)
        assertEquals(1, report.rejected)
        assertEquals(Rejection.CLOCK_AHEAD, a.store.pendingLock?.rejection)
        assertEquals(HiddenLock.enabled(pin), a.store.pendingLock?.lock)

        // Aside: not sent again until retried, and kept.
        a.sync()
        assertEquals(3, service.pushes.size)
        service.lockAnswer = { null }
        assertEquals(1, a.engine.retryRejected())
        a.sync()
        assertEquals(HiddenLock.enabled(pin), service.lock?.lock)
        assertNull(a.store.pendingLock)
    }

    @Test fun anotherRefusalSetsTheLockAsideAndTheEditsStillGo() = runBlocking {
        val a = Device()
        a.open()
        service.lockAnswer = { HiddenLockResult.Rejected(Rejection.OTHER) }
        a.engine.queue(novel(1))
        a.set(HiddenLock.enabled(pin))
        val report = a.sync()
        assertEquals(Rejection.OTHER, a.store.pendingLock?.rejection)
        assertEquals(1, report.rejected)
        assertTrue(a.store.outbox.isEmpty())
    }

    @Test fun aLockTheServiceCannotReadIsSetAsideAndThePullStillRuns() = runBlocking {
        val a = Device()
        a.open()
        // Only a store written by hand holds one: queueing refuses it.
        a.store.transaction { savePendingHiddenLock(PendingHiddenLock(HiddenLock(true, null), Hlc(START, 0, "d"), null)) }
        a.engine.queue(novel(1))
        val report = a.sync()
        assertEquals(Rejection.INVALID, a.store.pendingLock?.rejection)
        assertEquals(1, report.rejected)
        assertTrue(a.store.outbox.isEmpty())
        assertEquals(1, report.pulled)
    }

    @Test fun aMalformedLockIsNeverQueued() = runBlocking {
        val a = Device()
        a.open()
        for (lock in listOf(HiddenLock(true, null), HiddenLock(false, pin), HiddenLock(true, pin.copy(iterations = 10)))) {
            assertThrows(IllegalArgumentException::class.java) { runBlocking { a.set(lock) } }
        }
        assertNull(a.store.pendingLock)
    }

    @Test fun noLockIsQueuedBeforeSyncIsSetUp() = runBlocking {
        val a = Device()
        assertNull(a.store.transaction { queueHiddenLock(HiddenLock.enabled(pin), a.clock) })
        assertNull(a.view)
    }

    @Test fun aLostAnswerSendsTheSameTokenAndLockAgain() = runBlocking {
        val a = Device()
        a.open()
        a.set(HiddenLock.enabled(pin))
        service.loseNextPushAnswer = true
        assertThrows(SyncRemoteException::class.java) { runBlocking { a.sync() } }
        val waiting = checkNotNull(a.store.pendingLock)
        assertNotNull(waiting.batch)
        val applied = checkNotNull(service.lock)

        a.sync()
        assertEquals(service.pushes[0], service.pushes[1])
        assertEquals(applied, service.lock)
        assertEquals(applied, a.store.lock)
        assertNull(a.store.pendingLock)
    }

    @Test fun aLockSetWhileTheLastWasSentGoesNext() = runBlocking {
        val a = Device()
        a.open()
        a.set(HiddenLock.enabled(pin))
        var once = true
        service.beforePush = {
            if (once) {
                once = false
                runBlocking { a.set(HiddenLock.enabled(other)) }
            }
        }
        a.sync()
        assertEquals(2, service.pushes.size)
        assertEquals(HiddenLock.enabled(other), service.lock?.lock)
        assertEquals(service.lock, a.store.lock)
        assertNull(a.store.pendingLock)
    }

    @Test fun aTokenTheServiceKnowsOtherwiseIsReplacedOnce() = runBlocking {
        val a = Device()
        a.open()
        a.set(HiddenLock.enabled(pin))
        service.failPushes += RemoteFailure.TOKEN_MISMATCH
        a.sync()
        assertEquals(2, service.pushes.size)
        assertNotEquals(service.pushes[0].token, service.pushes[1].token)
        assertEquals(service.pushes[0].lock, service.pushes[1].lock)
        assertEquals(HiddenLock.enabled(pin), service.lock?.lock)
        assertNull(a.store.pendingLock)
    }

    @Test fun aSecondTokenMismatchFailsTheSyncAndKeepsTheLock() = runBlocking {
        val a = Device()
        a.open()
        a.set(HiddenLock.enabled(pin))
        service.failPushes += listOf(RemoteFailure.TOKEN_MISMATCH, RemoteFailure.TOKEN_MISMATCH)
        val failure = assertThrows(SyncRemoteException::class.java) { runBlocking { a.sync() } }
        assertEquals(RemoteFailure.TOKEN_MISMATCH, failure.failure)
        assertEquals(2, service.pushes.size)
        val kept = checkNotNull(a.store.pendingLock)
        assertEquals(HiddenLock.enabled(pin), kept.lock)
        assertNull(kept.rejection)
        assertNull(service.lock)
        // The next sync sends it.
        a.sync()
        assertEquals(HiddenLock.enabled(pin), service.lock?.lock)
        assertNull(a.store.pendingLock)
    }

    @Test fun aTokenMismatchLeavesALockSetMeanwhileAlone() = runBlocking {
        val a = Device()
        a.open()
        a.set(HiddenLock.enabled(pin))
        service.failPushes += RemoteFailure.TOKEN_MISMATCH
        var once = true
        service.beforePush = {
            if (once) {
                once = false
                runBlocking { a.set(HiddenLock.enabled(other)) }
            }
        }
        a.sync()
        // The lock set meanwhile went, and the one refused under its token never did again.
        assertEquals(2, service.pushes.size)
        assertEquals(HiddenLock.enabled(other), service.pushes[1].lock?.lock)
        assertEquals(HiddenLock.enabled(other), service.lock?.lock)
        assertNull(a.store.pendingLock)
    }

    @Test fun aServiceThatSaysNothingOfTheLockKeepsItQueued() = runBlocking {
        val a = Device()
        a.open()
        service.ignoreLocks = true
        a.engine.queue(novel(1))
        a.set(HiddenLock.enabled(pin))
        a.sync()
        assertNotNull(a.store.pendingLock)
        assertTrue(a.store.outbox.isEmpty())
    }

    @Test fun aRemoteThatSendsNoLockKeepsItQueued() = runBlocking {
        val plain = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = service.remote.register(deviceId, device)
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>) =
                service.remote.push(deviceId, clientToken, edits)
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int) = service.remote.pull(deviceId, cursor, limit)
        }
        val a = Device(remote = plain)
        a.open()
        a.engine.queue(novel(1))
        a.set(HiddenLock.enabled(pin))
        a.sync()
        assertNotNull(a.store.pendingLock)
        assertTrue(a.store.outbox.isEmpty())
    }

    @Test fun aLockOnAnyPageOfALongPullIsTakenOnlyWhenNewer() = runBlocking {
        val newer = HiddenLockRecord(true, pin, 3, Hlc(START + 5, 0, "d"))
        val older = HiddenLockRecord(false, null, 2, Hlc(START + 4, 0, "d"))
        val pages = ArrayDeque(
            listOf(
                PullResponse(emptyList(), "c1", false, START, newer),
                PullResponse(emptyList(), "c2", false, START, older),
                PullResponse(emptyList(), "c3", true, START, null),
            ),
        )
        val scripted = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) {}
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>) = PushResponse(emptyList(), START)
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int) = pages.removeFirst()
        }
        val a = Device(remote = scripted)
        val report = a.sync()
        assertEquals(newer, report.hiddenLock)
        assertEquals(newer, a.store.lock)
        assertEquals("c3", a.store.state?.cursor)
        assertEquals(newer.hlc, a.store.state?.floor)
    }

    @Test fun aNewLockIsStampedAboveTheStoredOne() = runBlocking {
        val a = Device()
        a.sync()
        val remote = service.setLock(HiddenLock.enabled(other), Hlc(START + HOUR, 0, "dev_other"))
        a.sync()
        val mine = a.set(HiddenLock.DISABLED)
        assertTrue(mine.hlc > remote.hlc)
    }

    @Test fun signingOutClearsTheLockAndAnyPendingOne() = runBlocking {
        val a = Device()
        a.sync()
        service.setLock(HiddenLock.enabled(pin), Hlc(START, 0, "dev_other"))
        a.sync()
        a.set(HiddenLock.DISABLED)
        a.store.clear()
        assertNull(a.store.lock)
        assertNull(a.store.pendingLock)
        assertNull(a.view)
    }

    private companion object {
        const val START = 1_800_000_000_000L
        const val HOUR = 3_600_000L
        const val SOURCE = 7L
    }
}

class SqlHiddenLockEngineTest : HiddenLockEngineTest() {
    override fun newStore(): TestSyncStore = SqliteSyncStore()
}
