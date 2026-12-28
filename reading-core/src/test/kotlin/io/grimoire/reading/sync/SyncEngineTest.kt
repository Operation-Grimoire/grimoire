package io.grimoire.reading.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

/** The engine's rules, on the store [newStore] gives. */
open class SyncEngineTest {
    protected open fun newStore(): TestSyncStore = MemorySyncStore()

    private class Clock(var now: Long)

    private val server = Clock(START)
    private val service = FakeSyncService { server.now }
    private var seed = 0L

    private inner class Device(val store: TestSyncStore = newStore(), account: String = "owner") {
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

    private fun book(n: Int): SyncEdit.PutNovel {
        val sha = n.toString(16).repeat(64)
        val url = LocalBooks.novelUrl("epub", sha)
        return SyncEdit.PutNovel(SyncIds.novelId(-1, url), -1, url, file = NovelFile(sha, 1000L + n, "epub", "application/epub+zip", "Book $n.epub"))
    }

    @Test fun aSourceFileNeedsTheLatestFlagButOtherFieldsAndImportsAlwaysGo() = runBlocking {
        val a = Device()
        val source = a.membership(1, true).copy(file = book(1).file)
        a.queue(source)
        a.queue(book(2))
        assertTrue(a.sync().fileRefusals.isEmpty())
        assertTrue(inLibrary(1))
        assertNull((service.record(source.target) as SyncRecord.Novel).file)
        assertEquals(book(2).file, (service.record(book(2).target) as SyncRecord.Novel).file)
        service.features = SyncFeatures(sourceBookFiles = true)
        a.sync()
        assertTrue(a.state.features.sourceBookFiles)
        a.queue(source.copy(membership = null, rating = Choice.Set(5)))
        service.features = SyncFeatures()
        a.engine.fetch()
        assertTrue(a.sync().fileRefusals.isEmpty())
        assertEquals(5, (service.record(source.target) as SyncRecord.Novel).rating)
        assertNull((service.record(source.target) as SyncRecord.Novel).file)
        assertTrue(a.store.outbox.isEmpty())
    }

    @Test fun aRevokedSourceEditIsStrippedOnFirstDispatchAndOnReplayOnlyForItsBook() = runBlocking {
        service.features = SyncFeatures(sourceBookFiles = true)
        val device = Device()
        device.sync()
        val allowed = mutableSetOf(novel(1).id, novel(2).id)
        val guarded = SyncEngine(
            "owner", SyncDevice(SyncDevice.Platform.DESKTOP_LINUX, "1"), device.store, service.remote,
            SyncClock.wallOnly { START }, Random(7), sourceFileConsent = { SourceFileConsent(allowed.toSet()) },
        )
        val first = device.membership(1, true).copy(file = book(1).file, rating = Choice.Set(8))
        val second = device.membership(2, true).copy(file = book(2).file)
        guarded.queue(first)
        guarded.queue(second)
        guarded.queue(book(3))
        service.failPushes.add(RemoteFailure.UNAVAILABLE)
        assertTrue(runCatching { guarded.sync() }.exceptionOrNull() is SyncRemoteException)
        allowed.remove(first.novelId)
        guarded.sync()
        assertEquals(8, (service.record(first.target) as SyncRecord.Novel).rating)
        assertNull((service.record(first.target) as SyncRecord.Novel).file)
        assertEquals(second.file, (service.record(second.target) as SyncRecord.Novel).file)
        assertEquals(book(3).file, (service.record(book(3).target) as SyncRecord.Novel).file)
        guarded.queue(first.copy(membership = null, rating = Choice.Set(9)))
        guarded.sync()
        assertEquals(9, (service.record(first.target) as SyncRecord.Novel).rating)
        assertNull((service.record(first.target) as SyncRecord.Novel).file)
        assertTrue(device.store.outbox.isEmpty())
    }

    /**
     * The details of a file go in a push of their own, whichever push loses its answer. Taking them back
     * before the repetition releases no other edit: an add sent again would lift the removal after it.
     */
    @Test fun takingBackAFileCannotPromoteAnOldRemovalOfAnotherBook() = runBlocking {
        service.features = SyncFeatures(sourceBookFiles = true)
        suspend fun checkChoice(ordinary: Int, changeFile: Boolean, loseFile: Boolean) {
            val what = "Changed file = $changeFile, lost the push with the file = $loseFile"
            val epub = ordinary + 1
            val store = SqliteSyncStore()
            val a = Device(store)
            val b = Device()
            val file = checkNotNull(book(epub).file)
            var currentHash = file.sha256
            var lose = loseFile
            val guarded = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1"), store, service.remote,
                SyncClock.wallOnly { START }, Random(++seed), sourceFileConsent = { edits ->
                    if (lose) service.loseNextPushAnswer = true
                    lose = false
                    SourceFileConsent(edits.filter { it.file?.sha256 == currentHash }.mapTo(HashSet()) { it.novelId })
                })
            guarded.queue(a.membership(epub, true))
            guarded.sync()
            val start = service.pushes.size
            val add = a.membership(ordinary, true)
            val attachment = SyncEdit.PutNovel(novel(epub).id, SOURCE, "/n/$epub", file = file)
            val before = listOf(add, chapter(epub, 1, true).copy(chapterTitle = "Forest"))
            val after = chapter(epub, 2, true).copy(chapterTitle = "River")
            (before + attachment + after).forEach { guarded.queue(it) }
            if (!loseFile) service.loseNextPushAnswer = true
            assertTrue(what, runCatching { guarded.sync() }.exceptionOrNull() is SyncRemoteException)
            val frozen = store.outbox.values.filter { it.batch != null }
            assertEquals(what, if (loseFile) listOf(attachment) else before, frozen.map { it.edit })
            assertEquals(what, listOf(before, listOf(attachment)).take(if (loseFile) 2 else 1), service.pushes.drop(start).map { push -> push.edits.map { it.edit } })
            assertEquals(what, file.takeIf { loseFile }, (service.record(novel(epub)) as SyncRecord.Novel).file)
            val sent = service.pushes.size
            guarded.queue(a.membership(ordinary, false))
            b.sync()
            assertTrue(what, inLibrary(ordinary))
            b.queue(b.membership(ordinary, false))
            b.sync()
            b.queue(b.membership(ordinary, true))
            b.sync()
            assertEquals(what, 3L, (service.record(novel(ordinary)) as SyncRecord.Novel).membershipRevision)
            if (changeFile) {
                currentHash = "f".repeat(64)
                store.database.transaction { SyncRecords(it).withdraw(novel(epub).id, setOf("/c/1")) { _, _ -> null } }
            }
            assertEquals(what, frozen, store.outbox.values.filter { it.batch != null })
            repeat(2) { guarded.sync(); b.sync() }
            val withFile = service.pushes.drop(sent).filter { push -> push.edits.any { it.edit == attachment } }
            assertEquals(what, if (changeFile) 0 else 1, withFile.size)
            assertTrue(what, withFile.all { it.edits.size == 1 })
            assertTrue(what, store.outbox.isEmpty())
            val now = service.record(novel(ordinary)) as SyncRecord.Novel
            assertEquals(what, now, store.records[novel(ordinary)])
            assertEquals(what, now, b.store.records[novel(ordinary)])
            assertEquals(what, true to 3L, now.inLibrary to now.membershipRevision)
        }
        checkChoice(1, changeFile = false, loseFile = false)
        checkChoice(3, changeFile = true, loseFile = false)
        checkChoice(5, changeFile = false, loseFile = true)
        checkChoice(7, changeFile = true, loseFile = true)
    }

    /** The service asks for a new sign-in token, and until it is there the book is moved to a hidden shelf. */
    @Test fun aFileWithdrawnWhileTheTokenIsRenewedDoesNotGoWithTheSecondRequest() = runBlocking {
        val common = """"features":{"sourceBookFiles":true},"serverTime":"2026-12-25T00:00:00Z""""
        val posts = ArrayList<String>()
        val once = ArrayList<Boolean>()
        var allowed = true
        val remote = HttpSyncRemote.withRefresh("https://sync.example.org", { forced ->
            if (forced) allowed = false
            "token"
        }, SyncTransport { request ->
            when (request.method) {
                "PUT" -> SyncHttpResponse(200, "{}")
                "POST" -> {
                    posts += checkNotNull(request.body)
                    once += request.once
                    SyncHttpResponse(if (posts.size == 1) 401 else 503, "{}")
                }
                else -> SyncHttpResponse(200, """{"changes":[],"cursor":"c1.1.0","upToDate":true,$common}""")
            }
        })
        val device = Device()
        val engine = SyncEngine(
            "owner", SyncDevice(SyncDevice.Platform.DESKTOP_LINUX, "1"), device.store, remote,
            SyncClock.wallOnly { START }, Random(7), sourceFileConsent = { edits -> SourceFileConsent(if (allowed) edits.mapTo(HashSet()) { it.novelId } else emptySet()) },
        )
        engine.sync()
        val file = checkNotNull(book(1).file)
        engine.queue(device.membership(1, true).copy(file = file, rating = Choice.Set(8)))
        assertTrue(runCatching { engine.sync() }.exceptionOrNull() is SyncRemoteException)
        assertEquals(listOf(true, false), posts.take(2).map { file.sha256 in it })
        // The HTTP client may repeat what says nothing of a file.
        assertEquals(listOf(true, false), once.take(2))
        assertTrue(posts.drop(1).none { file.sha256 in it })
        assertTrue(posts.drop(1).all { "Novel 1" in it })
        val waiting = device.store.outbox.values.single().edit as SyncEdit.PutNovel
        assertNull(waiting.file)
        assertEquals(Choice.Set(8), waiting.rating)
    }

    @Test fun theSameBytesWithAnotherNameAreNotAnEditionConflict() = runBlocking {
        service.features = SyncFeatures(sourceBookFiles = true)
        val a = Device()
        val b = Device()
        a.sync()
        b.sync()
        val first = a.membership(1, true).copy(file = book(1).file)
        b.queue(first.copy(file = first.file!!.copy(fileName = "Different.epub"), membership = null))
        a.clock.now += 1000
        a.queue(first)
        a.sync()
        assertTrue(b.sync().fileConflicts.isEmpty())
        assertEquals(first.file, (b.store.records.getValue(first.target) as SyncRecord.Novel).file)
        assertTrue(b.store.outbox.isEmpty())
    }

    @Test fun winningOnlyTheRatingStillReportsTheWinningEditionAndPullsIt() = runBlocking {
        service.features = SyncFeatures(sourceBookFiles = true, pushCursor = true)
        val a = Device()
        val b = Device()
        a.sync()
        b.sync()
        val first = a.membership(1, true).copy(file = book(1).file)
        val other = first.copy(membership = null, snapshot = null, rating = Choice.Set(6), file = book(2).file)
        b.queue(other)
        a.clock.now += 1000
        a.queue(first)
        a.sync()
        val report = b.sync()
        assertEquals(listOf(BookFileConflict(first.novelId, other.file!!, first.file)), report.fileConflicts)
        assertTrue(report.completedPull)
        val held = b.store.records.getValue(first.target) as SyncRecord.Novel
        assertEquals(6, held.rating)
        assertEquals(first.file, held.file)
        assertTrue(b.store.outbox.isEmpty())
    }

    @Test fun aFileTheServiceKeepsReachesAnotherDevice() = runBlocking {
        val a = Device()
        val b = Device()
        val book = book(1).copy(membership = Membership(true, 0), snapshot = NovelSnapshot("Book 1"))
        a.queue(book)
        assertEquals(emptyList<BookFileRefusal>(), a.sync().fileRefusals)
        b.sync()
        val record = b.store.records.getValue(book.target) as SyncRecord.Novel
        assertEquals(book.file, record.file)
        assertTrue(record.inLibrary)
        assertEquals(-1L, record.sourceId)
    }

    @Test fun aRefusedFileLeavesTheRestOfItsEditAndHoldsBackNothing() = runBlocking {
        val a = Device()
        a.sync()
        service.refuseFile = { "file_missing" }
        val book = book(1).copy(membership = Membership(true, 0), snapshot = NovelSnapshot("Book 1"))
        a.queue(book)
        a.queue(chapter(2, 1, true))
        a.queue(a.membership(3, true))
        val report = a.sync()
        assertEquals(listOf(BookFileRefusal(book.novelId, book.file!!, BookFileRefusal.Reason.FILE_MISSING, "file_missing")), report.fileRefusals)
        assertEquals(0, report.rejected)
        // The novel is in the library without its file, and the edits after it went too.
        val record = service.record(book.target) as SyncRecord.Novel
        assertTrue(record.inLibrary)
        assertNull(record.file)
        assertTrue(inLibrary(3))
        assertNotNull(service.record(RecordRef(RecordKind.CHAPTER_STATE, chapter(2, 1, true).chapterId)))
        assertTrue(a.store.outbox.isEmpty())
        assertEquals(service.live(), a.store.records)

        // A file by itself that the service refuses leaves the queue with nothing left to send.
        service.refuseFile = { "book_storage" }
        a.queue(book(1))
        val again = a.sync()
        assertEquals(BookFileRefusal.Reason.STORAGE_EXCEEDED, again.fileRefusals.single().reason)
        assertTrue(a.store.outbox.isEmpty())

        // Taken once there is room.
        service.refuseFile = { null }
        a.queue(book(1))
        assertTrue(a.sync().fileRefusals.isEmpty())
        assertEquals(book.file, (service.record(book.target) as SyncRecord.Novel).file)
    }

    @Test fun aFileThatRestatesAnotherSizeForItsHashIsRefusedAndTheRecordKept() = runBlocking {
        val a = Device()
        val book = book(1).copy(membership = Membership(true, 0))
        a.queue(book)
        a.sync()
        val restated = book(1).let { it.copy(file = it.file!!.copy(size = 7)) }
        a.queue(restated)
        a.queue(a.membership(2, true))
        val report = a.sync()
        assertEquals(BookFileRefusal.Reason.INVALID_FILE, report.fileRefusals.single().reason)
        assertEquals(book.file, (a.store.records.getValue(book.target) as SyncRecord.Novel).file)
        assertTrue(inLibrary(2))
        assertTrue(a.store.outbox.isEmpty())
    }

    @Test fun anEditReachesAnotherDevice() = runBlocking {
        val a = Device()
        val b = Device()
        a.queue(a.membership(1, true))
        assertEquals(SyncReport(pushed = 1, pulled = 1, fullResync = true, completedPull = true), a.sync())
        assertEquals(SyncReport(pulled = 1, fullResync = true, completedPull = true), b.sync())

        assertTrue((b.store.records.getValue(novel(1)) as SyncRecord.Novel).inLibrary)
        assertEquals(service.live(), a.store.records)
        assertEquals(service.live(), b.store.records)
        assertTrue(a.store.outbox.isEmpty())
        assertEquals("c1.1.1", b.state.cursor)
        assertFalse(b.state.fullResync)
        assertNotEquals(a.state.deviceId, b.state.deviceId)
        assertEquals(SyncReport(completedPull = true), b.sync())
    }

    @Test fun aFirstReadDatedByAClockThatRunsAheadIsBroughtDownToTheStamp() = runBlocking {
        val a = Device()
        a.clock.now = START + HOUR
        a.sync()
        val queued = a.queue(chapter(1, 1, true).copy(firstReadAt = a.clock.now))
        // The stamp is in the service's time, an hour behind this device's clock.
        assertEquals(Hlc(START, 0, a.state.deviceId), queued.hlc)
        assertEquals(START, (queued.edit as SyncEdit.PutChapterState).firstReadAt)
        // One just before its stamp is left as the device has it.
        val earlier = a.queue(chapter(1, 2, true).copy(firstReadAt = START - 1))
        assertEquals(START, earlier.hlc.wallMillis)
        assertEquals(START - 1, (earlier.edit as SyncEdit.PutChapterState).firstReadAt)

        assertEquals(2, a.sync().pushed)
        assertTrue(a.store.outbox.isEmpty())
        val chapter = SyncIds.chapterId(novel(1).id, "/c/1")
        assertEquals(START, (service.record(RecordRef(RecordKind.CHAPTER_STATE, chapter)) as SyncRecord.ChapterState).firstReadAt)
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
        assertEquals(SyncReport(pushed = 2, pulled = 2, fullResync = true, completedPull = true), a.sync())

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
        val store = newStore()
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

        assertEquals(SyncReport(pushed = 2, pulled = 1, completedPull = true), a.sync())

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
        // seen the removal either. The first also carries the newest title, so the
        // service reports that edit as applied although its membership lost.
        b.clock.now += 1000
        b.queue(b.membership(1, true).copy(snapshot = NovelSnapshot("Renamed")))
        b.queue(b.membership(1, true).copy(snapshot = null))
        val before = service.pushes.size
        assertEquals(SyncReport(pushed = 2, pulled = 1, completedPull = true), b.sync())

        assertEquals(listOf(1, 1), service.pushes.drop(before).map { it.edits.size })
        assertFalse(inLibrary(1))
        assertEquals("Renamed", (service.record(novel(1)) as SyncRecord.Novel).snapshot?.title)
        assertEquals(service.live(), b.store.records)
        a.sync()
        assertEquals(service.live(), a.store.records)
    }

    @Test fun aRefusedEditIsSetAsideAndTheRestGoOn() = runBlocking {
        val a = Device()
        val unknown = SyncEdit.PutCategory(SyncIds.newCategoryId(Random(1)), order = 3)
        a.queue(unknown)
        a.queue(a.membership(1, true))

        assertEquals(SyncReport(pushed = 2, pulled = 1, rejected = 1, fullResync = true, completedPull = true), a.sync())
        val kept = a.store.outbox.values.single()
        assertEquals(unknown, kept.edit)
        assertEquals(Rejection.CATEGORY_NAME_REQUIRED, kept.rejection)
        assertNull(kept.batch)
        assertTrue(inLibrary(1))

        // It is not sent again until asked.
        assertEquals(SyncReport(completedPull = true), a.sync())
        assertEquals(1, service.pushes.size)
        assertEquals(1, a.engine.retryRejected())
        assertEquals(SyncReport(pushed = 1, rejected = 1, completedPull = true), a.sync())
        assertEquals(2, service.pushes.size)
    }

    @Test fun aForgottenDeviceRegistersAgain() = runBlocking {
        val a = Device()
        a.sync()
        service.forgetDevices()
        a.queue(a.membership(1, true))
        assertEquals(SyncReport(pushed = 1, pulled = 1, completedPull = true), a.sync())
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
        val store = newStore()
        assertNull(store.transaction { queue(chapter(1, 1, true), START) })
        assertTrue(store.outbox.isEmpty())
        assertNull(store.state)
        // Nor does freeing refused edits set sync up.
        assertEquals(0, Device(store).engine.retryRejected())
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
        service.insertOther(RecordRef(RecordKind.SOURCE, "12"), stamp)
        assertEquals(SyncReport(pulled = 1, fullResync = true, completedPull = true), a.sync())
        assertTrue(a.store.records.isEmpty())
        assertEquals(stamp, a.state.floor)
        assertEquals("c1.1.1", a.state.cursor)
    }

    @Test fun aChaptersLabelIsOneValueOfItsOwn() = runBlocking {
        val a = Device()
        val b = Device()
        val bare = SyncEdit.PutChapterState(SyncIds.chapterId(novel(1).id, "/c/1"), novel(1).id, "/c/1")
        suspend fun Device.send(edit: SyncEdit): SyncRecord.ChapterState {
            // Each edit is the newest by then.
            server.now += 1_000; clock.now = server.now
            queue(edit); sync()
            return store.records.getValue(bare.target) as SyncRecord.ChapterState
        }
        fun SyncRecord.ChapterState.label() = chapterTitle to chapterNumber

        a.send(chapter(1, 1, true).copy(chapterTitle = "One", chapterNumber = 1.5))
        // Without a label the one it has stays, also when another device sends the edit.
        val unread = b.send(chapter(1, 1, false))
        assertFalse(unread.read)
        assertEquals("One" to 1.5, unread.label())
        // By itself it leaves the rest alone.
        val renamed = b.send(bare.copy(chapterTitle = "Two", chapterNumber = 2.0))
        assertEquals("Two" to 2.0, renamed.label())
        assertFalse(renamed.read)
        // Half of it clears the other half.
        assertEquals("Three" to null, a.send(bare.copy(chapterTitle = "Three")).label())
        assertEquals(null to 0.0, a.send(bare.copy(chapterNumber = 0.0)).label())

        // An older label loses, and what the service answers is what this device keeps.
        a.queue(bare.copy(chapterTitle = "Old", chapterNumber = 8.0))
        b.send(bare.copy(chapterTitle = "New", chapterNumber = 9.0))
        a.sync()
        b.sync()
        assertEquals("New" to 9.0, (a.store.records.getValue(bare.target) as SyncRecord.ChapterState).label())
        assertEquals(b.store.records, a.store.records)
    }

    @Test fun aNewerResumeTakesThePlaceOfAllOfTheOlderOne() = runBlocking {
        val a = Device()
        val b = Device()
        val first = SyncEdit.PutResume(novel(1).id, SyncIds.chapterId(novel(1).id, "/c/9"), "p3", "Nine", 9.0)
        val offline = first.copy(chapterId = "older", chapterTitle = "Older")
        b.queue(offline)
        server.now += 1_000; a.clock.now = server.now
        a.queue(first); a.sync()
        b.sync()
        val ref = first.target
        assertEquals(RecordRef(RecordKind.RESUME, novel(1).id), ref)
        val kept = b.store.records.getValue(ref) as SyncRecord.Resume
        assertEquals(listOf(first.chapterId, "p3", "Nine", 9.0), listOf(kept.chapterId, kept.anchor, kept.chapterTitle, kept.chapterNumber))

        // Back to an earlier chapter, of which nothing more is known: the label was of the other one.
        server.now += 1_000; b.clock.now = server.now
        b.queue(SyncEdit.PutResume(novel(1).id, "earlier")); b.sync(); a.sync()
        val newer = a.store.records.getValue(ref) as SyncRecord.Resume
        assertEquals(listOf("earlier", null, null, null), listOf(newer.chapterId, newer.anchor, newer.chapterTitle, newer.chapterNumber))
        assertEquals(service.live(), a.store.records)
        assertEquals(service.live(), b.store.records)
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
        assertEquals(SyncReport(pushed = 2, pulled = 2, fullResync = true, completedPull = true), a.sync())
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
        assertEquals(SyncReport(pushed = 1, pulled = 1, completedPull = true), a.sync())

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

        assertEquals(SyncReport(pushed = 1, rejected = 1, completedPull = true), a.sync())
        assertEquals(3, service.pushes.size)
        val kept = a.store.outbox.values.single()
        assertEquals(Rejection.CLOCK_AHEAD, kept.rejection)
        assertNull(kept.batch)
    }

    @Test fun editsThatNoLongerMatchTheirTokenGoAsANewPush() = runBlocking {
        val a = Device()
        a.queue(a.membership(1, true))
        service.failPushes += RemoteFailure.TOKEN_MISMATCH
        assertEquals(SyncReport(pushed = 1, pulled = 1, fullResync = true, completedPull = true), a.sync())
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

    @Test fun editsTheServiceCannotReadAreFoundAndSetAside() = runBlocking {
        val a = Device()
        repeat(5) { a.queue(chapter(1, it, true)) }
        // One in the middle and the last two: the search ends on edits it cannot read.
        val bad = listOf(1, 3, 4).map { chapter(1, it, true) }
        service.unreadable = { it in bad }

        assertEquals(SyncReport(pushed = 5, pulled = 2, rejected = 3, fullResync = true, completedPull = true), a.sync())
        // The push of five is refused whole, then each edit goes alone.
        assertEquals(listOf(5, 1, 1, 1, 1, 1), service.pushes.map { it.edits.size })
        assertEquals(bad, a.store.outbox.values.map { it.edit })
        assertTrue(a.store.outbox.values.all { it.rejection == Rejection.INVALID && it.batch == null })
        assertEquals(2, a.store.records.size)
    }

    @Test fun editsTheServiceNamesAreSetAsideAtOnce() = runBlocking {
        val a = Device()
        repeat(5) { a.queue(chapter(1, it, true)) }
        val bad = listOf(1, 3, 4).map { chapter(1, it, true) }
        service.unreadable = { it in bad }
        service.nameTheUnreadable()

        assertEquals(SyncReport(pushed = 5, pulled = 2, rejected = 3, fullResync = true, completedPull = true), a.sync())
        // The push of five is refused with its three edits named, and the other two go as a new push.
        assertEquals(listOf(5, 2), service.pushes.map { it.edits.size })
        assertNotEquals(service.pushes[0].token, service.pushes[1].token)
        assertEquals(bad, a.store.outbox.values.map { it.edit })
        assertTrue(a.store.outbox.values.all { it.rejection == Rejection.INVALID && it.batch == null })
        assertEquals(2, a.store.records.size)

        // Set aside, they wait for a retry like any refused edit.
        assertEquals(SyncReport(completedPull = true), a.sync())
        service.unreadable = { false }
        assertEquals(3, a.engine.retryRejected())
        assertEquals(SyncReport(pushed = 3, pulled = 3, completedPull = true), a.sync())
    }

    @Test fun namedEditsDoNotStopASyncHoweverManyThereAre() = runBlocking {
        val a = Device()
        // More unreadable edits in a row than a search would try, then one the service reads.
        repeat(45) { a.queue(chapter(1, it, true)) }
        a.queue(a.membership(1, true))
        service.unreadable = { it is SyncEdit.PutChapterState }
        service.nameTheUnreadable()

        assertEquals(SyncReport(pushed = 46, pulled = 1, rejected = 45, fullResync = true, completedPull = true), a.sync())
        assertEquals(listOf(40, 6, 1), service.pushes.map { it.edits.size })
        assertEquals(45, a.store.outbox.size)
        assertTrue(a.store.outbox.values.all { it.rejection == Rejection.INVALID })
        assertTrue(inLibrary(1))
    }

    @Test fun aNameThatIsNotInThePushNamesNothing() = runBlocking {
        val a = Device()
        val bad = chapter(1, 0, true)
        a.queue(bad)
        a.queue(chapter(1, 1, true))
        service.unreadable = { it == bad }
        service.named = { listOf(-1, 2, 40) }

        // As for a push refused with no names: each edit goes alone.
        assertEquals(SyncReport(pushed = 2, pulled = 1, rejected = 1, fullResync = true, completedPull = true), a.sync())
        assertEquals(listOf(2, 1, 1), service.pushes.map { it.edits.size })
        assertEquals(listOf(bad), a.store.outbox.values.map { it.edit })
    }

    @Test fun editsNamedDuringASearchAreSetAsideAndTheRestStillGoAlone() = runBlocking {
        val a = Device()
        val bad = listOf(0, 1).map { chapter(1, it, true) }
        bad.forEach { a.queue(it) }
        a.queue(chapter(1, 2, true))
        service.unreadable = { it in bad }
        // The first refusal names nothing. Each one after it names its edit.
        service.beforePush = { if (service.pushes.isNotEmpty()) service.nameTheUnreadable() }

        assertEquals(SyncReport(pushed = 3, pulled = 1, rejected = 2, fullResync = true, completedPull = true), a.sync())
        // Three refused whole, then two refused alone and named, then the one the service reads.
        assertEquals(listOf(3, 1, 1, 1), service.pushes.map { it.edits.size })
        assertEquals(bad, a.store.outbox.values.map { it.edit })
        assertTrue(a.store.outbox.values.all { it.rejection == Rejection.INVALID && it.batch == null })
    }

    @Test fun aNameShowsThatTheServiceReads() = runBlocking {
        val a = Device()
        val first = chapter(1, 0, true)
        val second = chapter(1, 1, true)
        a.queue(first)
        a.queue(second)
        service.unreadable = { true }
        // The service names an edit only when the second goes alone.
        service.named = { edits -> if (edits.size == 1 && edits[0].edit == second) listOf(0) else emptyList() }

        // A service that names an edit has read the push. So the first, refused alone with no name, is at fault too.
        assertEquals(SyncReport(pushed = 2, rejected = 2, fullResync = true, completedPull = true), a.sync())
        assertEquals(listOf(2, 1, 1), service.pushes.map { it.edits.size })
        assertEquals(listOf(first, second), a.store.outbox.values.map { it.edit })
        assertTrue(a.store.outbox.values.all { it.rejection == Rejection.INVALID && it.batch == null })
    }

    @Test fun aNamedEditAloneIsSetAsideWithNothingToCompareItWith() = runBlocking {
        val a = Device()
        val bad = chapter(1, 0, true)
        a.queue(bad)
        service.unreadable = { it == bad }
        service.nameTheUnreadable()

        // The service said the fault is in the edit, so the sync does not fail.
        assertEquals(SyncReport(pushed = 1, rejected = 1, fullResync = true, completedPull = true), a.sync())
        assertEquals(Rejection.INVALID, a.store.outbox.values.single().rejection)
    }

    @Test fun aNamedChoiceIsDroppedWhenALaterOneIsTaken() = runBlocking {
        val a = Device()
        val removal = a.membership(1, false)
        a.queue(removal)
        a.queue(a.membership(1, true))
        service.unreadable = { it == removal }
        service.nameTheUnreadable()

        assertEquals(SyncReport(pushed = 2, pulled = 1, rejected = 1, fullResync = true, completedPull = true), a.sync())
        assertEquals(listOf(1, 1), service.pushes.map { it.edits.size })
        assertTrue(inLibrary(1))
        // The removal stays set aside without its choice: sent again, it could undo the later one.
        assertEquals(listOf(removal.copy(membership = null)), a.store.outbox.values.map { it.edit })
        service.unreadable = { false }
        assertEquals(1, a.engine.retryRejected())
        a.sync()
        assertTrue(inLibrary(1))
    }

    @Test fun aServiceThatReadsNoEditSetsNothingAside() = runBlocking {
        val a = Device()
        val b = Device()
        b.queue(b.membership(9, true)); b.sync()
        repeat(60) { a.queue(chapter(1, it, true)) }
        service.unreadable = { it is SyncEdit.PutChapterState }
        val before = service.pushes.size
        repeat(2) {
            try { a.sync(); fail("The failure was hidden") }
            catch (failure: SyncRemoteException) { assertEquals(RemoteFailure.INVALID, failure.failure) }
            // The fault is not in the edits: all are still queued to go, in order.
            assertEquals(60, a.store.outbox.size)
            assertTrue(a.store.outbox.values.all { it.rejection == null && it.batch == null })
        }
        // A push of forty, then each of its edits alone, twice over.
        assertEquals(82, service.pushes.size - before)
        // A refusal is an answer, so the pull still ran.
        assertTrue(novel(9) in a.store.records)

        service.unreadable = { false }
        assertEquals(60, a.sync().pushed)
        assertTrue(a.store.outbox.isEmpty())
    }

    @Test fun aFailureWhileLookingForAnUnreadableEditSetsNothingAside() = runBlocking {
        val a = Device()
        repeat(3) { a.queue(chapter(1, it, true)) }
        val bad = chapter(1, 0, true)
        service.unreadable = { it == bad }
        // The push of three is refused, the first edit is refused alone, then the network fails.
        service.failPush = 3
        try { a.sync(); fail("The failure was hidden") }
        catch (failure: SyncRemoteException) { assertEquals(RemoteFailure.UNAVAILABLE, failure.failure) }
        assertTrue(a.store.outbox.values.all { it.rejection == null })

        assertEquals(SyncReport(pushed = 3, pulled = 2, rejected = 1, fullResync = true, completedPull = true), a.sync())
        assertEquals(bad, a.store.outbox.values.single().edit)
    }

    @Test fun aSearchThatStopsPartWayKeepsWhatTheServiceTook() = runBlocking {
        val a = Device()
        repeat(3) { a.queue(chapter(1, it, true)) }
        val bad = chapter(1, 0, true)
        service.unreadable = { it == bad }
        // Refused whole, the first refused alone, the second read, then the network fails.
        service.failPush = 4
        try { a.sync(); fail("The failure was hidden") }
        catch (failure: SyncRemoteException) { assertEquals(RemoteFailure.UNAVAILABLE, failure.failure) }
        // The edit the service took is stored and gone from the queue. No edit is set aside.
        assertEquals(listOf(bad, chapter(1, 2, true)), a.store.outbox.values.map { it.edit })
        assertTrue(a.store.outbox.values.all { it.rejection == null })
        assertEquals(1, a.store.records.size)

        // The next sync finds the same edit and finishes.
        assertEquals(SyncReport(pushed = 2, pulled = 2, rejected = 1, fullResync = true, completedPull = true), a.sync())
        assertEquals(bad, a.store.outbox.values.single().edit)
        assertEquals(Rejection.INVALID, a.store.outbox.values.single().rejection)
        assertEquals(2, a.store.records.size)
    }

    /** Queues [bad] with an edit the service can read, so the sync sets [bad] aside as unreadable. */
    private suspend fun Device.setAside(bad: SyncEdit) {
        service.unreadable = { it == bad }
        queue(bad)
        queue(chapter(8, 0, true))
        assertEquals(1, sync().rejected)
    }

    @Test fun aPushWaitingForItsAnswerGoesWholeDuringASearch() = runBlocking {
        val a = Device()
        val bad = chapter(1, 0, true)
        a.setAside(bad)
        // A push of two loses its answer. Then the refused edit, queued before it, is freed.
        a.queue(chapter(1, 1, true))
        a.queue(chapter(1, 2, true))
        service.loseNextPushAnswer = true
        try { a.sync(); fail("The failure was hidden") }
        catch (failure: SyncRemoteException) { assertEquals(RemoteFailure.UNAVAILABLE, failure.failure) }
        val lost = service.pushes.last()
        assertEquals(1, a.engine.retryRejected())
        val before = service.pushes.size

        // The freed edit is refused alone. The waiting push goes as it first went, and
        // its answer shows the service can read.
        assertEquals(SyncReport(pushed = 3, pulled = 2, rejected = 1, completedPull = true), a.sync())
        assertEquals(listOf(listOf(bad), lost.edits.map { it.edit }), service.pushes.drop(before).map { p -> p.edits.map { it.edit } })
        assertEquals(lost.token, service.pushes.last().token)
        assertEquals(bad, a.store.outbox.values.single().edit)
        assertEquals(Rejection.INVALID, a.store.outbox.values.single().rejection)
    }

    @Test fun aWaitingPushRefusedDuringASearchIsTakenApartToo() = runBlocking {
        val a = Device()
        val bad = chapter(1, 0, true)
        a.setAside(bad)
        // A push of two never arrives; the service cannot read its second edit.
        val worse = chapter(1, 2, true)
        a.queue(chapter(1, 1, true))
        a.queue(worse)
        service.failPush = service.pushes.size + 1
        try { a.sync(); fail("The failure was hidden") }
        catch (failure: SyncRemoteException) { assertEquals(RemoteFailure.UNAVAILABLE, failure.failure) }
        service.unreadable = { it == bad || it == worse }
        assertEquals(1, a.engine.retryRejected())
        val before = service.pushes.size

        // The freed edit alone, the waiting push whole, then its two edits alone.
        assertEquals(SyncReport(pushed = 3, pulled = 1, rejected = 2, completedPull = true), a.sync())
        assertEquals(listOf(1, 2, 1, 1), service.pushes.drop(before).map { it.edits.size })
        assertEquals(listOf(bad, worse), a.store.outbox.values.map { it.edit })
        assertTrue(a.store.outbox.values.all { it.rejection == Rejection.INVALID })
    }

    @Test fun aSearchStopsAtFortyEditsAlsoInsideARefusedWaitingPush() = runBlocking {
        val a = Device()
        val bad = chapter(1, 0, true)
        a.setAside(bad)
        // A push of forty never arrives. Then the service reads nothing.
        repeat(40) { a.queue(chapter(2, it, true)) }
        service.failPush = service.pushes.size + 1
        try { a.sync(); fail("The failure was hidden") }
        catch (failure: SyncRemoteException) { assertEquals(RemoteFailure.UNAVAILABLE, failure.failure) }
        service.unreadable = { true }
        assertEquals(1, a.engine.retryRejected())
        val before = service.pushes.size

        try { a.sync(); fail("The failure was hidden") }
        catch (failure: SyncRemoteException) { assertEquals(RemoteFailure.INVALID, failure.failure) }
        // The freed edit alone, the waiting push whole, then 39 of its edits: forty alone in all.
        assertEquals(listOf(1, 40) + List(39) { 1 }, service.pushes.drop(before).map { it.edits.size })
        assertEquals(41, a.store.outbox.size)
        assertTrue(a.store.outbox.values.all { it.rejection == null && it.batch == null })
    }

    @Test fun aLoneUnreadableEditStopsNeitherThePullNorLaterEdits() = runBlocking {
        val a = Device()
        val b = Device()
        b.queue(b.membership(9, true)); b.sync()
        val bad = chapter(1, 0, true)
        service.unreadable = { it == bad }
        a.queue(bad)
        // With nothing to compare it with, the edit is not set aside. The pull still runs.
        try { a.sync(); fail("The failure was hidden") }
        catch (failure: SyncRemoteException) { assertEquals(RemoteFailure.INVALID, failure.failure) }
        assertNull(a.store.outbox.values.single().rejection)
        assertTrue(novel(9) in a.store.records)

        // The service reads the next edit, which shows the fault is in the first.
        a.queue(chapter(1, 1, true))
        assertEquals(SyncReport(pushed = 2, pulled = 1, rejected = 1, completedPull = true), a.sync())
        assertEquals(Rejection.INVALID, a.store.outbox.values.single().rejection)
    }

    @Test fun theSearchForUnreadableEditsGoesPastAShortPush() = runBlocking {
        val a = Device()
        // Two unreadable edits, then a second choice for the same novel. A push holds
        // one choice per novel, so the refused push is only the first two.
        val first = chapter(1, 0, true)
        val removal = a.membership(1, false)
        service.unreadable = { it == first || it == removal }
        a.queue(first)
        a.queue(removal)
        a.queue(a.membership(1, true))

        assertEquals(SyncReport(pushed = 3, pulled = 1, rejected = 2, fullResync = true, completedPull = true), a.sync())
        assertEquals(listOf(2, 1, 1, 1), service.pushes.map { it.edits.size })
        assertTrue(inLibrary(1))
        // Both are set aside. The removal's choice is dropped: a later one was taken.
        val kept = a.store.outbox.values.toList()
        assertEquals(listOf(first, removal.copy(membership = null)), kept.map { it.edit })
        assertTrue(kept.all { it.rejection == Rejection.INVALID })

        service.unreadable = { false }
        assertEquals(2, a.engine.retryRejected())
        a.sync()
        assertTrue(inLibrary(1))
    }

    @Test fun anEditMadeBeforeTheFirstAnswerIsDatedByTheService() = runBlocking {
        val a = Device()
        // The device has never heard from the service, and its clock is an hour ahead.
        a.clock.now += HOUR
        val queued = a.queue(chapter(1, 1, true))
        assertNull(queued.notBefore)

        assertEquals(SyncReport(pushed = 1, pulled = 1, fullResync = true, completedPull = true), a.sync())
        assertEquals(Hlc(START, 1, a.state.deviceId), service.pushes.last().edits.single().hlc)
        assertTrue(a.store.outbox.isEmpty())
    }

    @Test fun aFullPullThatExpiresAgainStopsAndStartsOverNextTime() = runBlocking {
        val a = Device()
        val store = newStore()
        val first = SyncIds.newCategoryId(Random(1))
        val second = SyncIds.newCategoryId(Random(2))
        a.queue(SyncEdit.PutCategory(first, name = "Fantasy"))
        repeat(3) { a.queue(a.membership(it, true)) }
        a.sync(); Device(store).sync()
        a.queue(SyncEdit.DeleteCategory(first))
        a.sync()
        service.prune()

        // The old cursor is refused and a full pull starts. Before its second page,
        // another deletion is made and dropped, so that page's cursor is refused too.
        service.pageSize = 2
        val start = service.pulls
        service.beforePull = {
            if (service.pulls == start + 2) {
                service.beforePull = null
                a.queue(SyncEdit.PutCategory(second, name = "Short-lived"))
                a.queue(SyncEdit.DeleteCategory(second))
                a.sync()
                service.prune()
            }
        }
        try { Device(store).sync(); fail("The failure was hidden") }
        catch (failure: SyncRemoteException) { assertEquals(RemoteFailure.CURSOR_EXPIRED, failure.failure) }
        val stopped = checkNotNull(store.state)
        assertTrue(stopped.fullResync)
        assertEquals(2L, stopped.generation)

        assertTrue(Device(store).sync().fullResync)
        assertEquals(service.live(), store.records)
        assertEquals(3L, checkNotNull(store.state).generation)
    }

    @Test fun anAnsweredChoiceRetiresAnEarlierRefusedOne() = runBlocking {
        val a = Device()
        // The service cannot read two removals. It reads the edit sent with them.
        val removal = a.membership(1, false)
        service.unreadable = { it is SyncEdit.PutNovel && it.membership?.inLibrary == false }
        a.queue(removal)
        a.queue(SyncEdit.PutNovel(novel(2).id, SOURCE, "/n/2", Membership(false, 0)))
        a.queue(chapter(3, 1, true))
        a.sync()
        assertEquals(2, a.store.outbox.values.count { it.rejection == Rejection.INVALID })
        assertEquals(2, a.store.outbox.size)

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

    @Test fun accountNotProvisionedAndAccountDeletingHaltSyncWithoutSettingEditsAside() = runBlocking {
        for (accountFailure in listOf(RemoteFailure.ACCOUNT_NOT_PROVISIONED, RemoteFailure.ACCOUNT_DELETING, RemoteFailure.ACCOUNT_UNAVAILABLE)) {
            val a = Device()
            a.queue(a.membership(1, true))
            service.failPushes += accountFailure
            try {
                a.sync()
                fail("Expected $accountFailure")
            } catch (thrown: SyncRemoteException) {
                assertEquals(accountFailure, thrown.failure)
            }
            val queued = a.store.outbox.values.single()
            assertNull("$accountFailure must not set edits aside", queued.rejection)
        }
    }

    private class DualClock(
        var wall: Long,
        var mono: Long?,
        var gen: Long? = 1L,
    ) : SyncClock {
        override fun wallMillis(): Long = wall
        override fun monotonicMillis(): Long? = mono
        override fun generation(): Long? = gen
    }

    @Test fun dualClockAnchorUsesMaxOfWallAndMonotonicAndInvalidatesAcrossRebootOrRestart() = runBlocking {
        val store = newStore()
        val clock = DualClock(wall = START, mono = 10_000L, gen = 1L)
        val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, service.remote, clock, Random(101))

        // Initial sync establishes (S = START, W = START, M = 10_000, gen = 1).
        engine.sync()
        assertEquals(MonotonicAnchor(START, START, 10_000L, 1L), engine.monotonicAnchor)

        // Rule 1: Wall clock jumps backward by 1 hour while monotonic advances 5 seconds.
        // Dual-clock anchor uses max(S + (wall - W), S + (mono - M)) = START + 5_000.
        clock.wall = START - HOUR
        clock.mono = 15_000L
        val afterWallBack = engine.queue(chapter(1, 1, true))
        assertEquals(START + 5_000L, afterWallBack.hlc.wallMillis)

        // Wall clock jumps forward by 20 seconds while monotonic only advances 10 seconds -> wall estimate wins.
        clock.wall = START + 20_000L
        clock.mono = 20_000L
        val afterWallForward = engine.queue(chapter(1, 2, true))
        assertEquals(START + 20_000L, afterWallForward.hlc.wallMillis)

        // Rule 2a: Reboot (BOOT_COUNT generation increments) invalidates M -> falls back to S + (wallNow - W).
        // Set wall = START + 30_000 and stale/high mono = 999_999 with new gen = 2.
        clock.gen = 2L
        clock.wall = START + 30_000L
        clock.mono = 999_999L
        val afterReboot = engine.queue(chapter(1, 3, true))
        assertEquals(START + 30_000L, afterReboot.hlc.wallMillis)

        // Next server response establishes a fresh anchor with gen = 2 and mono = 999_999.
        server.now = START + 30_000L
        engine.sync()
        assertEquals(MonotonicAnchor(START + 30_000L, START + 30_000L, 999_999L, 2L), engine.monotonicAnchor)
        clock.wall = START // wall jumps back again
        clock.mono = 1_003_999L // +4_000 ms since fresh anchor (999_999 + 4_000)
        val afterFreshAnchor = engine.queue(chapter(1, 4, true))
        assertEquals(START + 34_000L, afterFreshAnchor.hlc.wallMillis)

        // Rule 2b: Process / JVM restart (new SyncEngine over same store has anchor = null).
        // Uses S + (wallNow - W) = (START + 30_000) + ((START + 40_000) - (START + 30_000)) = START + 40_000.
        val restartedClock = DualClock(wall = START + 40_000L, mono = 500_000_000L, gen = 2L)
        val restarted = SyncEngine("owner", SyncDevice(SyncDevice.Platform.DESKTOP_LINUX, "1.0"), store, service.remote, restartedClock, Random(102))
        assertNull(restarted.monotonicAnchor)
        val afterRestart = restarted.queue(chapter(1, 5, true))
        assertEquals(START + 40_000L, afterRestart.hlc.wallMillis)

        // Rule 2c: Monotonic reading moving backwards under the same generation falls back to wall estimate.
        val stateAt = checkNotNull(store.state)
        val monoAnchor = MonotonicAnchor(stateAt.serverTime!!, stateAt.wallAtServerTime!!, 10_000L, 2L)
        val expectedWallOnly = stateAt.serverTime!! + ((START + 50_000L) - stateAt.wallAtServerTime!!)
        assertEquals(expectedWallOnly, stateAt.time(START + 50_000L, monotonicNow = 5_000L, generation = 2L, anchor = monoAnchor))
    }

    @Test fun floorRisesOnlyFromAcceptedStampsAndNeverFromLocalQueuedOrRejectedEdits() = runBlocking {
        val a = Device()
        val b = Device()
        a.sync()
        assertNull(a.state.floor)

        // Rule 3: Local unaccepted queued edits (even far ahead) never raise floor.
        a.clock.now = START + HOUR
        a.queue(chapter(1, 1, true))
        assertNull("Unaccepted queued edit must not raise floor", a.state.floor)

        // A rejected edit (CATEGORY_NAME_REQUIRED) never raises floor either.
        a.clock.now = START
        val badCategory = SyncEdit.PutCategory(SyncIds.newCategoryId(Random(99)), order = 1)
        val c = Device()
        c.clock.now = START + 50_000
        c.queue(badCategory)
        c.sync()
        assertEquals(Rejection.CATEGORY_NAME_REQUIRED, c.store.outbox.values.single().rejection)
        assertNull("Rejected edit must not raise floor", c.state.floor)

        // Accepted push outcomes (APPLIED, SUPERSEDED, ALREADY_APPLIED) each raise floor BEFORE pull runs.
        b.clock.now = START + 10_000
        val bApplied = b.queue(chapter(2, 1, true))
        service.failPull = service.pulls + 1
        try { b.sync(); fail("Expected pull failure") } catch (e: SyncRemoteException) { assertEquals(RemoteFailure.UNAVAILABLE, e.failure) }
        assertEquals("APPLIED push outcome raises floor before pull", bApplied.hlc, b.state.floor)

        // Push a superseded edit from a fresh device whose clock is behind b's accepted stamp.
        val d = Device()
        d.clock.now = START
        d.queue(chapter(2, 1, false))
        service.failPull = service.pulls + 1
        try { d.sync(); fail("Expected pull failure") } catch (e: SyncRemoteException) { assertEquals(RemoteFailure.UNAVAILABLE, e.failure) }
        assertEquals("SUPERSEDED push outcome raises floor to server-accepted record stamp before pull", bApplied.hlc, d.state.floor)

        // Push an already-applied edit from another device.
        val e = Device()
        e.clock.now = START
        e.queue(chapter(2, 1, true))
        service.failPull = service.pulls + 1
        try { e.sync(); fail("Expected pull failure") } catch (err: SyncRemoteException) { assertEquals(RemoteFailure.UNAVAILABLE, err.failure) }
        assertEquals("ALREADY_APPLIED push outcome raises floor to server-accepted record stamp before pull", bApplied.hlc, e.state.floor)

        // ListChanges (pull-only, zero pushes) also raises floor.
        service.failPull = null
        val f = Device()
        assertEquals(SyncReport(pulled = 1, fullResync = true, completedPull = true), f.sync())
        assertEquals("ListChanges raises floor", bApplied.hlc, f.state.floor)
    }

    @Test fun notBeforeIsImmutableAndClockAheadRestampsEntireOutboxWithoutCurrentAnchor() = runBlocking {
        val a = Device()
        val b = Device()

        // Establish initial serverTime = START and floor = bStamp (START + 5_000).
        b.clock.now = START + 5_000
        val bEdit = b.queue(chapter(9, 1, true))
        b.sync()
        a.sync()
        assertEquals(START, a.state.serverTime)
        assertEquals(bEdit.hlc, a.state.floor)

        // Clock jumps +1 hour. Queue 45 edits (> MAX_BATCH = 40) so 40 go in batch 1 and 5 sit behind it.
        a.clock.now = START + HOUR
        repeat(45) { i -> a.queue(chapter(1, i, true)) }
        val expectedNotBefore = bEdit.hlc // max(START, floor = START+5_000)
        assertTrue(a.store.outbox.values.all { it.notBefore == expectedNotBefore })

        // Server time advances by 10 minutes before push; restamping MUST use notBefore, NOT current anchor!
        server.now = START + 10 * 60 * 1000
        val beforePushes = service.pushes.size
        val report = a.sync()
        assertEquals(45, report.pushed)
        assertTrue(a.store.outbox.isEmpty())

        // Batch 1 (40 edits) was rejected with clock_ahead; then ALL 45 edits were restamped in outbox order
        // starting from max(accepted=null, notBefore=bEdit.hlc) + 1 counter (wallMillis = START + 5_000, NOT START + 10 min!).
        val aPushes = service.pushes.drop(beforePushes)
        assertEquals(3, aPushes.size) // initial 40 (rejected clock_ahead), retry 40, retry 5
        val retryBatch1 = aPushes[1].edits
        val retryBatch2 = aPushes[2].edits
        assertEquals(40, retryBatch1.size)
        assertEquals(5, retryBatch2.size)
        val allRestamped = retryBatch1 + retryBatch2
        assertEquals(45, allRestamped.size)
        for (i in allRestamped.indices) {
            val expected = Hlc(bEdit.hlc.wallMillis, bEdit.hlc.counter + 1 + i, a.state.deviceId)
            assertEquals("Edit $i must restamp from immutable notBefore in outbox order", expected, allRestamped[i].hlc)
        }
    }

    @Test fun chunkedSeedingAndClearResetWorkEndToEnd() = runBlocking {
        val a = Device()
        val edits = List(95) { i -> chapter(5, i, true) }
        assertEquals(95, a.engine.queueChunked(edits, chunkSize = 25))
        assertEquals(95, a.store.outbox.size)
        assertEquals(SyncReport(pushed = 95, pulled = 95, fullResync = true, completedPull = true), a.sync())
        assertEquals(95, a.store.records.size)

        a.store.clear()
        assertNull(a.store.state)
        assertTrue(a.store.outbox.isEmpty())
        assertTrue(a.store.records.isEmpty())

        // queueChunked / seedInChunks return 0 and do not invoke nextChunk when sync is not set up.
        var invoked = false
        assertEquals(0, a.store.seedInChunks(chunkSize = 10) { invoked = true; SeedChunk(listOf(chapter(5, 0, true)), false) })
        assertFalse(invoked)
        assertEquals(0, a.store.queueChunked(listOf(chapter(5, 0, true)), chunkSize = 10))
        assertTrue(a.store.outbox.isEmpty())
    }

    @Test fun clockAheadRestampsExplicitlyRejectedEditAndUsesMinimumServerTimeAcrossBatch() = runBlocking {
        // 1. An edit explicitly rejected with CLOCK_AHEAD is restamped even if its wallMillis <= serverTime + MAX_AHEAD_MILLIS.
        val store1 = newStore()
        val clock1 = Clock(START)
        val pushed1 = ArrayList<Pair<String, List<StampedEdit>>>()
        val remote1 = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse {
                pushed1 += clientToken to edits
                return if (pushed1.size == 1) {
                    PushResponse(listOf(EditResult.Rejected(Rejection.CLOCK_AHEAD, serverTime = START)), serverTime = START)
                } else {
                    val e = edits.single()
                    val rec = SyncRecord.ChapterState(e.edit.target.id, novel(1).id, "/c/1", true, seq = 1, hlc = e.hlc)
                    PushResponse(listOf(EditResult.Accepted(EditResult.Outcome.APPLIED, rec)), serverTime = START)
                }
            }
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int) =
                PullResponse(emptyList(), "c1.1.1", upToDate = true, serverTime = START)
        }
        val engine1 = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store1, remote1, { clock1.now }, Random(201))
        engine1.sync()
        // Stamp at START + 60s (inside START + 2 min), yet server rejects with CLOCK_AHEAD.
        clock1.now = START + 60_000L
        engine1.queue(chapter(1, 1, true))
        assertEquals(1, engine1.sync().pushed)
        assertEquals(2, pushed1.size)
        assertNotEquals(pushed1[0].first, pushed1[1].first)
        assertEquals(Hlc(START, 1, checkNotNull(store1.state).deviceId), pushed1[1].second.single().hlc)

        // 2. When two CLOCK_AHEAD rejections carry different per-result serverTimes, the minimum bounds outbox restamping.
        val store2 = newStore()
        val clock2 = Clock(START)
        val pushed2 = ArrayList<List<StampedEdit>>()
        val remote2 = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse {
                pushed2 += edits
                return if (pushed2.size == 1) {
                    // Two rejections with different serverTimes: first = START, second = START + 10 min.
                    // The minimum (START) gives limit = START + 2 min, so edit 3 (behind batch at START + 3 min) is restamped too.
                    PushResponse(
                        edits.mapIndexed { idx, _ ->
                            EditResult.Rejected(Rejection.CLOCK_AHEAD, serverTime = if (idx == 0) START else START + 10 * 60_000L)
                        },
                        serverTime = START + 10 * 60_000L,
                    )
                } else {
                    PushResponse(
                        edits.mapIndexed { idx, e ->
                            val rec = SyncRecord.ChapterState(e.edit.target.id, novel(1).id, "/c/$idx", true, seq = idx + 1L, hlc = e.hlc)
                            EditResult.Accepted(EditResult.Outcome.APPLIED, rec)
                        },
                        serverTime = START + 10 * 60_000L,
                    )
                }
            }
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int) =
                PullResponse(emptyList(), "c1.1.41", upToDate = true, serverTime = START)
        }
        val engine2 = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store2, remote2, { clock2.now }, Random(202))
        engine2.sync()
        // Queue 41 edits at START + 3 min (> START + 2 min, but < START + 12 min).
        // Batch 1 has 40 edits; edit 41 sits behind the batch and must ALSO be restamped because min serverTime = START.
        clock2.now = START + 3 * 60_000L
        repeat(41) { i -> engine2.queue(chapter(1, i, true)) }
        assertEquals(41, engine2.sync().pushed)
        assertEquals(3, pushed2.size) // initial 40 rejected, retry 40, retry 1 (41st edit)
        val dev2 = checkNotNull(store2.state).deviceId
        assertEquals(Hlc(START, 41, dev2), pushed2[2].single().hlc)
    }

    private companion object {
        const val HOUR = 60 * 60 * 1000L
        const val SOURCE = 17L
        const val START = 1_800_000_000_000L
    }
}
