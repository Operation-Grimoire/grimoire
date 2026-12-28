package io.grimoire.reading.sync

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * The engine, the SQL store and [HttpSyncRemote] against the sync service itself:
 * every device here is a store of its own, and they share one account.
 *
 * Skipped where `GRIMOIRE_SYNC_SERVICE` does not name the service's local build.
 * The service's own repository runs these with each of its changes.
 */
class SyncServiceTest {
    private var started: LocalSyncService? = null
    private val service get() = checkNotNull(started)

    @Before fun start() {
        assumeTrue("GRIMOIRE_SYNC_SERVICE names no sync service", LocalSyncService.binary != null)
        started = LocalSyncService.start()
    }

    @After fun stop() {
        started?.close()
    }

    private inner class Device(token: String = service.token, val store: SqliteSyncStore = SqliteSyncStore()) {
        val wire = UrlTransport()

        /** How far this device's clock runs ahead. */
        var ahead = 0L
        val engine = SyncEngine(
            "owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0", "Test device"), store,
            HttpSyncRemote(service.endpoint, { token }, wire), { System.currentTimeMillis() + ahead },
        )

        suspend fun sync() = engine.sync()
        suspend fun queue(vararg edits: SyncEdit) = edits.forEach { engine.queue(it) }

        val records get() = store.records
        val state get() = checkNotNull(store.state)
        val pushes get() = wire.requests.filter { it.url.endsWith("/v1/sync/push") }

        /** A library choice based on the revision this device last stored. */
        fun membership(n: Int, inLibrary: Boolean): SyncEdit.PutNovel {
            val base = (records[novel(n)] as? SyncRecord.Novel)?.membershipRevision ?: 0
            return SyncEdit.PutNovel(novel(n).id, SOURCE, "/n/$n", Membership(inLibrary, base), NovelSnapshot("Novel $n"))
        }

        /** A request of the test's own, as this device. */
        suspend fun send(method: String, path: String, body: String? = null): SyncHttpResponse = wire.send(
            SyncHttpRequest(
                method, service.endpoint + path,
                mapOf(
                    "authorization" to "Bearer ${service.token}", "crucible-version" to HttpSyncRemote.API_VERSION,
                    "content-type" to "application/json",
                ),
                body,
            ),
        )
    }

    private fun novel(n: Int) = RecordRef(RecordKind.NOVEL, SyncIds.novelId(SOURCE, "/n/$n"))
    private fun category(id: String) = RecordRef(RecordKind.CATEGORY, id)
    private fun chapterRef(n: Int, c: Int) = RecordRef(RecordKind.CHAPTER_STATE, SyncIds.chapterId(novel(n).id, "/c/$c"))

    private fun chapter(
        n: Int, c: Int, read: Boolean? = true, firstReadAt: Long? = null, progress: ChapterProgress? = null,
    ) = SyncEdit.PutChapterState(
        chapterRef(n, c).id, novel(n).id, "/c/$c", read?.let { ReadIntent(it, ReadCause.EXPLICIT) }, firstReadAt, progress,
    )

    private fun failure(block: suspend () -> Unit): RemoteFailure = try {
        runBlocking { block() }
        throw AssertionError("No failure")
    } catch (failure: SyncRemoteException) {
        failure.failure
    }

    @Test fun twoDevicesConvergeAfterOfflineEditsOnBoth() = runBlocking {
        val a = Device()
        val b = Device()
        // What b does is the later of the two.
        b.ahead = 1_000
        val shelf = SyncIds.newCategoryId()
        val other = SyncIds.newCategoryId()
        val now = System.currentTimeMillis()

        a.queue(
            SyncEdit.PutCategory(shelf, "Shelf", 1, false),
            SyncEdit.PutNovel(
                novel(1).id, SOURCE, "/n/1", Membership(true, 0), NovelSnapshot("One", "Author", "https://cover/1", "Source"),
                NovelOverrides(title = "Mine"), Choice.Set(shelf), Choice.Set(8),
            ),
            chapter(1, 1, firstReadAt = now - 60_000),
            chapter(1, 2, read = null, progress = ChapterProgress(0.4, "anchor")),
        )
        b.queue(
            SyncEdit.PutCategory(other, "Other 漢字 😀", 2, true),
            SyncEdit.PutNovel(novel(1).id, SOURCE, "/n/1", Membership(true, 0), NovelSnapshot("One"), rating = Choice.Set(3)),
            SyncEdit.PutNovel(novel(2).id, SOURCE, "/n/2", Membership(true, 0), NovelSnapshot("Two"), category = Choice.Set(other)),
            chapter(1, 1, firstReadAt = now - 120_000),
            chapter(2, 1),
        )
        assertEquals(SyncReport(pushed = 4, pulled = 4, fullResync = true, completedPull = true), a.sync())
        assertEquals(SyncReport(pushed = 5, pulled = 7, fullResync = true, completedPull = true), b.sync())
        a.sync()

        assertEquals(7, a.records.size)
        assertEquals(b.records, a.records)
        val one = a.records.getValue(novel(1)) as SyncRecord.Novel
        assertTrue(one.inLibrary)
        assertEquals(shelf, one.categoryId)
        assertEquals(3, one.rating)
        assertEquals(NovelOverrides(title = "Mine"), one.overrides)
        assertEquals(NovelSnapshot("One"), one.snapshot)
        assertEquals(SOURCE, one.sourceId)
        val read = a.records.getValue(chapterRef(1, 1)) as SyncRecord.ChapterState
        assertTrue(read.read)
        assertEquals(now - 120_000, read.firstReadAt)
        assertEquals(ChapterProgress(0.4, "anchor"), (a.records.getValue(chapterRef(1, 2)) as SyncRecord.ChapterState).progress)
        assertEquals(
            SyncRecord.Category(other, "Other 漢字 😀", 2, true, 0, Hlc(0, 0, "")),
            (a.records.getValue(category(other)) as SyncRecord.Category).copy(seq = 0, hlc = Hlc(0, 0, "")),
        )
        assertEquals(other, (a.records.getValue(novel(2)) as SyncRecord.Novel).categoryId)

        // Again: one removes a novel while the other, offline, rates it and reads on.
        a.queue(a.membership(2, false), SyncEdit.DeleteCategory(other))
        b.queue(SyncEdit.PutNovel(novel(2).id, SOURCE, "/n/2", rating = Choice.Set(7)), chapter(2, 2), chapter(1, 1, read = false))
        a.sync()
        b.sync()
        a.sync()

        assertEquals(b.records, a.records)
        val two = a.records.getValue(novel(2)) as SyncRecord.Novel
        assertFalse(two.inLibrary)
        assertEquals(7, two.rating)
        assertNull(a.records[category(other)])
        assertFalse((a.records.getValue(chapterRef(1, 1)) as SyncRecord.ChapterState).read)
        assertTrue(a.store.outbox.isEmpty() && b.store.outbox.isEmpty())

        // A device that joins now gets the same.
        val c = Device()
        c.sync()
        assertEquals(a.records, c.records)
        assertEquals(SyncReport(completedPull = true), c.sync())
    }

    @Test fun aLostAnswerIsAskedForAgainAndNothingIsAppliedTwice() = runBlocking {
        val a = Device()
        a.queue(SyncEdit.PutCategory(SyncIds.newCategoryId(), "Shelf", 1, false), a.membership(1, true), chapter(1, 1))
        a.wire.lose = { it.url.endsWith("/v1/sync/push") }
        assertEquals(RemoteFailure.UNAVAILABLE, failure { a.sync() })
        assertEquals(3, a.store.outbox.size)
        assertTrue(a.records.isEmpty())

        assertEquals(SyncReport(pushed = 3, pulled = 3, fullResync = true, completedPull = true), a.sync())
        // The same push went twice, and the service gave its first answer again.
        assertEquals(2, a.pushes.size)
        assertEquals(a.pushes[0].body, a.pushes[1].body)
        val answers = a.wire.answers.filterIndexed { at, _ -> a.wire.requests[at] in a.pushes }
        assertEquals(200, answers[0].status)
        assertEquals(answers[0].body, answers[1].body)
        assertTrue("\"applied\"" in answers[1].body && "\"alreadyApplied\"" !in answers[1].body)

        assertEquals(setOf(1L, 2L, 3L), a.records.values.map { it.seq }.toSet())
        assertTrue(a.store.outbox.isEmpty())
        val b = Device()
        b.sync()
        assertEquals(a.records, b.records)
    }

    /** Only the unrelated EPUB changes between losing the receipt and replaying the library add. */
    @Test fun losingAnAnswerDoesNotTurnAnOlderRemovalIntoANewerOne() = runBlocking {
        suspend fun present(withdraw: Boolean): Boolean {
            val a = Device()
            val b = Device()
            val ordinary = if (withdraw) 101 else 102
            val epub = ordinary + 100
            a.queue(a.membership(epub, true))
            a.sync()
            val url = "/n/$epub/0"
            val chapter = SyncEdit.PutChapterState(SyncIds.chapterId(novel(epub).id, url), novel(epub).id, url,
                ReadIntent(true, ReadCause.EXPLICIT), chapterTitle = "Forest")
            a.queue(a.membership(ordinary, true), chapter)
            a.wire.lose = { it.url.endsWith("/v1/sync/push") }
            assertEquals(RemoteFailure.UNAVAILABLE, failure { a.sync() })
            val frozen = a.store.outbox.values
            assertEquals(2, frozen.size)
            assertNotNull(frozen.map { it.batch }.distinct().single())
            a.queue(a.membership(ordinary, false))
            b.sync()
            assertTrue((b.records[novel(ordinary)] as SyncRecord.Novel).inLibrary)
            b.queue(b.membership(ordinary, false))
            b.sync()
            b.queue(b.membership(ordinary, true))
            b.sync()
            assertEquals(3L, (b.records[novel(ordinary)] as SyncRecord.Novel).membershipRevision)
            if (withdraw) a.store.database.transaction { SyncRecords(it).withdraw(novel(epub).id, setOf(url)) { _, _ -> null } }
            assertEquals(frozen.toList(), a.store.outbox.values.filter { it.batch != null })
            repeat(2) { a.sync(); b.sync() }
            assertTrue(a.store.outbox.isEmpty())
            assertEquals(a.records[novel(ordinary)], b.records[novel(ordinary)])
            val now = b.records[novel(ordinary)] as SyncRecord.Novel
            assertEquals(3L, now.membershipRevision)
            return now.inLibrary
        }
        assertTrue("The original token preserves the newer add", present(false))
        assertTrue("Changing a different book removed the newer add", present(true))
    }

    /** The push is made and waits for the account token when the file changes. It goes out as it was made, with the title. */
    @Test fun aFileChangeDuringTokenLookupLeavesThePushAsItWas() = runBlocking {
        val db = SqliteSyncStore()
        val wire = UrlTransport()
        val id = novel(71).id
        val url = "/n/71/0"
        var armed = false
        var withdrawn = false
        val http = HttpSyncRemote(service.endpoint, {
            if (armed && db.outbox.values.any { it.batch != null }) {
                val frozen = db.outbox.values.toList()
                armed = false
                db.database.transaction { SyncRecords(it).withdraw(id, setOf(url)) { _, _ -> null } }
                assertEquals(frozen, db.outbox.values.toList())
                assertEquals(1, db.outbox.values.count { it.edit is SyncEdit.PutChapterState })
                withdrawn = true
            }
            service.token
        }, wire)
        val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1"), db, http)
        engine.sync()
        engine.queue(SyncEdit.PutChapterState(SyncIds.chapterId(id, url), id, url,
            ReadIntent(true, ReadCause.EXPLICIT), chapterTitle = "Forest"))
        engine.queue(SyncEdit.PutCategory(SyncIds.newCategoryId(), "Ordinary", 1, false))
        armed = true
        repeat(2) { engine.sync() }
        assertTrue(withdrawn)
        val pushes = wire.requests.filter { it.url.endsWith("/v1/sync/push") }
        assertTrue(pushes.any { "Ordinary" in it.body.orEmpty() })
        val other = Device()
        other.sync()
        assertTrue(other.records.values.any { it is SyncRecord.Category && it.name == "Ordinary" })
        val state = other.records[RecordRef(RecordKind.CHAPTER_STATE, SyncIds.chapterId(id, url))] as SyncRecord.ChapterState
        assertEquals("Forest" to true, state.chapterTitle to state.read)
        assertEquals(1, pushes.count { "Forest" in it.body.orEmpty() })
        assertTrue(db.outbox.isEmpty())
    }

    @Test fun anExpiredCursorPullsEverythingAgain() = runBlocking {
        val a = Device()
        val b = Device()
        val shelf = SyncIds.newCategoryId()
        a.queue(SyncEdit.PutCategory(shelf, "Shelf", 1, false), a.membership(1, true))
        a.sync()
        b.sync()
        b.queue(SyncEdit.DeleteCategory(shelf), b.membership(2, true))
        b.sync()

        // A cursor from before the account's records were last replaced whole.
        val old = "c1.0.0"
        a.store.transaction { saveState(checkNotNull(state()).copy(cursor = old)) }
        val report = a.sync()

        assertTrue(report.fullResync)
        assertTrue(a.wire.answers.any { it.status == 409 && "cursor_expired" in it.body })
        assertEquals(b.records, a.records)
        assertEquals(setOf(novel(1), novel(2)), a.records.keys)
        assertFalse(a.state.fullResync)
        assertNotEquals(old, a.state.cursor)
        assertEquals(SyncReport(completedPull = true), a.sync())
    }

    @Test fun aDeletionReachesTheOtherDeviceAndAnEditToWhatIsDeletedIsAnsweredWithIt() = runBlocking {
        val a = Device()
        val b = Device()
        b.ahead = 1_000
        val shelf = SyncIds.newCategoryId()
        a.queue(SyncEdit.PutCategory(shelf, "Shelf", 1, false), a.membership(1, true).copy(category = Choice.Set(shelf)))
        a.sync()
        b.sync()
        assertEquals(a.records, b.records)

        a.queue(SyncEdit.DeleteCategory(shelf))
        b.queue(SyncEdit.PutCategory(shelf, name = "Renamed"))
        a.sync()
        assertNull(a.records[category(shelf)])
        // The later edit does not bring the category back: a delete is final.
        assertEquals(SyncReport(pushed = 1, pulled = 1, completedPull = true), b.sync())
        assertNull(b.records[category(shelf)])
        assertTrue(b.store.outbox.isEmpty())
        a.sync()
        assertEquals(b.records, a.records)
        assertEquals(setOf(novel(1)), a.records.keys)
    }

    @Test fun aDeviceTheServiceForgotRegistersAgain() = runBlocking {
        val a = Device()
        a.sync()
        assertEquals(204, a.send("DELETE", "/v1/devices/${a.state.deviceId}").status)

        a.queue(a.membership(1, true))
        assertEquals(SyncReport(pushed = 1, pulled = 1, completedPull = true), a.sync())
        assertEquals(2, a.wire.requests.count { it.method == "PUT" })
        assertTrue(a.wire.answers.any { it.status == 400 && "device_not_registered" in it.body })
    }

    @Test fun aTokenTheServiceDidNotIssueReadsAsSignedOut() {
        val a = Device(token = "not-a-token")
        runBlocking { a.queue(a.membership(1, true)) }
        assertEquals(RemoteFailure.SIGNED_OUT, failure { a.sync() })
        assertEquals(1, a.store.outbox.size)
    }

    @Test fun aStampFromAClockThatRunsAheadIsReplaced() = runBlocking {
        val a = Device()
        a.ahead = HOUR
        a.queue(a.membership(1, true), chapter(1, 1, firstReadAt = System.currentTimeMillis() + HOUR))
        assertEquals(SyncReport(pushed = 2, pulled = 2, fullResync = true, completedPull = true), a.sync())

        val limit = System.currentTimeMillis() + Hlc.MAX_AHEAD_MILLIS
        assertTrue(a.wire.answers.any { "clock_ahead" in it.body })
        assertTrue(a.records.values.all { it.hlc.wallMillis <= limit })
        val read = a.records.getValue(chapterRef(1, 1)) as SyncRecord.ChapterState
        assertTrue(checkNotNull(read.firstReadAt) <= read.hlc.wallMillis)
        assertTrue(a.store.outbox.isEmpty())
    }

    @Test fun moreThanOnePushAndOnePageArrivesWhole() = runBlocking {
        val a = Device()
        val b = Device()
        a.queue(a.membership(1, true))
        for (c in 1..450) a.queue(chapter(1, c, progress = ChapterProgress(c / 450.0)))
        assertEquals(SyncReport(pushed = 451, pulled = 451, fullResync = true, completedPull = true), a.sync())
        assertEquals(12, a.pushes.size)

        assertEquals(SyncReport(pulled = 451, fullResync = true, completedPull = true), b.sync())
        assertEquals(3, b.wire.requests.count { "/v1/sync/changes" in it.url })
        assertEquals(a.records, b.records)
        assertEquals(451, b.records.size)
    }

    @Test fun anEditTheServiceRefusesIsSetAsideWithItsReason() = runBlocking {
        val a = Device()
        a.queue(
            SyncEdit.PutNovel("nvl_" + "a".repeat(26), SOURCE, "/n/1", Membership(true, 0), NovelSnapshot("One")),
            chapter(1, 1, firstReadAt = EARLIEST_FIRST_READ - 1),
            SyncEdit.PutCategory(SyncIds.newCategoryId(), order = 3),
            a.membership(2, true),
        )
        assertEquals(SyncReport(pushed = 4, pulled = 1, rejected = 3, fullResync = true, completedPull = true), a.sync())
        assertEquals(
            listOf(Rejection.ID_MISMATCH, Rejection.INVALID_FIRST_READ, Rejection.CATEGORY_NAME_REQUIRED),
            a.store.outbox.values.map { it.rejection },
        )
        assertEquals(setOf(novel(2)), a.records.keys)
    }

    @Test fun anEditTheServiceCannotReadIsNamedAndSetAside() = runBlocking {
        val a = Device()
        // A name must have a character; the service refuses the whole push and names the edit.
        a.queue(a.membership(1, true), SyncEdit.PutCategory(SyncIds.newCategoryId(), ""), a.membership(2, true))
        assertEquals(SyncReport(pushed = 3, pulled = 2, rejected = 1, fullResync = true, completedPull = true), a.sync())

        assertTrue(a.wire.answers.any { it.status == 400 && "field_validation_failed" in it.body })
        // The push of three, then the two the service can read: nothing went alone.
        assertEquals(2, a.pushes.size)
        assertEquals(listOf(Rejection.INVALID), a.store.outbox.values.map { it.rejection })
        assertEquals(setOf(novel(1), novel(2)), a.records.keys)
    }

    @Test fun unreadableEditsDoNotStopASyncHoweverManyThereAre() = runBlocking {
        val a = Device()
        // Each in its own way: no name, a title too long, an empty author, a chapter id that is none, a category id that is none.
        repeat(45) {
            a.queue(
                when (it % 5) {
                    0 -> SyncEdit.PutCategory(SyncIds.newCategoryId(), "")
                    1 -> a.membership(100 + it, true).copy(snapshot = NovelSnapshot("\u6f22".repeat(501)))
                    2 -> a.membership(100 + it, true).copy(snapshot = NovelSnapshot("Title", author = ""))
                    3 -> SyncEdit.PutChapterState("chp_no", novel(1).id, "/c/$it", ReadIntent(true, ReadCause.EXPLICIT))
                    else -> SyncEdit.PutCategory("cat_" + "A".repeat(26), "Shelf")
                },
            )
        }
        a.queue(a.membership(1, true).copy(snapshot = NovelSnapshot("\u6f22".repeat(500))), chapter(1, 1))

        assertEquals(SyncReport(pushed = 47, pulled = 2, rejected = 45, fullResync = true, completedPull = true), a.sync())
        // Forty named at once, then five more, then the two the service reads.
        assertEquals(3, a.pushes.size)
        assertEquals(45, a.store.outbox.size)
        assertTrue(a.store.outbox.values.all { it.rejection == Rejection.INVALID })
        assertEquals(setOf(novel(1), chapterRef(1, 1)), a.records.keys)
    }

    @Test fun legacySourceAndResumeRecordsAreKeptAndAdvanceTheClock() = runBlocking {
        val a = Device()
        a.queue(a.membership(1, true))
        a.sync()
        val device = a.state.deviceId
        // Stamped a minute ahead of every clock here, which the service allows.
        val ahead = Hlc(System.currentTimeMillis() + 60_000, 7, device)
        val hlc = """{"wallMillis":${ahead.wallMillis},"counter":${ahead.counter},"deviceId":"$device"}"""
        val pushed = a.send(
            "POST", "/v1/sync/push",
            """
            {"clientToken":"other-kinds","deviceId":"$device","mutations":[
            {"putSource":{"sourceId":"$SOURCE","packageName":"org.example.source","hlc":$hlc,"installed":true}},
            {"putResume":{"novelId":"${novel(1).id}","chapterId":"${chapterRef(1, 1).id}","hlc":$hlc,"anchor":"anchor"}}
            ]}
            """,
        )
        assertEquals(pushed.body, 200, pushed.status)

        assertEquals(SyncReport(pulled = 2, completedPull = true), a.sync())
        assertEquals(
            setOf(novel(1), RecordRef(RecordKind.RESUME, novel(1).id), RecordRef(RecordKind.SOURCE, SOURCE.toString())),
            a.records.keys,
        )
        val b = Device()
        assertEquals(SyncReport(pulled = 3, fullResync = true, completedPull = true), b.sync())
        assertEquals(a.records, b.records)
        // Their stamps still count: an edit made now, by a clock a minute behind them, is stamped above them.
        b.queue(b.membership(2, true))
        val stamp = b.store.outbox.values.single().hlc
        assertTrue("$stamp is not above $ahead", stamp > ahead)
        assertEquals(ahead.wallMillis, stamp.wallMillis)
    }

    @Test fun accountSummaryDeviceListDeleteAndExportWorkAgainstTheService() = runBlocking {
        val a = Device()
        val b = Device()
        val shelf = SyncIds.newCategoryId()
        a.queue(
            SyncEdit.PutCategory(shelf, "Shelf", 1, false),
            a.membership(1, true).copy(category = Choice.Set(shelf), rating = Choice.Set(8)),
            chapter(1, 1, firstReadAt = System.currentTimeMillis() - 60_000),
            chapter(1, 2, progress = ChapterProgress(0.5, "p2")),
        )
        a.sync()
        b.sync()

        val accountWire = UrlTransport()
        val session = SyncSession(accountId = "reading-core", endpoint = service.endpoint) { service.token }
        val accountRemote = HttpAccountRemote(session, accountWire)

        val summary = accountRemote.getAccount()
        assertEquals(AccountStatus.ACTIVE, summary.status)
        assertTrue(summary.createdAt.isNotBlank())
        assertEquals(
            AccountUsage(novels = 1, chapterStates = 2, categories = 1, sources = 0, devices = 2),
            summary.usage,
        )

        // Paginate registered devices with maxResults = 1.
        val page1 = accountRemote.listDevices(maxResults = 1)
        assertEquals(1, page1.devices.size)
        assertNotNull(page1.nextToken)
        val page2 = accountRemote.listDevices(nextToken = page1.nextToken, maxResults = 1)
        assertEquals(1, page2.devices.size)
        assertNull(page2.nextToken)
        val allDevices = (page1.devices + page2.devices).associateBy { it.id }
        assertEquals(setOf(a.state.deviceId, b.state.deviceId), allDevices.keys)
        val devA = allDevices.getValue(a.state.deviceId)
        assertEquals(SyncDevice.Platform.ANDROID, devA.platform)
        assertEquals("1.0", devA.appVersion)
        assertEquals("Test device", devA.displayName)
        assertNotNull(devA.lastPushAt)
        assertNotNull(devA.lastPullAt)

        // Delete device b twice (idempotent 204).
        accountRemote.deleteDevice(b.state.deviceId)
        accountRemote.deleteDevice(b.state.deviceId)
        val remaining = accountRemote.listDevices()
        assertEquals(listOf(a.state.deviceId), remaining.devices.map { it.id })
        assertEquals(1L, accountRemote.getAccount().usage.devices)

        // Shared client-side exportAccount across multiple pages matches stored records and is deterministic.
        val syncRemote = HttpSyncRemote(session, UrlTransport())
        val exportSmallPages = exportAccount(syncRemote, a.state.deviceId, pageSize = 1)
        val exportSinglePage = exportAccount(syncRemote, a.state.deviceId, pageSize = 500)
        assertEquals(AccountExport.FORMAT_VERSION, exportSmallPages.formatVersion)
        assertEquals(1, exportSmallPages.categories.size)
        assertEquals(1, exportSmallPages.novels.size)
        assertEquals(2, exportSmallPages.chapterStates.size)
        assertEquals(a.records, exportSmallPages.records.associateBy { it.ref })
        assertEquals(
            exportSmallPages.copy(exportedAt = "2026-12-15T00:00:00Z").toJson(),
            exportSinglePage.copy(exportedAt = "2026-12-15T00:00:00Z").toJson(),
        )
    }

    @Test fun aLabelPreservesTheUnreadTimeOnPushPullAndFullPullAfterRestart() = runBlocking {
        val a = Device()
        val b = Device()
        val ref = chapterRef(1, 1)
        suspend fun Device.unreadAt() = store.database.transaction { SyncRecords(it).lastUnreadAt(novel(1).id) }

        a.queue(a.membership(1, true), chapter(1, 1).copy(chapterTitle = "One"))
        a.sync()
        b.sync()
        a.queue(chapter(1, 1, read = false).copy(chapterTitle = "Renamed"))
        a.sync()
        b.sync()
        val marked = a.records.getValue(ref).hlc.wallMillis
        assertEquals(marked, b.unreadAt())

        a.ahead += 1000
        a.queue(chapter(1, 1, read = null).copy(chapterNumber = 1.5))
        a.sync()
        b.sync()
        val numbered = a.records.getValue(ref) as SyncRecord.ChapterState
        assertEquals(1.5, numbered.chapterNumber)
        assertTrue(numbered.hlc.wallMillis > marked)
        assertEquals(numbered, b.records.getValue(ref))
        assertEquals(marked, a.unreadAt())
        assertEquals(marked, b.unreadAt())

        val restarted = Device(store = SqliteSyncStore(b.store.database))
        restarted.store.transaction {
            val current = checkNotNull(state())
            saveState(current.copy(cursor = null, fullResync = true, generation = current.generation + 1))
        }
        a.queue(chapter(1, 1, read = null).copy(chapterTitle = "Another title"))
        a.sync()
        assertTrue(restarted.sync().fullResync)
        assertEquals("Another title", (restarted.records.getValue(ref) as SyncRecord.ChapterState).chapterTitle)
        assertEquals(marked, restarted.unreadAt())
    }

    /** A service from before labels ignores them or refuses the push; this one has to keep them. */
    @Test fun labelsAndResumesReachAnotherDevice() = runBlocking {
        val a = Device()
        val b = Device()
        a.queue(a.membership(1, true), chapter(1, 1).copy(chapterTitle = "Dusk", chapterNumber = 12.5))
        a.sync()
        val state = a.records.getValue(chapterRef(1, 1)) as SyncRecord.ChapterState
        assumeTrue("This build of the service keeps no labels", state.chapterTitle != null)

        a.queue(
            // Out of range: left out, so the rest of the push is read.
            chapter(1, 2).copy(chapterTitle = " Dawn ", chapterNumber = -1.0),
            chapter(1, 3, read = null).copy(chapterTitle = "😀".repeat(501), chapterNumber = 1_000_000_000.0),
            SyncEdit.PutResume(novel(1).id, chapterRef(1, 1).id, "anchor", "Dusk", 12.5),
        )
        assertEquals(0, a.sync().rejected)
        b.sync()
        assertEquals(a.records, b.records)
        fun label(c: Int) = (b.records.getValue(chapterRef(1, c)) as SyncRecord.ChapterState).let { it.chapterTitle to it.chapterNumber }
        assertEquals("Dusk" to 12.5, label(1))
        assertEquals("Dawn" to null, label(2))
        assertEquals("😀".repeat(500) to 1_000_000_000.0, label(3))

        // Without a label, a chapter keeps the one it has and a resume does not.
        b.queue(chapter(1, 1, read = false), chapter(1, 3, read = null).copy(chapterNumber = 0.0), SyncEdit.PutResume(novel(1).id, chapterRef(1, 2).id))
        b.sync()
        assertEquals("Dusk" to 12.5, label(1))
        assertEquals(null to 0.0, label(3))
        val resume = b.records.getValue(RecordRef(RecordKind.RESUME, novel(1).id)) as SyncRecord.Resume
        assertEquals(listOf(chapterRef(1, 2).id, null, null, null), listOf(resume.chapterId, resume.anchor, resume.chapterTitle, resume.chapterNumber))
    }

    private companion object {
        const val SOURCE = 4_812_735_000_123L
        const val HOUR = 3_600_000L
    }
}
