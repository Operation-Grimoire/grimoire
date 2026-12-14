package io.grimoire.reading.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

class SyncEngineTest {
    private class Clock(var now: Long)

    private val server = Clock(START)
    private val service = FakeSyncService { server.now }
    private var seed = 0L

    private inner class Device(val store: MemorySyncStore = MemorySyncStore(), account: String = "owner") {
        val clock = Clock(START)
        val engine = SyncEngine(
            account, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, service.remote, { clock.now }, Random(++seed),
        )

        suspend fun sync() = engine.sync()
        suspend fun queue(edit: SyncEdit) = engine.queue(edit)

        /** A membership choice based on the revision this device last stored. */
        fun membership(n: Int, inLibrary: Boolean): SyncEdit.PutNovel {
            val base = (store.records[novel(n)] as? SyncRecord.Novel)?.membershipRevision ?: 0
            return SyncEdit.PutNovel(novel(n).id, SOURCE, "/n/$n", Membership(inLibrary, base), NovelSnapshot("Novel $n"))
        }

        val state get() = checkNotNull(store.state)
    }

    private fun novel(n: Int) = RecordRef(RecordKind.NOVEL, SyncIds.novelId(SOURCE, "/n/$n"))

    private fun chapter(n: Int, c: Int, read: Boolean) = SyncEdit.PutChapterState(
        SyncIds.chapterId(novel(n).id, "/c/$c"), novel(n).id, "/c/$c", ReadIntent(read, ReadCause.EXPLICIT),
    )

    private fun inLibrary(n: Int) = (service.record(novel(n)) as SyncRecord.Novel).inLibrary

    @Test fun anEditReachesAnotherDevice() = runBlocking {
        val a = Device()
        val b = Device()
        a.queue(a.membership(1, true))
        assertEquals(SyncReport(pushed = 1, pulled = 1, fullResync = true), a.sync())
        assertEquals(SyncReport(pulled = 1, fullResync = true), b.sync())

        assertTrue((b.store.records.getValue(novel(1)) as SyncRecord.Novel).inLibrary)
        assertEquals(service.live(), a.store.records)
        assertEquals(service.live(), b.store.records)
        assertTrue(a.store.outbox.isEmpty())
        assertEquals("c1.1.1", b.state.cursor)
        assertFalse(b.state.fullResync)
        assertNotEquals(a.state.deviceId, b.state.deviceId)
        assertEquals(SyncReport(), b.sync())
    }

    @Test fun offlineEditsOnTwoDevicesConverge() = runBlocking {
        val a = Device()
        val b = Device()
        val category = SyncIds.newCategoryId(Random(1))
        a.queue(SyncEdit.PutCategory(category, name = "Fantasy", order = 1))
        a.queue(a.membership(1, true).copy(category = Choice.Set(category)))
        a.queue(a.membership(3, true))
        b.queue(b.membership(2, true).copy(rating = Choice.Set(8)))
        b.queue(b.membership(3, true))
        b.queue(chapter(3, 1, true).copy(firstReadAt = START - 5, progress = ChapterProgress(1.0)))

        a.sync(); b.sync(); a.sync()

        assertEquals(5, service.live().size)
        assertEquals(service.live(), a.store.records)
        assertEquals(service.live(), b.store.records)
        // Both devices derived the same id for novel 3, so it is one record.
        assertEquals(1L, (service.record(novel(3)) as SyncRecord.Novel).membershipRevision)
    }

    @Test fun aLostAnswerSendsTheSamePushAgain() = runBlocking {
        val a = Device()
        a.queue(a.membership(1, true))
        service.loseNextPushAnswer = true
        try { a.sync(); fail("The failure was hidden") }
        catch (failure: SyncRemoteException) { assertEquals(RemoteFailure.UNAVAILABLE, failure.failure) }
        // Nothing was pulled while the push had no answer, and the edit is still queued.
        assertEquals(0, service.pulls)
        assertEquals(1, a.store.outbox.size)

        a.queue(chapter(1, 1, true))
        assertEquals(SyncReport(pushed = 2, pulled = 2, fullResync = true), a.sync())

        assertEquals(3, service.pushes.size)
        assertEquals(service.pushes[0], service.pushes[1])
        assertEquals(listOf(chapter(1, 1, true)), service.pushes[2].edits.map { it.edit })
        assertNotEquals(service.pushes[0].token, service.pushes[2].token)
        // The repeated push changed nothing a second time.
        assertEquals(1L, (service.record(novel(1)) as SyncRecord.Novel).membershipRevision)
        assertEquals(service.live(), a.store.records)
        assertTrue(a.store.outbox.isEmpty())
    }

    @Test fun aPushHoldsAtMostFortyEdits() = runBlocking {
        val a = Device()
        repeat(95) { a.queue(chapter(1, it, true)) }
        assertEquals(95, a.sync().pushed)
        assertEquals(listOf(40, 40, 15), service.pushes.map { it.edits.size })
        assertEquals(95, a.store.records.size)
    }

    @Test fun anExpiredCursorPullsEverythingAndDropsWhatIsGone() = runBlocking {
        val a = Device()
        val b = Device()
        val category = SyncIds.newCategoryId(Random(1))
        val ref = RecordRef(RecordKind.CATEGORY, category)
        a.queue(SyncEdit.PutCategory(category, name = "Fantasy"))
        a.queue(a.membership(1, true))
        a.sync(); b.sync()
        assertTrue(ref in b.store.records)

        a.queue(SyncEdit.DeleteCategory(category))
        a.sync()
        assertFalse(ref in a.store.records)
        service.prune()

        // b never saw the delete, and the service no longer has it to tell.
        b.queue(b.membership(2, true))
        val report = b.sync()
        assertTrue(report.fullResync)
        assertFalse(ref in b.store.records)
        assertEquals(service.live(), b.store.records)
        assertEquals(2L, b.state.generation)
        assertFalse(b.state.fullResync)
    }

    @Test fun aFullPullContinuesAfterARestartAndStillDropsWhatIsGone() = runBlocking {
        val a = Device()
        val store = MemorySyncStore()
        val category = SyncIds.newCategoryId(Random(1))
        val ref = RecordRef(RecordKind.CATEGORY, category)
        a.queue(SyncEdit.PutCategory(category, name = "Fantasy"))
        a.sync(); Device(store).sync()
        a.queue(SyncEdit.DeleteCategory(category))
        repeat(5) { a.queue(a.membership(it, true)) }
        a.sync()
        service.prune()

        // The old cursor is refused, the first page of the full pull arrives, the second fails.
        service.pageSize = 2
        service.failPull = service.pulls + 3
        try { Device(store).sync(); fail("The failure was hidden") }
        catch (failure: SyncRemoteException) { assertEquals(RemoteFailure.UNAVAILABLE, failure.failure) }
        val paused = checkNotNull(store.state)
        assertTrue(paused.fullResync)
        assertEquals("c1.1.4.7", paused.cursor)
        assertTrue("Nothing is dropped before the full pull ends", ref in store.records)

        val report = Device(store).sync()
        assertTrue(report.fullResync)
        assertEquals(3, report.pulled)
        assertEquals(service.live(), store.records)
        val done = checkNotNull(store.state)
        assertEquals("c1.1.7", done.cursor)
        assertEquals(paused.generation, done.generation)
        assertFalse(done.fullResync)
    }

    @Test fun stampsFromAWrongClockAreReplacedInOrder() = runBlocking {
        val a = Device()
        a.sync()
        a.clock.now += 60 * 60 * 1000
        val read = chapter(1, 1, true).copy(firstReadAt = a.clock.now)
        a.queue(read)
        a.queue(chapter(1, 1, false))

        assertEquals(SyncReport(pushed = 2, pulled = 1), a.sync())

        assertEquals(2, service.pushes.size)
        assertNotEquals(service.pushes[0].token, service.pushes[1].token)
        val (first, second) = service.pushes[1].edits
        assertTrue(first.hlc < second.hlc)
        assertTrue(second.hlc.wallMillis <= server.now + Hlc.MAX_AHEAD_MILLIS)
        // The first read cannot be dated after the edit that reports it.
        assertEquals(first.hlc.wallMillis, (first.edit as SyncEdit.PutChapterState).firstReadAt)
        val stored = service.record(read.target) as SyncRecord.ChapterState
        assertFalse("The later edit wins", stored.read)
        assertEquals(second.hlc, stored.hlc)
        assertTrue(a.store.outbox.isEmpty())
        // The next edit continues from the corrected stamps, not from the wrong clock.
        a.clock.now -= 60 * 60 * 1000
        assertTrue(a.queue(chapter(1, 2, true)).hlc.wallMillis <= server.now + Hlc.MAX_AHEAD_MILLIS)
    }

    @Test fun aChoiceMadeAfterTheDevicesOwnEarlierChoiceWins() = runBlocking {
        val a = Device()
        a.queue(a.membership(1, true))
        a.sync()
        // Offline: out, then in again. Both were made on revision 1.
        a.queue(a.membership(1, false))
        a.queue(a.membership(1, true))
        a.sync()

        assertTrue(inLibrary(1))
        assertEquals(3L, (service.record(novel(1)) as SyncRecord.Novel).membershipRevision)
        // One choice per push, so the second is sent knowing how the first went.
        assertEquals(listOf(1, 1, 1), service.pushes.map { it.edits.size })
        assertEquals(service.live(), a.store.records)
    }

    @Test fun aRemovalBeatsAnAddMadeWithoutSeeingIt() = runBlocking {
        val a = Device()
        val b = Device()
        a.queue(a.membership(1, true)); a.sync(); b.sync()
        a.queue(a.membership(1, false)); a.sync(); b.sync()
        // Both now see the novel out of the library at revision 2. Each changes it offline.
        a.queue(a.membership(1, true)); a.sync()
        a.queue(a.membership(1, false)); a.sync()
        // b adds it twice. The first add loses, and so must the second: it had not
        // seen the removal either.
        b.queue(b.membership(1, true))
        b.queue(b.membership(1, true))
        val before = service.pushes.size
        assertEquals(SyncReport(pushed = 2, pulled = 1), b.sync())

        assertEquals(listOf(1, 1), service.pushes.drop(before).map { it.edits.size })
        assertFalse(inLibrary(1))
        assertEquals(service.live(), b.store.records)
        a.sync()
        assertEquals(service.live(), a.store.records)
    }

    @Test fun aRefusedEditIsSetAsideAndTheRestGoOn() = runBlocking {
        val a = Device()
        val unknown = SyncEdit.PutCategory(SyncIds.newCategoryId(Random(1)), order = 3)
        a.queue(unknown)
        a.queue(a.membership(1, true))

        assertEquals(SyncReport(pushed = 2, pulled = 1, rejected = 1, fullResync = true), a.sync())
        val kept = a.store.outbox.values.single()
        assertEquals(unknown, kept.edit)
        assertEquals(Rejection.CATEGORY_NAME_REQUIRED, kept.rejection)
        assertNull(kept.batch)
        assertTrue(inLibrary(1))

        // It is not sent again until asked.
        assertEquals(SyncReport(), a.sync())
        assertEquals(1, service.pushes.size)
        assertEquals(1, a.engine.retryRejected())
        assertEquals(SyncReport(pushed = 1, rejected = 1), a.sync())
        assertEquals(2, service.pushes.size)
    }

    @Test fun aForgottenDeviceRegistersAgain() = runBlocking {
        val a = Device()
        a.sync()
        service.forgetDevices()
        a.queue(a.membership(1, true))
        assertEquals(SyncReport(pushed = 1, pulled = 1), a.sync())
        assertEquals(2, service.registrations)
        assertTrue(inLibrary(1))
    }

    @Test fun stateOfAnotherAccountIsRefused() = runBlocking {
        val a = Device()
        a.queue(a.membership(1, true))
        val other = Device(a.store, account = "someone-else")
        val attempts = listOf<suspend () -> Any>(
            { other.sync() }, { other.queue(other.membership(2, true)) }, { other.engine.retryRejected() },
        )
        for (attempt in attempts) {
            try { attempt(); fail("Another account used this state") } catch (_: SyncAccountException) { }
        }
        assertEquals(0, service.registrations)
        assertEquals(1, a.store.outbox.size)
    }

    @Test fun nothingIsQueuedBeforeSyncIsSetUp() = runBlocking {
        val store = MemorySyncStore()
        assertNull(store.transaction { queue(chapter(1, 1, true), START) })
        assertTrue(store.outbox.isEmpty())
        assertNull(store.state)
    }

    @Test fun aNewEditIsStampedAboveEveryChangeSeen() = runBlocking {
        val a = Device()
        val b = Device()
        // a's clock runs a minute ahead: within what the service accepts.
        a.clock.now += 60_000
        val read = a.queue(chapter(1, 1, true))
        a.sync(); b.sync()
        assertEquals(read.hlc, b.state.floor)

        // b's clock is behind a's stamp, but b made its edit after seeing a's.
        val unread = b.queue(chapter(1, 1, false))
        assertTrue(unread.hlc > read.hlc)
        b.sync()
        assertFalse((service.record(read.edit.target) as SyncRecord.ChapterState).read)
    }

    @Test fun aRecordOfAKindNotKeptStillCounts() = runBlocking {
        val a = Device()
        val stamp = Hlc(START + 90_000, 4, "dev_other")
        service.insertOther(RecordRef(RecordKind.RESUME, novel(1).id), stamp)
        assertEquals(SyncReport(pulled = 1, fullResync = true), a.sync())
        assertTrue(a.store.records.isEmpty())
        assertEquals(stamp, a.state.floor)
        assertEquals("c1.1.1", a.state.cursor)
    }

    @Test fun anEditQueuedDuringASyncGoesInTheSameCall() = runBlocking {
        val a = Device()
        a.queue(a.membership(1, true))
        var once = true
        service.beforePull = {
            if (once) {
                once = false
                a.queue(chapter(1, 1, true))
            }
        }
        assertEquals(SyncReport(pushed = 2, pulled = 2, fullResync = true), a.sync())
        assertTrue(a.store.outbox.isEmpty())
        assertEquals(service.live(), a.store.records)
    }

    @Test fun aReplacedStampStaysAboveAChangeTheDeviceHadSeen() = runBlocking {
        val a = Device()
        val b = Device()
        // Four edits in one millisecond: the last carries counter 3.
        repeat(3) { b.queue(chapter(1, it + 2, true)) }
        val read = b.queue(chapter(1, 1, true))
        assertEquals(3, read.hlc.counter)
        b.sync(); a.sync()

        // a marks the chapter unread after seeing b's edit, with a clock an hour ahead.
        a.clock.now += HOUR
        val unread = chapter(1, 1, false)
        a.queue(unread)
        assertEquals(SyncReport(pushed = 1, pulled = 1), a.sync())

        val sent = service.pushes.last().edits.single()
        assertEquals(read.hlc.after(a.state.deviceId), sent.hlc)
        assertFalse((service.record(unread.target) as SyncRecord.ChapterState).read)
    }

    @Test fun aStampTheServiceKeepsRefusingIsSetAside() = runBlocking {
        val a = Device()
        a.sync()
        a.clock.now += HOUR
        a.queue(chapter(1, 1, true))
        // The service's clock falls back before every push, so each new stamp is ahead again.
        service.beforePush = { server.now -= HOUR }

        assertEquals(SyncReport(pushed = 1, rejected = 1), a.sync())
        assertEquals(3, service.pushes.size)
        val kept = a.store.outbox.values.single()
        assertEquals(Rejection.CLOCK_AHEAD, kept.rejection)
        assertNull(kept.batch)
    }

    @Test fun editsThatNoLongerMatchTheirTokenGoAsANewPush() = runBlocking {
        val a = Device()
        a.queue(a.membership(1, true))
        service.failPushes += RemoteFailure.TOKEN_MISMATCH
        assertEquals(SyncReport(pushed = 1, pulled = 1, fullResync = true), a.sync())
        assertEquals(2, service.pushes.size)
        assertNotEquals(service.pushes[0].token, service.pushes[1].token)
        assertEquals(service.pushes[0].edits, service.pushes[1].edits)
        assertTrue(a.store.outbox.isEmpty())

        // Refused again under the new token: the sync fails and the edit stays queued.
        a.queue(a.membership(2, true))
        service.failPushes += listOf(RemoteFailure.TOKEN_MISMATCH, RemoteFailure.TOKEN_MISMATCH)
        try { a.sync(); fail("The failure was hidden") }
        catch (failure: SyncRemoteException) { assertEquals(RemoteFailure.TOKEN_MISMATCH, failure.failure) }
        assertEquals(4, service.pushes.size)
        assertEquals(1, a.store.outbox.size)
    }

    @Test fun anEditTheServiceCannotReadIsFoundAndSetAside() = runBlocking {
        val a = Device()
        repeat(5) { a.queue(chapter(1, it, true)) }
        val bad = chapter(1, 2, true)
        service.unreadable = { it == bad }

        assertEquals(SyncReport(pushed = 5, pulled = 4, rejected = 1, fullResync = true), a.sync())
        // The push of five is refused whole, then each edit goes alone.
        assertEquals(listOf(5, 1, 1, 1, 1, 1), service.pushes.map { it.edits.size })
        val kept = a.store.outbox.values.single()
        assertEquals(bad, kept.edit)
        assertEquals(Rejection.INVALID, kept.rejection)
        assertEquals(4, a.store.records.size)
    }

    @Test fun aServiceThatReadsNoEditStopsTheSync() = runBlocking {
        val a = Device()
        repeat(60) { a.queue(chapter(1, it, true)) }
        service.unreadable = { true }
        try { a.sync(); fail("The failure was hidden") }
        catch (failure: SyncRemoteException) { assertEquals(RemoteFailure.INVALID, failure.failure) }
        // Nothing is lost: every edit is still queued.
        assertEquals(60, a.store.outbox.size)
    }

    @Test fun anAnsweredChoiceRetiresAnEarlierRefusedOne() = runBlocking {
        val a = Device()
        val removal = a.membership(1, false)
        service.unreadable = { it == removal }
        a.queue(removal)
        a.queue(SyncEdit.PutNovel(novel(2).id, SOURCE, "/n/2", Membership(false, 0)))
        service.unreadable = { it is SyncEdit.PutNovel && it.membership?.inLibrary == false }
        a.sync()
        assertEquals(2, a.store.outbox.values.count { it.rejection == Rejection.INVALID })

        // The user adds both novels after the refused removals.
        service.unreadable = { false }
        a.queue(a.membership(1, true))
        a.queue(a.membership(2, true))
        a.sync()
        // The old choices are dropped. What else the first edit carried is kept.
        val kept = a.store.outbox.values.single().edit as SyncEdit.PutNovel
        assertEquals(removal.copy(membership = null), kept)

        assertEquals(1, a.engine.retryRejected())
        a.sync()
        assertTrue(inLibrary(1))
        assertTrue(inLibrary(2))
        assertTrue(a.store.outbox.isEmpty())
    }

    private companion object {
        const val HOUR = 60 * 60 * 1000L
        const val SOURCE = 17L
        const val START = 1_800_000_000_000L
    }
}
