package io.grimoire.reading.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Random

/** A place on another device is seen before this device's own goes over it, and never at the cost of a lost answer. */
open class SyncEngineOrderTest {
    protected open fun newStore(): TestSyncStore = MemorySyncStore()

    @Test fun aPlaceSavedDuringThePullStillNeedsItsOwnLook() = runBlocking {
        val phone = Device()
        phone.sync()
        service.calls.clear()
        service.beforePull = {
            service.beforePull = null
            phone.reads(0.45)
        }
        phone.sync()
        assertEquals(listOf("pull", "pull", "push", "pull"), kinds())
        assertEquals(0.45, phone.progress()!!, 0.0001)
    }

    @Test fun aPlaceSavedDuringPushNeedsOnlyTheFollowingPullWithoutFeatures() = runBlocking {
        var saveDuringPush = false
        lateinit var phone: Device
        phone = Device {
            object : SyncRemote by service.remote {
                override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse {
                    val reply = service.remote.push(deviceId, clientToken, edits)
                    if (saveDuringPush) {
                        saveDuringPush = false
                        phone.reads(0.45, 2)
                    }
                    return reply
                }
            }
        }
        phone.sync()
        val desktop = Device()
        desktop.sync()
        now += 1_000L
        desktop.reads(0.85, 2)
        desktop.sync()
        now += 1_000L
        phone.engine.queue(read(1))
        service.calls.clear()
        saveDuringPush = true
        phone.sync()
        assertFalse(saveDuringPush)
        assertEquals(listOf("push", "pull", "push", "pull"), kinds())
        assertEquals(0.45, phone.progress(2)!!, 0.0001)

        // No concurrent save means the usual single push and pull.
        phone.engine.queue(read(3))
        service.calls.clear()
        phone.sync()
        assertEquals(listOf("push", "pull"), kinds())
    }

    private var now = START
    private val service = FakeSyncService { now }
    private var seed = 0L

    private inner class Device(
        val name: String = "dev",
        /** What the device had when the app was closed, to start it again. */
        val store: TestSyncStore = newStore(),
        remote: (TestSyncStore) -> SyncRemote = { service.remote },
    ) {
        var ahead = 0L
        val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, remote(store), { now + ahead }, Random(++seed))
        suspend fun sync() = engine.sync()
        suspend fun reads(fraction: Double, chapter: Int = 1) = engine.queue(place(chapter, fraction))
        fun progress(chapter: Int = 1) = (store.records[ref(chapter)] as SyncRecord.ChapterState?)?.progress?.fraction
    }

    /** A device with a version from before: it hears of nothing while it still has an edit to send. */
    private fun oldDevice() = Device { store ->
        object : SyncRemote by service.remote {
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse =
                if (cursor != null && store.outbox.values.any { it.rejection == null }) {
                    PullResponse(emptyList(), cursor, upToDate = true, serverTime = now)
                } else {
                    service.remote.pull(deviceId, cursor, limit)
                }
        }
    }

    private fun place(chapter: Int, fraction: Double) =
        SyncEdit.PutChapterState(ref(chapter).id, NOVEL, "/c/$chapter", progress = ChapterProgress(fraction))

    private fun read(chapter: Int, read: Boolean = true) =
        SyncEdit.PutChapterState(ref(chapter).id, NOVEL, "/c/$chapter", ReadIntent(read, ReadCause.EXPLICIT))

    private fun ref(chapter: Int) = RecordRef(RecordKind.CHAPTER_STATE, SyncIds.chapterId(NOVEL, "/c/$chapter"))

    private suspend fun Device.syncFails(with: RemoteFailure = RemoteFailure.UNAVAILABLE): SyncRemoteException {
        try { sync() } catch (failure: SyncRemoteException) { return failure.also { assertEquals(with, it.failure) } }
        fail("The failure was hidden")
        throw AssertionError()
    }

    private fun kinds() = service.calls.map { it.substringBefore(' ') }

    @Test fun aFurtherPlaceIsSeenBeforeThisDevicesOwnGoesOverIt() = runBlocking {
        val phone = Device()
        val desktop = Device()
        phone.reads(0.38); phone.sync(); desktop.sync()

        now += 60_000; phone.reads(0.80); phone.sync()
        now += 60_000; desktop.reads(0.44)
        var seen: Double? = null
        service.beforePush = { seen = desktop.progress() }
        service.calls.clear()
        desktop.sync()

        assertEquals("The 80% reached the device before its 44% was sent", 0.80, seen)
        assertEquals(listOf("pull", "push", "pull"), kinds())
        // The newest place still wins.
        assertEquals(0.44, desktop.progress())
        phone.sync()
        assertEquals(0.44, phone.progress())
    }

    @Test fun theChapterOpenedElsewhereIsSeenBeforeThisDevicesOwn() = runBlocking {
        val phone = Device()
        val desktop = Device()
        phone.sync(); desktop.sync()
        phone.engine.queue(SyncEdit.PutResume(NOVEL, ref(6).id)); phone.sync()
        now += 1_000
        desktop.engine.queue(SyncEdit.PutResume(NOVEL, ref(5).id))
        var seen: String? = null
        service.beforePush = { seen = (desktop.store.records[RecordRef(RecordKind.RESUME, NOVEL)] as SyncRecord.Resume?)?.chapterId }
        desktop.sync()
        assertEquals(ref(6).id, seen)
    }

    @Test fun otherEditsGoWithoutLookingFirst() = runBlocking {
        val a = Device()
        a.sync()
        a.engine.queue(read(1))
        service.calls.clear()
        a.sync()
        assertEquals(listOf("push", "pull"), kinds())
        // Nothing to send: one pull, as before.
        service.calls.clear()
        a.sync()
        assertEquals(listOf("pull"), kinds())
        // The first sync brings the whole account anyway, after what is queued.
        val b = Device()
        b.reads(0.5, chapter = 9)
        service.calls.clear()
        b.sync()
        assertEquals(listOf("push", "pull"), kinds())
    }

    @Test fun aPlaceMadeOfflineIsNotSentBeforeTheLookThatFailed() = runBlocking {
        val a = Device()
        val b = Device()
        a.reads(0.1); a.sync(); b.sync()
        b.reads(0.3)
        service.failPull = service.pulls + 1
        b.syncFails()
        assertEquals(0, b.store.outbox.values.count { it.batch != null })
        // The network is back, and the other device read on meanwhile.
        now += 1_000; a.reads(0.9); a.sync()
        var seen: Double? = null
        service.beforePush = { seen = b.progress() }
        b.sync()
        assertEquals(0.9, seen)
    }

    @Test fun aPlaceThatWaitsIsReplacedByTheNextOne() = runBlocking {
        val a = Device()
        a.sync()
        a.engine.queue(read(1))
        for (place in listOf(0.1, 0.2, 0.3)) { now += 60_000; a.reads(place) }
        a.engine.queue(SyncEdit.PutResume(NOVEL, ref(5).id))
        a.engine.queue(SyncEdit.PutResume(NOVEL, ref(6).id))
        assertEquals("The mark, one place and one resume", 3, a.store.outbox.size)

        // One whose push went out unanswered stays as it was sent.
        service.loseNextPushAnswer = true
        a.syncFails()
        now += 60_000; a.reads(0.4)
        assertEquals(4, a.store.outbox.size)
        a.sync()
        assertEquals(0.4, a.progress()!!, 0.0)
        assertEquals(0, a.store.outbox.size)
    }

    @Test fun aLostAnswerIsSettledBeforeAnythingIsPulled() = runBlocking {
        val a = Device()
        val b = Device()
        a.reads(0.1); a.sync(); b.sync()
        b.reads(0.3)
        service.loseNextPushAnswer = true
        b.syncFails()
        val lost = service.pushes.last()

        // Meanwhile the other device is further, and this one has read on too.
        now += 1_000; a.reads(0.9); a.sync()
        now += 1_000; b.reads(0.35)
        service.calls.clear()
        var seen: Double? = null
        service.beforePush = { seen = b.progress() }
        b.sync()

        assertEquals(listOf("push", "pull", "push", "pull"), kinds())
        assertEquals("push ${lost.token}", service.calls.first())
        assertEquals(lost.edits, service.pushes[service.pushes.size - 2].edits)
        assertEquals("The repeated answer was followed by the news", 0.9, seen)
        assertEquals(0.35, b.progress())
        assertTrue(b.store.outbox.isEmpty())
        assertEquals(service.live(), b.store.records)
    }

    @Test fun aWaitingPushBehindAFreedEditIsSettledFirstToo() = runBlocking {
        val a = Device()
        a.sync()
        val refused = SyncEdit.PutCategory(SyncIds.newCategoryId(Random(1)), order = 3)
        a.engine.queue(refused)
        a.sync()
        a.engine.queue(read(1)); a.engine.queue(read(2))
        service.loseNextPushAnswer = true
        a.syncFails()
        val lost = service.pushes.last()
        assertEquals(1, a.engine.retryRejected())
        a.reads(0.5)
        service.calls.clear()
        assertEquals(1, a.sync().rejected)
        assertEquals("push ${lost.token}", service.calls.first())
        assertEquals(listOf("push", "pull", "push", "pull"), kinds())
        assertEquals(listOf<SyncEdit>(refused), a.store.outbox.values.map { it.edit })
    }

    @Test fun aWaitingPushTheServiceCannotReadIsAnsweredAndTakenApartLater() = runBlocking {
        val a = Device()
        a.sync()
        a.engine.queue(read(1)); a.engine.queue(read(2))
        service.failPush = service.pushes.size + 1
        a.syncFails()
        a.reads(0.5)
        service.unreadable = { it == read(2) }
        assertEquals(1, a.sync().rejected)
        assertEquals(listOf<SyncEdit>(read(2)), a.store.outbox.values.map { it.edit })
        assertEquals(service.live(), a.store.records)
    }

    @Test fun aFetchBringsNewsAndSendsNothing() = runBlocking {
        val a = Device()
        val b = Device()
        b.sync()
        a.reads(0.8); a.sync()
        b.engine.queue(read(7))
        service.calls.clear()
        assertEquals(SyncReport(pulled = 1, unsent = true, completedPull = true), b.engine.fetch())
        assertTrue(b.engine.hasPending())
        assertEquals(listOf("pull"), kinds())
        assertEquals(0.8, b.progress())
        assertEquals(1, b.store.outbox.size)
        val pushed = b.sync()
        assertFalse(pushed.unsent)
        assertFalse(b.engine.hasPending())
        assertTrue(b.store.outbox.isEmpty())
    }

    @Test fun aFetchNeverRunsWhileAPushIsUnanswered() = runBlocking {
        val a = Device()
        a.sync()
        a.engine.queue(read(1))
        service.loseNextPushAnswer = true
        a.syncFails()
        service.calls.clear()
        assertNull(a.engine.fetch())
        assertEquals(emptyList<String>(), service.calls)
        a.sync()
        assertNotNull(a.engine.fetch())

        // The hidden-categories lock travels in a push of its own: the same holds for it.
        a.store.transaction { queueHiddenLock(HiddenLock.DISABLED, SyncClock.wallOnly { now }) }
        service.loseNextPushAnswer = true
        a.syncFails()
        service.calls.clear()
        assertNull(a.engine.fetch())
        assertEquals(emptyList<String>(), service.calls)
        a.sync()
        assertNotNull(a.engine.fetch())
        Unit
    }

    @Test fun atTheDailyLimitNothingIsLostAndNewsStillComes() = runBlocking {
        val a = Device()
        val b = Device()
        a.reads(0.1); a.sync(); b.sync()
        a.reads(0.8); a.sync()
        service.capped = true
        b.engine.queue(read(2)); b.reads(0.3, chapter = 3)

        val refused = b.syncFails()
        assertTrue(refused.throttled)
        assertEquals(40_000L, refused.retryAfterSeconds)
        assertEquals("The news came with the failed sync", 0.8, b.progress())
        assertEquals(2, b.store.outbox.size)
        // The service said it took nothing, so nothing waits for an answer.
        assertTrue(b.store.outbox.values.all { it.batch == null && it.rejection == null })

        service.capped = false
        a.reads(0.9); a.sync()
        service.capped = true
        assertEquals(SyncReport(pulled = 1, unsent = true, completedPull = true), b.engine.fetch())
        assertTrue(b.engine.hasPending())
        assertEquals(0.9, b.progress())

        service.capped = false
        assertEquals(2, b.sync().pushed)
        assertTrue(b.store.outbox.isEmpty())
        assertEquals(service.live(), b.store.records)
    }

    @Test fun aPushThereIsNoRoomForGetsSmallerWithTheNewestPlaceInIt() = runBlocking {
        val a = Device()
        val b = Device()
        a.sync(); b.sync()
        repeat(50) { a.engine.queue(read(100 + it)); now += 1_000 }
        a.reads(0.3, chapter = 1); now += 1_000
        a.reads(0.6, chapter = 2)
        service.allowance = 1
        service.pushes.clear()

        val refused = a.syncFails()
        assertTrue(refused.throttled)
        // The wait is that of the smaller push, not the one of 40.
        assertEquals(FakeSyncService.CHANGE_SECONDS, refused.retryAfterSeconds)
        assertEquals(listOf(40, 1, 2, 1), service.pushes.map { it.edits.size })
        assertEquals("The newest place went first", 0.6, (service.pushes[1].edits.single().edit as SyncEdit.PutChapterState).progress?.fraction)
        b.sync()
        assertEquals(0.6, b.progress(2))
        assertEquals(51, a.store.outbox.size)
        assertTrue(a.store.outbox.values.all { it.batch == null && it.rejection == null })

        // The next one starts small, and grows while there is room.
        service.allowance = 1_000
        service.pushes.clear()
        a.sync()
        assertEquals(listOf(1, 2, 4, 8, 16, 20), service.pushes.map { it.edits.size })
        assertEquals(0.3, (service.pushes[0].edits.single().edit as SyncEdit.PutChapterState).progress?.fraction)
        assertTrue(a.store.outbox.isEmpty())
        assertEquals(service.live(), a.store.records)
    }

    /** At a limit of pushes, a smaller one waits as long: the next is a full one again. */
    @Test fun aLimitOfPushesDoesNotMakeThemSmaller() = runBlocking {
        val a = Device()
        a.sync()
        repeat(50) { a.engine.queue(read(100 + it)) }
        service.capped = true
        service.pushes.clear()
        a.syncFails()
        assertEquals(listOf(40, 1), service.pushes.map { it.edits.size })
        service.capped = false
        service.pushes.clear()
        a.sync()
        assertEquals(listOf(40, 10), service.pushes.map { it.edits.size })
    }

    /** The place that went before the older edits is not the first of the queue. */
    @Test fun aSmallPushWithoutAnAnswerIsRepeatedAsItWas() = runBlocking {
        val a = Device()
        a.sync()
        repeat(45) { a.engine.queue(read(100 + it)) }
        a.reads(0.6)
        service.allowance = 1
        a.syncFails()
        now += 1_000; a.reads(0.7)
        service.allowance = 1
        service.loseNextPushAnswer = true
        service.pushes.clear()
        a.syncFails()
        val lost = service.pushes.single()
        assertEquals(0.7, (lost.edits.single().edit as SyncEdit.PutChapterState).progress?.fraction)
        assertNull("Nothing is fetched meanwhile", a.engine.fetch())

        // Read on, and with room for everything: the unanswered push still goes first, unchanged.
        now += 1_000; a.reads(0.8)
        service.allowance = null
        service.pushes.clear()
        a.sync()
        assertEquals(lost, service.pushes.first())
        assertTrue(a.store.outbox.isEmpty())
        assertEquals(0.8, a.progress())
        assertEquals(service.live(), a.store.records)
    }

    /** The app was closed meanwhile, so nothing remembers that the service had little room. */
    @Test fun aPlaceSentBeforeOlderEditsIsRepeatedFirstAfterARestart() = runBlocking {
        val a = Device()
        a.sync()
        repeat(45) { a.engine.queue(read(100 + it)) }
        a.reads(0.6)
        service.allowance = 1
        a.syncFails()
        now += 1_000; a.reads(0.7)
        service.allowance = 1
        service.loseNextPushAnswer = true
        service.pushes.clear()
        a.syncFails()
        val lost = service.pushes.single()

        val again = Device(store = a.store)
        // The network goes once more, in the middle: there is still one push without an answer, and no pull.
        service.pushes.clear()
        service.calls.clear()
        service.failPush = 1
        again.syncFails()
        assertEquals(listOf(lost.token), again.store.outbox.values.mapNotNull { it.batch }.distinct())
        assertEquals(listOf("push"), kinds())

        service.failPush = null
        service.allowance = null
        service.pushes.clear()
        again.sync()
        assertEquals(lost, service.pushes.first())
        assertTrue(again.store.outbox.isEmpty())
        assertEquals(service.live(), again.store.records)
    }

    /**
     * An edit went alone, to find the one the service cannot read, and its answer was lost. The edit
     * before it goes first then, so that there is something to compare it with, and a pull may come between.
     */
    @Test fun aPullThatPassesAPushOfASearchLosesNothing() = runBlocking {
        val a = Device()
        val b = Device()
        a.sync(); b.sync()
        val bad = read(100)
        listOf(bad, read(101), read(102)).forEach { a.engine.queue(it) }
        service.unreadable = { it == bad }
        service.pushes.clear()
        // All three, then the first alone, then the second.
        service.beforePush = { if (service.pushes.size == 2) service.loseNextPushAnswer = true }
        a.syncFails()
        service.beforePush = null
        val lost = service.pushes.last()
        assertEquals(listOf(read(101)), lost.edits.map { it.edit })

        // Another device changes the same chapter. The first edit finds no room, and the pull runs.
        now += 1_000
        b.sync(); b.engine.queue(read(101, read = false)); b.sync()
        service.capped = true
        a.syncFails()
        fun Device.isRead(chapter: Int) = (store.records[ref(chapter)] as SyncRecord.ChapterState?)?.read
        assertEquals(false, a.isRead(101))
        assertEquals(listOf(lost.token), a.store.outbox.values.mapNotNull { it.batch }.distinct())

        // Two pushes wait for their answers now.
        service.capped = false
        service.failPush = service.pushes.size + 1
        a.syncFails()
        assertEquals(2, a.store.outbox.values.mapNotNull { it.batch }.distinct().size)
        service.failPush = null
        a.sync()
        assertEquals("The older answer does not win", false, a.isRead(101))
        assertEquals(service.live(), a.store.records)
        assertEquals(listOf(bad to Rejection.INVALID), a.store.outbox.values.map { it.edit to it.rejection })
    }

    /** The first answer to a push says what was so then. What is deleted since, a pull of everything does not name. */
    @Test fun anAnswerDuringAPullOfEverythingDoesNotBringBackWhatIsGone() = runBlocking {
        val a = Device()
        val b = Device()
        a.sync()
        repeat(5) { b.engine.queue(read(100 + it)) }
        b.sync()
        val gone = SyncEdit.PutCategory("cat_gone", name = "Gone")
        a.engine.queue(gone)
        service.loseNextPushAnswer = true
        a.syncFails()
        b.sync()
        b.engine.queue(SyncEdit.DeleteCategory(gone.categoryId)); b.sync()
        service.prune()
        service.pageSize = 2

        // The lock goes before every edit. There is no room for it, so the pull of everything
        // begins with the push still waiting, and stops before it is where the category was.
        a.store.transaction { queueHiddenLock(HiddenLock.DISABLED, SyncClock.wallOnly { now }) }
        service.capped = true
        service.failPull = service.pulls + 3
        a.syncFails()
        assertTrue("In the middle of it", checkNotNull(a.store.transaction { state() }).fullResync)
        assertEquals(1, a.store.outbox.values.count { it.batch != null })
        service.capped = false
        service.failPull = null
        a.sync()
        assertTrue(a.store.outbox.isEmpty())
        assertEquals(service.live(), a.store.records)
    }

    /** An edit older than what the service has is answered with that, and the pull of everything has not come to it yet. */
    @Test fun anAnswerDuringAPullOfEverythingStays() = runBlocking {
        // Brand-new (unestablished) device starts its first pull of everything, fails partway,
        // sends an older place mid-pull, receives the newer 0.8 answer, and completes the pull.
        val a = Device()
        val b = Device()
        repeat(5) { b.engine.queue(read(100 + it)) }
        b.sync()
        now += 60_000; b.reads(0.8); b.sync()

        service.pageSize = 2
        service.failPull = service.pulls + 2
        a.syncFails()
        val mid = checkNotNull(a.store.transaction { state() })
        assertTrue("In the middle of it", mid.fullResync)
        assertFalse("Unestablished device does not hold back initial sync", mid.pullFirst)
        assertNull(a.progress())
        a.ahead = -30_000
        a.engine.queue(place(1, 0.3))
        service.failPull = service.pulls + 1
        a.syncFails()
        assertTrue(a.store.outbox.isEmpty())
        assertEquals(0.8, a.progress())

        service.failPull = null
        a.sync()
        assertEquals(service.live(), a.store.records)
    }

    /** An established device interrupted during a forced full pull holds a waiting place until the pull completes. */
    @Test fun anEstablishedDeviceHoldsAPlaceDuringInterruptedForcedPullUntilPullCompletes() = runBlocking {
        val a = Device()
        val b = Device()
        val gone = SyncEdit.PutCategory("cat_gone", name = "Gone")
        b.engine.queue(gone); b.sync(); a.sync()
        b.engine.queue(SyncEdit.DeleteCategory(gone.categoryId)); b.sync()
        repeat(5) { b.engine.queue(read(100 + it)) }
        b.sync()
        now += 60_000; b.reads(0.8); b.sync()

        service.prune()
        service.pageSize = 2
        service.failPull = service.pulls + 3
        a.syncFails()
        val mid = checkNotNull(a.store.transaction { state() })
        assertTrue("In the middle of forced full pull", mid.fullResync)
        assertTrue("Established device keeps pullFirst through interrupted forced scan", mid.pullFirst)
        assertNull(a.progress())

        // Queue a newer local lower place while the forced pull is interrupted: must NOT push before pull finishes!
        a.ahead = 60_000
        a.engine.queue(place(1, 0.3))
        service.failPull = service.pulls + 1
        a.syncFails()
        assertEquals("Waiting place must stay queued until forced full pull finishes", 1, a.store.outbox.size)
        assertEquals("Remote 0.8 must not be overwritten before pull finishes", 0.8, (service.live()[ref(1)] as SyncRecord.ChapterState).progress?.fraction)

        var seenBeforePush: Double? = null
        service.beforePush = { seenBeforePush = a.progress() }
        service.failPull = null
        a.sync()
        assertEquals("The 0.8 place must reach the device before its newer 0.3 goes out", 0.8, seenBeforePush)
        assertTrue(a.store.outbox.isEmpty())
        assertEquals(0.3, a.progress())
        assertEquals(service.live(), a.store.records)
    }

    /** The answer to a push that is repeated is the first one, and the pull may be past it by then. */
    @Test fun anAnswerFromBeforeThePullDoesNotReplaceWhatThePullBrought() = runBlocking {
        val a = Device()
        val b = Device()
        val category = SyncEdit.PutCategory("cat_one", name = "One")
        a.reads(0.3); a.sync(); b.sync()
        now += 1_000; a.reads(0.4); a.engine.queue(category)
        service.loseNextPushAnswer = true
        a.syncFails()
        now += 1_000; b.reads(0.7); b.engine.queue(SyncEdit.DeleteCategory(category.categoryId)); b.sync()

        // The lock goes before every edit. There is no room for it, so nothing is sent, and the pull runs.
        a.store.transaction { queueHiddenLock(HiddenLock.DISABLED, SyncClock.wallOnly { now }) }
        service.capped = true
        a.syncFails()
        assertEquals("The push still waits", 2, a.store.outbox.values.count { it.batch != null })
        assertEquals(0.7, a.progress())

        service.capped = false
        a.sync()
        assertEquals(0.7, a.progress())
        assertNull("Deleted elsewhere since", a.store.records[category.target])
        assertTrue(a.store.outbox.isEmpty())
        assertEquals(service.live(), a.store.records)
    }

    @Test fun aRepeatedPushThereIsNoRoomForIsAnsweredAndGetsSmaller() = runBlocking {
        val a = Device()
        a.sync()
        repeat(45) { a.engine.queue(read(100 + it)) }
        a.reads(0.6)
        // It never reached the service.
        service.failPush = service.pushes.size + 1
        a.syncFails()
        assertEquals(40, a.store.outbox.values.count { it.batch != null })
        service.failPush = null
        service.allowance = 1
        service.pushes.clear()
        assertTrue(a.syncFails().throttled)
        assertEquals(listOf(40, 1, 2, 1), service.pushes.map { it.edits.size })
        assertEquals(0.6, a.progress())
        assertTrue(a.store.outbox.values.all { it.batch == null })
    }

    @Test fun aPlaceInANovelTheServiceDoesNotHaveYetWaitsForIt() = runBlocking {
        val a = Device()
        a.sync()
        repeat(45) { a.engine.queue(read(100 + it)) }
        a.engine.queue(SyncEdit.PutNovel(NOVEL, 17L, "/n/1", rating = Choice.Set(5)))
        a.reads(0.6)
        service.allowance = 1
        service.pushes.clear()
        a.syncFails()
        assertEquals(ref(100), service.pushes[1].edits.single().edit.target)
        assertNull(a.progress())
    }

    /** Desktop's store shows an empty queue while it waits. */
    @Test fun aStoreThatKeepsItsQueueBackIsNotSentFrom() = runBlocking {
        val inner = newStore()
        var held = false
        val store = object : SyncStore by inner {
            override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T = inner.transaction {
                if (!held) block() else object : SyncTransaction by this {
                    override suspend fun sendable(limit: Int): List<QueuedEdit> = emptyList()
                }.block()
            }
        }
        val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, service.remote, { now }, Random(9))
        engine.sync()
        repeat(45) { engine.queue(read(100 + it)) }
        service.allowance = 0
        try { engine.sync(); fail("The failure was hidden") } catch (failure: SyncRemoteException) { assertTrue(failure.throttled) }
        engine.queue(place(1, 0.5))
        service.allowance = null
        service.pushes.clear()
        held = true
        engine.sync()
        assertTrue(service.pushes.isEmpty())
        held = false
        engine.sync()
        assertTrue(inner.outbox.isEmpty())
    }

    @Test fun aHiddenLockAtTheDailyLimitHoldsBackNoNews() = runBlocking {
        val a = Device()
        val b = Device()
        b.sync()
        a.reads(0.8); a.sync()
        b.store.transaction { queueHiddenLock(HiddenLock.DISABLED, SyncClock.wallOnly { now }) }
        service.capped = true
        assertTrue(b.syncFails().throttled)
        assertEquals(0.8, b.progress())
        assertNull(b.store.pendingLock?.batch)
        assertNotNull(b.engine.fetch())
        service.capped = false
        b.sync()
        assertNull(b.store.pendingLock)
        assertNotNull(service.lock)
        Unit
    }

    @Test fun anAnswerLostBeforeTheLimitWasReachedIsStillGiven() = runBlocking {
        val a = Device()
        a.sync()
        a.engine.queue(read(1))
        service.loseNextPushAnswer = true
        a.syncFails()
        service.capped = true
        a.sync()
        assertTrue(a.store.outbox.isEmpty())
    }

    @Test fun aRateLimitOnAnotherRequestIsNoAnswerToThePush() = runBlocking {
        val a = Device()
        a.sync()
        a.engine.queue(read(1))
        service.loseNextPushAnswer = true
        a.syncFails()
        val limit = { SyncRemoteException(RemoteFailure.UNAVAILABLE, retryAfterSeconds = 5, throttled = true) }
        // The app was started again: its first request registers the device.
        val again = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), a.store, service.remote, { now }, Random(5))
        service.failRegistration = limit()
        try { again.sync(); fail("The failure was hidden") }
        catch (failure: SyncRemoteException) {
            assertEquals(5L, failure.retryAfterSeconds)
            assertEquals(false, failure.throttled)
        }
        assertNotNull("Still waiting", a.store.outbox.values.single().batch)
        assertNull(again.fetch())
        again.sync()
        assertTrue(a.store.outbox.isEmpty())
        // A pull that is turned away does not read as a full day's pushes.
        service.refusePull = limit()
        assertEquals(false, a.syncFails().throttled)
    }

    @Test fun aLookThatCannotGoOnDoesNotKeepThePlaceBack() = runBlocking {
        val store = newStore()
        var pushed = 0
        // This service's pulls never get anywhere.
        val remote = object : SyncRemote by service.remote {
            var stuck = false
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse {
                pushed++
                return service.remote.push(deviceId, clientToken, edits)
            }
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse =
                if (stuck) PullResponse(emptyList(), checkNotNull(cursor), upToDate = false, serverTime = now)
                else service.remote.pull(deviceId, cursor, limit)
        }
        val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, remote, { now }, Random(77))
        engine.sync()
        remote.stuck = true
        engine.queue(place(1, 0.5))
        try { engine.sync(); fail("The failure was hidden") }
        catch (failure: SyncRemoteException) { assertEquals(RemoteFailure.INVALID, failure.failure) }
        assertEquals(1, pushed)
        assertTrue(store.outbox.isEmpty())
    }

    @Test fun anOldAndANewVersionAgreeOnTheNewestPlace() = runBlocking {
        val new = Device()
        val old = oldDevice()
        new.reads(0.38); new.sync(); old.sync()

        // The old one is behind and writes over the further place, as it always did.
        now += 1_000; new.reads(0.80); new.sync()
        now += 1_000; old.reads(0.44)
        var seenByOld: Double? = null
        service.beforePush = { seenByOld = old.progress() }
        old.sync()
        assertEquals("An old version still does not see it first", 0.38, seenByOld)
        // The new one learns of the lower place while it still holds its own.
        assertEquals(0.80, new.progress())
        service.beforePush = null
        new.sync()
        assertEquals(0.44, new.progress())
        assertEquals(0.44, old.progress())

        // The other way round the new one sees the further place first.
        now += 1_000; old.reads(0.90); old.sync()
        now += 1_000; new.reads(0.50)
        var seenByNew: Double? = null
        service.beforePush = { seenByNew = new.progress() }
        new.sync()
        assertEquals(0.90, seenByNew)
        old.sync()
        assertEquals(0.50, old.progress())
        assertEquals(service.live(), old.store.records)
        assertEquals(service.live(), new.store.records)
    }

    @Test fun whateverIsLostDevicesOfBothVersionsAgreeInTheEnd() = runBlocking {
        repeat(60) { run ->
            val random = Random(1_000L + run)
            val devices = listOf(Device("new"), oldDevice(), Device("new"))
            devices.forEach { it.sync() }
            repeat(40) {
                now += random.nextInt(20_000).toLong()
                val device = devices[random.nextInt(devices.size)]
                when (random.nextInt(9)) {
                    0, 1, 2 -> device.reads(random.nextInt(101) / 100.0, 1 + random.nextInt(3))
                    3 -> device.engine.queue(read(1 + random.nextInt(3), random.nextBoolean()))
                    4 -> service.loseNextPushAnswer = true
                    5 -> service.capped = random.nextInt(4) == 0
                    6 -> { service.failPull = service.pulls + 1 }
                    7 -> service.allowance = random.nextInt(5).takeIf { it > 0 }
                    else -> Unit
                }
                val waiting = device.store.outbox.values.firstOrNull { it.batch != null }?.batch
                val from = service.calls.size
                try { if (random.nextBoolean()) device.sync() else device.engine.fetch() } catch (_: SyncRemoteException) { }
                val calls = service.calls.drop(from)
                if (waiting != null && calls.isNotEmpty()) {
                    assertEquals("Run $run: something ran before the waiting push was sent again", "push $waiting", calls.first())
                }
            }
            service.capped = false; service.allowance = null; service.loseNextPushAnswer = false; service.failPull = null
            repeat(2) { devices.forEach { it.sync() } }
            for (device in devices) {
                assertTrue("Run $run", device.store.outbox.isEmpty())
                assertEquals("Run $run", service.live(), device.store.records)
            }
        }
    }

    @Test fun fetchReportsUnsentEditsWithoutDroppingThem() = runBlocking {
        val a = Device()
        val b = Device()
        a.sync(); b.sync()
        // No pending edits: fetch reports unsent = false.
        assertEquals(SyncReport(pulled = 0, unsent = false, completedPull = true), b.engine.fetch())
        assertFalse(b.engine.hasPending())

        // Offline local edit plus a remote change: fetch pulls and flags unsent = true.
        a.reads(0.8); a.sync()
        now += 1_000
        b.reads(0.3)
        val fetched = b.engine.fetch()!!
        assertEquals(1, fetched.pulled)
        assertTrue(fetched.unsent)
        assertTrue(b.engine.hasPending())

        // Subsequent sync sends the pending edit and clears unsent.
        val synced = b.sync()
        assertEquals(1, synced.pushed)
        assertFalse(synced.unsent)
        assertFalse(b.engine.hasPending())
        assertEquals(0.3, b.progress())
    }

    private companion object {
        const val START = 1_800_000_000_000L
        val NOVEL = SyncIds.novelId(17L, "/n/1")
    }
}

/** The same on [SqlSyncStore] over real SQLite. */
class SqlSyncEngineOrderTest : SyncEngineOrderTest() {
    override fun newStore(): TestSyncStore = SqliteSyncStore()
}
