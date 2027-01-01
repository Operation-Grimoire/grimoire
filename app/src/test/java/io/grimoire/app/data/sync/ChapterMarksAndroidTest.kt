package io.grimoire.app.data.sync

import io.grimoire.app.data.backup.BackupChapter
import io.grimoire.app.data.backup.restoreChapters
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.REQUEST_READ
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.ChapterBlock
import io.grimoire.reading.sync.ChapterBlockRow
import io.grimoire.reading.sync.ChapterMark
import io.grimoire.reading.sync.ChapterMarks
import io.grimoire.reading.sync.ChapterMarksApplied
import io.grimoire.reading.sync.ChapterMarksResult
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.EditResult
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.HttpSyncRemote
import io.grimoire.reading.sync.LocalSyncService
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.ReadCause
import io.grimoire.reading.sync.ReadIntent
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.Rejection
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SeqRange
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.StampedHiddenLock
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncFeatures
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.reading.sync.SyncSqlRow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.util.Random

/**
 * Verifies Android's wiring of whole-list chapter marks (`PutChapterMarks`), `pushCursor`,
 * and `blocks` across [LibraryMirror] and [SyncRunner], while preserving `read_requests`,
 * `kept_places`, `PlaceRule`, and Incognito isolation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChapterMarksAndroidTest {
    /** The same chapters at the same addresses, after one came first and every number went up by one. */
    private fun LibraryInstall.renumber() = exec("UPDATE chapters SET chapterNumber = chapterNumber + 1")

    @Test fun marksReachADeviceThatListsTheChaptersUnderNewNumbers() = runBlocking {
        val account = FeatureAccount().apply { nowMillis = System.currentTimeMillis() }
        val phone = LibraryInstall(account, Random(1), Random(2))
        val tablet = LibraryInstall(account, Random(3), Random(4))
        phone.insertNovelWithChapters(4)
        phone.install()
        phone.engine.sync()
        account.nowMillis += 5000
        phone.mark(true, 1..4, account.nowMillis)
        phone.engine.sync()
        tablet.insertNovelWithChapters(4)
        tablet.renumber()
        tablet.install()
        tablet.engine.sync()
        assertEquals(listOf(1L, 1L, 1L, 1L), (1..4).map { tablet.long("SELECT read FROM chapters WHERE id = $it") })
    }

    @Test fun aMarkMadeAfterTheNumbersMovedIsSent() = runBlocking {
        val account = FeatureAccount().apply { nowMillis = System.currentTimeMillis() }
        val phone = LibraryInstall(account, Random(1), Random(2))
        phone.insertNovelWithChapters(4)
        phone.install()
        phone.engine.sync()
        account.nowMillis += 5000
        phone.mark(true, 1..4, account.nowMillis)
        phone.engine.sync()
        phone.renumber()
        phone.engine.sync()
        account.nowMillis += 5000
        phone.mark(false, 2..2, account.nowMillis)
        phone.engine.sync()
        val read = account.records.values.filterIsInstance<SyncRecord.ChapterState>().filter { it.read }.map { it.chapterUrl }
        assertEquals(setOf("/c/1", "/c/3", "/c/4"), read.toSet())
    }

    @Test fun aBackupFromBeforeTheNumbersMovedRestoresItsMarks() = runBlocking {
        val a = LibraryInstall(FeatureAccount(), Random(1), Random(2))
        val novelId = a.insertNovelWithChapters(2)
        val local = (1..2).associate { n ->
            n.toLong() to ChapterEntity(id = n.toLong(), novelId = novelId, url = "/c/$n", name = "Title $n", chapterNumber = n + 1f)
        }.toMutableMap()
        local.values.forEach { a.save(it) }
        a.install()
        val dao = Proxy.newProxyInstance(ChapterDao::class.java.classLoader, arrayOf(ChapterDao::class.java)) { _, method, args ->
            when (method.name) {
                "getChaptersOnce" -> local.values.toList()
                "restoreChapters", "upsertAll" -> (args[0] as List<*>).forEach { row ->
                    row as ChapterEntity
                    local[a.save(row)] = row
                }
                else -> error(method.name)
            }
        } as ChapterDao
        val backup = (1..2).map { BackupChapter(url = "/c/$it", name = "Title $it", chapterNumber = it.toFloat(), read = true) }
        a.database.transaction { dao.restoreChapters(a.database.support, novelId, backup) }
        assertEquals(listOf(true, true), local.values.map { it.read })
    }

    @Test fun aRestartInIncognitoKeepsWhatWaitsAndWhatIsMarkedByHandAndTakesInAnotherDevice() = runBlocking {
        val account = FeatureAccount().apply { nowMillis = System.currentTimeMillis() }
        val phone = LibraryInstall(account, Random(1), Random(2))
        val tablet = LibraryInstall(account, Random(3), Random(4))
        for (device in listOf(phone, tablet)) {
            device.install()
            device.insertNovelWithChapters(40)
            device.engine.sync()
        }
        val marker = File.createTempFile("incognito", ".marker")
        try {
            assertTrue(marker.delete())
            fun manager() = io.grimoire.app.data.preferences.IncognitoManager(
                io.grimoire.app.data.preferences.IncognitoFile(marker),
            )
            account.nowMillis += 5000
            phone.mark(true, 1..12, account.nowMillis)
            phone.mirror.seed(phone.store)
            assertTrue(phone.store.transaction { queued(0, 100).any { it.edit is SyncEdit.PutChapterMarks } })
            val first = manager().also { it.set(true).join() }
            IncognitoSwitch(phone.database).set(first.enabled.value)
            account.nowMillis += 5000
            tablet.mark(true, 25..36, account.nowMillis)
            tablet.engine.sync()

            val restarted = manager()
            assertNotSame(first.period.value, restarted.period.value)
            assertTrue(restarted.period.value.incognito)
            val writes = IncognitoWrites(phone.database.support) { restarted.enabled.value }
            writes.beginTransaction()
            try {
                assertTrue(SyncIncognito.isOn(writes))
                writes.execSQL("UPDATE chapters SET readProgress = 0.65 WHERE id = 40")
                writes.setTransactionSuccessful()
            } finally {
                writes.endTransaction()
            }
            account.nowMillis += 5000
            phone.mark(true, 13..24, account.nowMillis)
            val store = SqlSyncStore(phone.database, LibraryMirror())
            val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, account)
            engine.sync()
            tablet.engine.sync()
            for (device in listOf(phone, tablet)) {
                assertEquals(36L, device.long("SELECT COUNT(*) FROM chapters WHERE read=1"))
            }
            assertEquals(0L, tablet.long("SELECT COUNT(*) FROM chapters WHERE readProgress > 0 AND id=40"))
            assertTrue(SyncIncognito.isOn(writes))
        } finally {
            marker.delete()
        }
        Unit
    }

    @Test fun restoringAReadSupersedesJustThatMarkAndKeepsPrivateDatesPrivate() = runBlocking {
        for (private in listOf(true, false)) for (alreadyRead in listOf(true, false)) {
            val account = FeatureAccount().apply { nowMillis = System.currentTimeMillis() }
            val a = LibraryInstall(account, Random(1), Random(2))
            val novelId = a.insertNovelWithChapters(10)
            var local = ChapterEntity(id = 1L, novelId = novelId, url = "/c/1", name = "Chapter 1", chapterNumber = 1f, read = alreadyRead)
            a.save(local)
            a.install()
            a.engine.sync()
            if (!alreadyRead) a.mark(false, 1..10, account.nowMillis)
            val first = 1_699_000_000_000L
            val chapter = BackupChapter(
                url = local.url, name = local.name, chapterNumber = 1f, read = true,
                firstReadAt = first, privateMark = if (private) LibraryMirror.ONLY_HERE_DATED else 0,
            )
            // Only Room's DAO calls are replaced. Use the real restore loop, SQLite
            // triggers, mirror, outbox and account on this JVM.
            val dao = Proxy.newProxyInstance(ChapterDao::class.java.classLoader, arrayOf(ChapterDao::class.java)) { _, method, args ->
                when (method.name) {
                    "getChaptersOnce" -> listOf(local)
                    "restoreChapters", "upsertAll" -> {
                        for (row in args[0] as List<*>) {
                            local = row as ChapterEntity
                            a.save(local)
                        }
                        Unit
                    }
                    else -> error(method.name)
                }
            } as ChapterDao
            a.database.transaction { dao.restoreChapters(a.database.support, novelId, listOf(chapter)) }
            assertEquals(first, local.firstReadAt)
            if (!alreadyRead) {
                assertEquals(0L, a.long("SELECT count(*) FROM sync_mark_action_chapters WHERE chapterId = 1"))
                assertEquals(9L, a.long("SELECT count(*) FROM sync_mark_action_chapters"))
            }
            if (private) {
                assertEquals(1L, a.long("SELECT count(*) FROM read_requests WHERE onlyHere = 2"))
                assertEquals(0L, a.long("SELECT count(*) FROM sync_changes WHERE field = 'read'"))
            }
            a.engine.sync()
            assertEquals(private, account.records.values.filterIsInstance<SyncRecord.ChapterState>().none { it.firstReadAt == first })
        }
    }

    /** Run a second writer immediately after the first collection commit. */
    private suspend fun LibraryInstall.collectWithWriter(
        startup: Boolean,
        restart: Boolean,
        write: () -> Unit,
    ) {
        class Interrupted : RuntimeException()
        var wrote = false
        val between = object : SyncSqlDatabase {
            override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T {
                val result = database.transaction(block)
                if (!wrote) {
                    wrote = true
                    write()
                    if (restart) throw Interrupted()
                }
                return result
            }
        }
        val collecting = SqlSyncStore(between, mirror)
        try {
            if (startup) mirror.seed(collecting) else collecting.transaction { state() }
        } catch (_: Interrupted) {
            val fresh = LibraryMirror()
            SqlSyncStore(database, fresh).transaction { state() }
        }
        assertTrue(wrote)
    }

    @Test fun removingABookDiscardsCoveredReadNotesIncludingTheUncollectedTail() = runBlocking {
        val account = FeatureAccount().apply { nowMillis = System.currentTimeMillis() }
        val a = LibraryInstall(account, Random(1), Random(2))
        a.insertNovelWithChapters(2_001)
        a.install()
        a.engine.sync()
        a.mark(true, 1..2_001, account.nowMillis)
        assertEquals(2_001L, a.long("SELECT COUNT(*) FROM sync_changes WHERE field = 'read'"))
        a.exec("UPDATE novels SET favorite = 0")
        a.collectWithWriter(startup = false, restart = true) {
            assertEquals(0L, a.long("SELECT COUNT(*) FROM sync_mark_action_chapters"))
            assertEquals(0L, a.long("SELECT COUNT(*) FROM sync_changes WHERE field = 'read'"))
            assertEquals(0L, a.long("SELECT COUNT(*) FROM read_requests"))
            a.exec("UPDATE novels SET favorite = 1")
        }
    }

    @Test fun aPlaceSavedBetweenListAndTailKeepsItsOwnTimeAcrossRestarts() = runBlocking {
        for (startup in listOf(true, false)) for (restart in listOf(true, false)) {
            val account = FeatureAccount().apply { nowMillis = System.currentTimeMillis() }
            val a = LibraryInstall(account, Random(1), Random(2))
            a.insertNovelWithChapters(2_001)
            a.install()
            a.engine.sync()
            val bulkTime = System.currentTimeMillis()
            a.mark(false, 1..2_001, bulkTime, actionAtMillis = bulkTime)
            a.collectWithWriter(startup, restart) {
                assertEquals(1L, a.long("SELECT COUNT(*) FROM sync_mark_action_chapters"))
                a.exec("UPDATE sync_state SET serverTime = serverTime + 250")
                a.exec("UPDATE chapters SET readProgress = 0.65 WHERE id = 2001")
                a.exec("UPDATE sync_changes SET at = ? WHERE field = 'progress' AND localId = 2001", bulkTime + 3_500)
            }
            val place = a.queue().single { (it.edit as? SyncEdit.PutChapterState)?.progress != null }
            val requests = a.queue().filter { it.requestEpoch != null }
            assertEquals(2, requests.size)
            assertEquals(requests.first().hlc, requests.last().hlc)
            assertTrue(place.hlc.wallMillis > bulkTime + 1_500)
            val novel = SyncIds.novelId(17L, "/n/1")
            val other = SyncEdit.PutChapterState(
                SyncIds.chapterId(novel, "/c/2001"), novel, "/c/2001", progress = ChapterProgress(0.55),
            )
            account.push("other", "other", listOf(StampedEdit(other, Hlc(bulkTime + 1_500, 0, "other"))))
            account.nowMillis = bulkTime + 5_000
            repeat(2) { a.engine.sync() }
            val held = account.records[other.target] as SyncRecord.ChapterState
            assertEquals(0.65, held.progress!!.fraction, 1e-5)
        }
    }

    @Test fun aReturningNovelAcceptsPlacesSavedBetweenChapterPagesAcrossRestarts() = runBlocking {
        for (startup in listOf(true, false)) for (restart in listOf(true, false)) {
            val account = FeatureAccount().apply { nowMillis = System.currentTimeMillis() }
            val a = LibraryInstall(account, Random(11), Random(12))
            a.insertNovelWithChapters(201)
            a.exec("UPDATE chapters SET readProgress = 0.38 WHERE id = 201")
            a.exec("UPDATE chapters SET read = 1 WHERE id = 200")
            a.install()
            a.engine.sync()
            a.exec("UPDATE novels SET favorite = 0")
            a.engine.sync()
            val novel = SyncIds.novelId(17L, "/n/1")
            val other = SyncEdit.PutChapterState(
                SyncIds.chapterId(novel, "/c/201"), novel, "/c/201", progress = ChapterProgress(0.12),
            )
            val unread = SyncEdit.PutChapterState(
                SyncIds.chapterId(novel, "/c/200"), novel, "/c/200", read = ReadIntent(false, ReadCause.EXPLICIT),
            )
            account.nowMillis = System.currentTimeMillis() + 1
            val stamp = Hlc(account.nowMillis, 0, "other")
            account.push("other", "other", listOf(StampedEdit(other, stamp), StampedEdit(unread, stamp)))
            a.engine.sync()
            assertEquals(1L, a.long("SELECT COUNT(*) FROM sync_removed_novels"))
            a.exec("UPDATE novels SET favorite = 1")
            a.collectWithWriter(startup, restart) {
                assertEquals(1L, a.long("SELECT COUNT(*) FROM sync_outbox WHERE kind = 'NOVEL'"))
                a.exec("UPDATE chapters SET readProgress = 0.65 WHERE id IN (200, 201)")
            }
            repeat(3) { a.engine.sync() }
            val held = account.records[other.target] as SyncRecord.ChapterState
            assertEquals(0.65, held.progress!!.fraction, 1e-5)
            assertEquals(65L, a.long("SELECT round(readProgress * 100) FROM chapters WHERE id = 201"))
            // The new place on 200 does not revive the stale read flag from before removal.
            assertEquals(0L, a.long("SELECT read FROM chapters WHERE id = 200"))
            assertFalse((account.records[unread.target] as SyncRecord.ChapterState).read)
        }
    }

    @Test fun sameOwnerSignInRecoversTheRemovedBooksBaseline() = runTest {
        val account = FeatureAccount().apply { nowMillis = System.currentTimeMillis() }
        val a = LibraryInstall(account, Random(11), Random(12))
        a.insertNovelWithChapters(1)
        a.exec("UPDATE chapters SET readProgress = 0.38")
        val runner = SyncRunner(
            a.database, backgroundScope, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
            { account }, clock = SyncClock.wallOnly { account.nowMillis }, random = Random(13),
        )
        val connection = SyncConnection(SyncSession("owner", "http://127.0.0.1:1") { "token" })
        runner.start(connection)
        runCurrent()
        a.exec("UPDATE novels SET favorite = 0")
        runner.syncNow()
        runCurrent()
        val novel = SyncIds.novelId(17L, "/n/1")
        val other = SyncEdit.PutChapterState(
            SyncIds.chapterId(novel, "/c/1"), novel, "/c/1", progress = ChapterProgress(0.12),
        )
        account.nowMillis += 10_000
        account.push("other", "other", listOf(StampedEdit(other, Hlc(account.nowMillis, 0, "other"))))
        runner.syncNow()
        runCurrent()
        assertEquals(1L, a.long("SELECT COUNT(*) FROM sync_removed_novels"))
        runner.leave()
        runner.start(connection)
        runCurrent()
        assertEquals(1L, a.long("SELECT COUNT(*) FROM sync_removed_novels"))
        a.exec("UPDATE novels SET favorite = 1")
        repeat(3) {
            runner.syncNow()
            runCurrent()
        }
        val held = account.records[other.target] as SyncRecord.ChapterState
        assertEquals(0.12, held.progress!!.fraction, 1e-5)
        assertEquals(12L, a.long("SELECT round(readProgress * 100) FROM chapters WHERE id = 1"))
        runner.leave()
    }

    @Test fun liveLaterSingleUnreadWinsOnlyItsChapterEvenWhenItMatchesThePendingList() = runBlocking {
        assumeTrue("GRIMOIRE_SYNC_SERVICE names no service binary", LocalSyncService.binary != null)
        for (features in listOf("", "packing,chapterMarks,pushCursor,blocks,actions")) {
            val db = File.createTempFile("laterSingle", ".sqlite").also { it.delete() }
            try {
                LocalSyncService.start(features, db).use { service ->
                    val wire = HttpSyncRemote(service.endpoint, { service.token }, OkHttpSyncTransport(OkHttpClient()))
                    val a = LibraryInstall(wire, Random(31), Random(32))
                    val b = LibraryInstall(wire, Random(33), Random(34))
                    for (phone in listOf(a, b)) {
                        phone.insertNovelWithChapters(10)
                        phone.install()
                        phone.engine.sync()
                    }
                    a.engine.sync()
                    // Each phone sampled the service on a different response. Space the
                    // actions in service time even when a local round trip exceeds 200 ms.
                    val clockA = a.sync { checkNotNull(state()) }
                    val clockB = b.sync { checkNotNull(state()) }
                    val now = System.currentTimeMillis()
                    val start = maxOf(now, clockA.time(now), clockB.time(now))
                    val listAt = now + (start - clockA.time(now))
                    val readAt = now + (start - clockB.time(now)) + 1_000
                    val singleAt = listAt + 2_000
                    a.mark(false, 1..10, listAt, actionAtMillis = listAt)
                    b.mark(true, 1..2, readAt, actionAtMillis = readAt)
                    b.exec("UPDATE sync_changes SET at = ? WHERE kind = 'chapter' AND field = 'read'", readAt)
                    val toggle = IncognitoSwitch(a.database)
                    toggle.set(true)
                    a.mark(false, 1..1, singleAt, actionAtMillis = singleAt)
                    toggle.set(false)
                    repeat(3) {
                        b.engine.sync()
                        a.engine.sync()
                    }
                    for (phone in listOf(a, b)) {
                        assertEquals("features=$features later single", 0L, phone.long("SELECT read FROM chapters WHERE id = 1"))
                        assertEquals("features=$features earlier list", 1L, phone.long("SELECT read FROM chapters WHERE id = 2"))
                    }
                }
            } finally {
                db.delete()
            }
        }
    }

    private class FeatureAccount(
        var features: SyncFeatures = SyncFeatures(chapterMarks = true, pushCursor = true, blocks = true),
    ) : SyncRemote {
        data class SentPush(
            val token: String,
            val edits: List<StampedEdit>,
            val cursor: String?,
            val chapterMarks: ChapterMarks?,
        )

        val records = LinkedHashMap<RecordRef, SyncRecord>()
        private val stamps = HashMap<Pair<RecordRef, String>, Hlc>()
        private var seq = 0L
        val pushes = ArrayList<SentPush>()
        var pulls = 0
        var nowMillis = 1_700_000_000_000L

        private fun newer(ref: RecordRef, field: String, hlc: Hlc): Boolean =
            (stamps[ref to field]?.let { it < hlc } != false).also { if (it) stamps[ref to field] = hlc }

        override suspend fun register(deviceId: String, device: SyncDevice) = Unit

        override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
            push(deviceId, clientToken, edits, null, null, null)

        override suspend fun push(
            deviceId: String,
            clientToken: String,
            edits: List<StampedEdit>,
            hiddenLock: StampedHiddenLock?,
            cursor: String?,
            chapterMarks: ChapterMarks?,
        ): PushResponse {
            pushes += SentPush(clientToken, edits, cursor, chapterMarks)
            val headBefore = seq
            if (chapterMarks != null) {
                if (!features.chapterMarks) throw SyncRemoteException(RemoteFailure.INVALID, "chapterMarks is not supported.")
                val firstSeq = seq + 1
                val differing = ArrayList<SyncRecord.ChapterState>()
                for (mark in chapterMarks.chapters) {
                    val chapterId = SyncIds.chapterId(chapterMarks.novelId, mark.chapterUrl)
                    val ref = RecordRef(RecordKind.CHAPTER_STATE, chapterId)
                    val old = records[ref] as? SyncRecord.ChapterState
                    val readWon = newer(ref, "read", chapterMarks.hlc)
                    val nextRead = if (readWon) chapterMarks.read else old!!.read
                    val nextFirst = listOfNotNull(old?.firstReadAt, chapterMarks.firstReadAt).minOrNull()
                    val latestHlc = checkNotNull(Hlc.newest(old?.hlc, chapterMarks.hlc))
                    val stored = SyncRecord.ChapterState(
                        chapterId = chapterId,
                        novelId = chapterMarks.novelId,
                        chapterUrl = mark.chapterUrl,
                        read = nextRead,
                        firstReadAt = nextFirst,
                        progress = old?.progress,
                        seq = ++seq,
                        hlc = latestHlc,
                        chapterTitle = mark.chapterTitle ?: old?.chapterTitle,
                        chapterNumber = mark.chapterNumber ?: old?.chapterNumber,
                    )
                    records[ref] = stored
                    if (!readWon || stored.hlc > chapterMarks.hlc || stored.progress != null ||
                        (chapterMarks.firstReadAt != null && stored.firstReadAt != chapterMarks.firstReadAt)
                    ) {
                        differing += stored
                    }
                }
                val nextCursor = if (features.pushCursor && cursor == "c1.1.$headBefore") "c1.1.$seq" else null
                return PushResponse(
                    results = emptyList(),
                    serverTime = nowMillis,
                    cursor = nextCursor,
                    chapterMarks = ChapterMarksResult.Applied(
                        ChapterMarksApplied(
                            seqs = SeqRange(firstSeq, seq),
                            records = differing,
                        ),
                    ),
                    features = features,
                )
            }
            val results = edits.map { stamped ->
                val edit = stamped.edit
                val hlc = stamped.hlc
                val ref = edit.target
                val old = records[ref]
                val latest = checkNotNull(Hlc.newest(old?.hlc, hlc))
                val stored: SyncRecord = when (edit) {
                    is SyncEdit.PutNovel -> {
                        val was = old as? SyncRecord.Novel
                            ?: SyncRecord.Novel(edit.novelId, edit.sourceId, edit.novelUrl, false, 0, seq = 0, hlc = hlc)
                        was.copy(
                            inLibrary = edit.membership?.inLibrary ?: was.inLibrary,
                            membershipRevision = was.membershipRevision + if (edit.membership != null) 1 else 0,
                            snapshot = edit.snapshot ?: was.snapshot,
                            seq = ++seq,
                            hlc = latest,
                        )
                    }
                    is SyncEdit.PutChapterState -> {
                        val was = old as? SyncRecord.ChapterState
                            ?: SyncRecord.ChapterState(edit.chapterId, edit.novelId, edit.chapterUrl, false, seq = 0, hlc = hlc)
                        was.copy(
                            read = edit.read?.takeIf { newer(ref, "read", hlc) }?.read ?: was.read,
                            progress = edit.progress?.takeIf { newer(ref, "progress", hlc) } ?: was.progress,
                            firstReadAt = listOfNotNull(was.firstReadAt, edit.firstReadAt).minOrNull(),
                            chapterTitle = edit.chapterTitle ?: was.chapterTitle,
                            chapterNumber = edit.chapterNumber ?: was.chapterNumber,
                            seq = ++seq,
                            hlc = latest,
                        )
                    }
                    is SyncEdit.PutResume ->
                        if (newer(ref, "resume", hlc)) SyncRecord.Resume(edit.novelId, edit.chapterId, edit.anchor, ++seq, hlc) else old!!
                    else -> error("Unexpected edit $edit")
                }
                records[ref] = stored
                EditResult.Accepted(EditResult.Outcome.APPLIED, stored)
            }
            val nextCursor = if (features.pushCursor && cursor == "c1.1.$headBefore") "c1.1.$seq" else null
            return PushResponse(results, nowMillis, cursor = nextCursor, features = features)
        }

        override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse =
            pull(deviceId, cursor, limit, blocks = false)

        override suspend fun pull(deviceId: String, cursor: String?, limit: Int, blocks: Boolean): PullResponse {
            pulls++
            val after = cursor?.split('.')?.getOrNull(2)?.toLongOrNull() ?: 0L
            val all = records.values.filter { it.seq > after }.sortedBy { it.seq }
            if (blocks && features.blocks) {
                val chapters = all.filterIsInstance<SyncRecord.ChapterState>()
                val others = all.filter { it !is SyncRecord.ChapterState }
                val packed = chapters.groupBy { it.novelId }.flatMap { (novelId, list) ->
                    if (list.size < ChapterMarks.MIN_LIST_SIZE) emptyList()
                    else listOf(
                        ChapterBlock(
                            novelId = novelId,
                            seq = list.maxOf { it.seq },
                            read = list.first().read,
                            hlc = list.first().hlc,
                            firstReadAt = list.first().firstReadAt,
                            chapters = list.map { ch ->
                                ChapterBlockRow(
                                    chapterUrl = ch.chapterUrl,
                                    chapterTitle = ch.chapterTitle,
                                    chapterNumber = ch.chapterNumber,
                                    progress = ch.progress,
                                    read = ch.read.takeIf { it != list.first().read },
                                    hlc = ch.hlc.takeIf { it != list.first().hlc },
                                    firstReadAt = ch.firstReadAt.takeIf { it != null && it != list.first().firstReadAt },
                                    noFirstRead = ch.firstReadAt == null && list.first().firstReadAt != null,
                                )
                            },
                        ),
                    )
                }
                val unpackedChapters = chapters.groupBy { it.novelId }.values.filter { it.size < ChapterMarks.MIN_LIST_SIZE }.flatten()
                return PullResponse(others + unpackedChapters, "c1.1.$seq", true, nowMillis, blocks = packed, features = features)
            }
            return PullResponse(all, "c1.1.$seq", true, nowMillis, features = features)
        }
    }

    private fun LibraryInstall.insertNovelWithChapters(count: Int): Long {
        val novel = save(NovelEntity(sourceId = 17, url = "/n/1", title = "Long Novel", favorite = true))
        database.sql.execute("BEGIN")
        try {
            for (n in 1..count) {
                database.sql.execute(
                    "INSERT INTO chapters (novelId, url, name, uploadDate, chapterNumber, read, readProgress, readAnchorItemIndex, readAnchorItemOffset, downloadStatus, queueOrder, wordCount, locked) " +
                        "VALUES (?, ?, ?, 0, ?, 0, 0.0, 0, 0, 0, 0, 0, 0)",
                    listOf(novel, "/c/$n", "Chapter $n", n.toDouble()),
                )
            }
            database.sql.execute("COMMIT")
        } catch (t: Throwable) {
            database.sql.execute("ROLLBACK")
            throw t
        }
        return novel
    }

    private fun LibraryInstall.legacyPrivateMark(
        chapterId: Int,
        read: Boolean,
        firstReadAt: Long? = null,
        onlyHere: Int = if (firstReadAt != null) LibraryMirror.ONLY_HERE_DATED else 1,
    ) {
        if (firstReadAt != null) {
            exec("UPDATE chapters SET read = ?, firstReadAt = ? WHERE id = ?", if (read) 1L else 0L, firstReadAt, chapterId.toLong())
        } else {
            exec("UPDATE chapters SET read = ? WHERE id = ?", if (read) 1L else 0L, chapterId.toLong())
        }
        SyncIncognito.keepMark(database.support, chapterId.toLong(), read, onlyHere)
    }

    private fun LibraryInstall.mark(
        read: Boolean,
        chapters: Iterable<Int>,
        atMillis: Long,
        actionAtMillis: Long? = null,
    ) {
        val flag = if (read) 1L else 0L
        val sqlRequest = REQUEST_READ.replace(Regex(":\\w+"), "?")
        val ids = chapters.map { it.toLong() }
        if (ids.isEmpty()) return
        database.sql.execute("BEGIN")
        try {
            val beforeChangeId = LibraryMirror.maxChangeId(database.sql)
            val privateChapters = database.sql.query("SELECT chapterId, onlyHere FROM read_requests WHERE onlyHere > 0") {
                it.long(0)!! to it.long(1)!!
            }.toMap()
            val beforeById = HashMap<Long, Triple<Long, Boolean, Long?>>(ids.size)
            for (chunk in ids.chunked(500)) {
                database.sql.query(
                    "SELECT id, novelId, read, firstReadAt FROM chapters WHERE id IN (${chunk.joinToString { "?" }})",
                    chunk,
                ) { beforeById[it.long(0)!!] = Triple(it.long(1)!!, it.long(2) != 0L, it.long(3)) }
            }
            val chaptersByNovel = LinkedHashMap<Long, ArrayList<Pair<Long, Boolean>>>()
            for (id in ids) {
                val before = beforeById[id]
                val hadPrivateFirstRead = privateChapters[id] == LibraryMirror.ONLY_HERE_DATED.toLong()
                val nextFirstRead = when {
                    hadPrivateFirstRead -> if (read) atMillis else null
                    read -> before?.third ?: atMillis
                    else -> before?.third
                }
                val changed = before == null || before.second != read || before.third != nextFirstRead || id in privateChapters
                if (before != null) chaptersByNovel.getOrPut(before.first) { ArrayList() }.add(id to changed)
                database.sql.execute(
                    "UPDATE chapters SET read = ?, firstReadAt = ? WHERE id = ?",
                    listOf(flag, nextFirstRead, id),
                )
                database.sql.execute("UPDATE read_requests SET onlyHere = 0 WHERE chapterId = ? AND onlyHere > 0", listOf(id))
                database.sql.execute("DELETE FROM read_requests WHERE chapterId = ? AND onlyHere = 0", listOf(id))
                database.sql.execute(sqlRequest, listOf(id, flag, atMillis))
            }
            val afterChangeId = LibraryMirror.maxChangeId(database.sql)
            for ((novelLocalId, list) in chaptersByNovel) {
                LibraryMirror.recordMarkAction(
                    sql = database.sql,
                    novelLocalId = novelLocalId,
                    read = read,
                    chapters = list,
                    changeStartId = beforeChangeId + 1,
                    changeEndId = afterChangeId,
                    atMillis = actionAtMillis,
                    clock = time,
                )
            }
            database.sql.execute("COMMIT")
        } catch (t: Throwable) {
            database.sql.execute("ROLLBACK")
            throw t
        }
    }

    @Test fun markingTwoThousandChaptersReadAndUnreadIsOnePushEachViaSyncRunner() = runTest {
        val account = FeatureAccount()
        val install = LibraryInstall(account, Random(1), Random(2))
        val installB = LibraryInstall(account, Random(3), Random(4))
        install.insertNovelWithChapters(2_000)
        installB.insertNovelWithChapters(2_000)

        val clock = SyncClock.wallOnly { account.nowMillis }
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val runner = SyncRunner(
            database = install.database,
            scope = backgroundScope,
            device = SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0"),
            remoteFor = { account },
            changes = changes,
            clock = clock,
            random = Random(5),
        )
        val connection = SyncConnection(SyncSession("owner", "http://127.0.0.1:1") { "token" })
        runner.start(connection)
        runCurrent()
        assertEquals(0L, install.long("SELECT COUNT(*) FROM chapters WHERE read = 1"))

        // Mark all 2,000 chapters READ -> 1 push! And pushCursor skips post-push pull!
        account.nowMillis += 10_000
        install.mark(true, 1..2_000, account.nowMillis)
        val pushesBeforeRead = account.pushes.size
        val pullsBeforeRead = account.pulls
        runner.syncNow()
        runCurrent()
        assertEquals("2,000 chapters read must be 1 push", pushesBeforeRead + 1, account.pushes.size)
        assertEquals("pushCursor should skip post-push pull", pullsBeforeRead, account.pulls)
        val readPush = account.pushes.last()
        assertTrue(readPush.edits.isEmpty())
        assertEquals(2_000, readPush.chapterMarks?.chapters?.size)
        assertEquals(true, readPush.chapterMarks?.read)
        assertEquals(0L, install.long("SELECT COUNT(*) FROM read_requests WHERE onlyHere = 0"))

        // Second device pulls all 2,000 read chapters via blocks!
        installB.install()
        runBlocking { installB.engine.sync() }
        assertEquals(2_000L, installB.long("SELECT COUNT(*) FROM chapters WHERE read = 1"))

        // Mark only chapters 1..500 read locally? No, all 2,000 are read; now mark 1..500 unread locally on A?
        // Better: reset chapters 501..2000 to unread on A without syncing (simulate 1,500 already-unread on A while B has them read),
        // then explicitly mark ALL 2,000 UNREAD on A -> 1 push naming ALL 2,000 chapters!
        install.exec("UPDATE chapters SET read = 0 WHERE id > 500")
        install.exec("DELETE FROM sync_changes")
        account.nowMillis += 10_000
        install.mark(false, 1..2_000, account.nowMillis)
        val pushesBeforeUnread = account.pushes.size
        runner.syncNow()
        runCurrent()
        assertEquals("2,000 chapters unread must be 1 push", pushesBeforeUnread + 1, account.pushes.size)
        val unreadPush = account.pushes.last()
        assertEquals(2_000, unreadPush.chapterMarks?.chapters?.size)
        assertEquals(false, unreadPush.chapterMarks?.read)
        assertNull(unreadPush.chapterMarks?.firstReadAt)

        // Second device pulls and sees all 2,000 unread!
        runBlocking { installB.engine.sync() }
        assertEquals(0L, installB.long("SELECT COUNT(*) FROM chapters WHERE read = 1"))
    }

    @Test fun fewerThanTenChaptersUsesSingleEditsAndDoesNotSpuriouslyWake() = runTest {
        val account = FeatureAccount()
        val install = LibraryInstall(account, Random(1), Random(2))
        install.insertNovelWithChapters(15)
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val runner = SyncRunner(
            database = install.database,
            scope = backgroundScope,
            device = SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0"),
            remoteFor = { account },
            changes = changes,
            clock = SyncClock.wallOnly { account.nowMillis },
            random = Random(6),
            settleMillis = 100L,
        )
        runner.start(SyncConnection(SyncSession("owner", "http://127.0.0.1:1") { "token" }))
        runCurrent()

        // Mark 9 chapters read -> single edits, NOT chapterMarks!
        account.nowMillis += 5_000
        install.mark(true, 1..9, account.nowMillis)
        val pushesBefore = account.pushes.size
        runner.syncNow()
        runCurrent()
        assertEquals(pushesBefore + 1, account.pushes.size)
        val push = account.pushes.last()
        assertNull("Fewer than 10 chapters must not use chapterMarks", push.chapterMarks)
        assertEquals(9, push.edits.size)

        // Marking 5 already-unread chapters unread does not wake watch() when count < 10.
        val pushesBeforeNoop = account.pushes.size
        val pullsBeforeNoop = account.pulls
        install.mark(false, 10..14, account.nowMillis + 1_000)
        changes.tryEmit(Unit)
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(pushesBeforeNoop, account.pushes.size)
        assertEquals(pullsBeforeNoop, account.pulls)

        // Marking 12 already-unread chapters unread DOES wake watch() and sends 1 list push!
        install.exec("DELETE FROM sync_changes")
        install.mark(false, 1..15, account.nowMillis + 2_000)
        changes.tryEmit(Unit)
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(pushesBeforeNoop + 1, account.pushes.size)
        assertEquals(15, account.pushes.last().chapterMarks?.chapters?.size)
    }

    @Test fun incognitoMarksNeverEnterWholeListAndWaitingListProtectsAgainstOlderPull() = runBlocking {
        val account = FeatureAccount()
        val install = LibraryInstall(account, Random(1), Random(2))
        val incognito = IncognitoSwitch(install.database)
        install.install()
        install.insertNovelWithChapters(25)
        install.engine.sync()

        // Seed a legacy private mark on chapter 10 (left from an older app version).
        install.legacyPrivateMark(10, read = true, firstReadAt = 1_699_000_000_000L)

        // Manually bulk-mark chapters 1..9 and 11..25 read (even while Incognito is ON!).
        account.nowMillis += 5_000
        incognito.set(true)
        install.mark(true, (1..25).filter { it != 10 }, account.nowMillis)
        incognito.set(false)
        install.mirror.seed(install.store)
        val outbox = install.store.transaction { queued(0, 100) }
        val listEdit = outbox.single { it.edit is SyncEdit.PutChapterMarks }.edit as SyncEdit.PutChapterMarks
        assertEquals(24, listEdit.chapters.size)
        assertTrue("Legacy private chapter 10 must never enter PutChapterMarks", listEdit.chapters.none { it.chapterUrl == "/c/10" })

        // While the PutChapterMarks is waiting in outbox, pull an older remote state (read = false) for chapter 1:
        // LibraryMirror.show() must respect the waiting PutChapterMarks and NOT revert chapter 1 to unread!
        val novelId = SyncIds.novelId(17L, "/n/1")
        val ch1Id = SyncIds.chapterId(novelId, "/c/1")
        val remoteUnread = SyncRecord.ChapterState(ch1Id, novelId, "/c/1", read = false, seq = 1, hlc = Hlc(account.nowMillis - 10_000, 0, "dev_other"))
        install.store.transaction { put(remoteUnread, 1) }
        assertEquals("Waiting PutChapterMarks must protect local read=1 from older pull", 1L, install.long("SELECT read FROM chapters WHERE id = 1"))

        // Now sync: chapter 1..9 and 11..25 push in 1 list; chapter 10 stays private and unsent!
        install.engine.sync()
        val ch10Id = SyncIds.chapterId(novelId, "/c/10")
        assertNull("Incognito chapter 10 must never be on service", account.records[RecordRef(RecordKind.CHAPTER_STATE, ch10Id)])
        assertEquals(1L, install.long("SELECT read FROM chapters WHERE id = 10"))
    }

    @Test fun pullNeededReconcilesStoredWinnersWithEmptyDeltaAndMixedChanges() = runBlocking {
        val clock = TestClock()
        // When a pre-pull already brought B's winning marks (201 chapters), pushing A's older
        // unread list gets pullNeeded = true and the follow-up pull returns 0 changes. Android must still
        // show the winning stored marks (201 read), and also handle a mix of already-held + newly-pulled rows.
        val account = FeatureAccount().apply { nowMillis = clock.now }
        val remote = object : SyncRemote by account {
            var forcePullNeeded = false
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
                push(deviceId, clientToken, edits, null, null, null)
            override suspend fun push(
                deviceId: String,
                clientToken: String,
                edits: List<StampedEdit>,
                hiddenLock: StampedHiddenLock?,
                cursor: String?,
                chapterMarks: ChapterMarks?,
            ): PushResponse {
                account.nowMillis = clock.now
                if (chapterMarks != null && forcePullNeeded) {
                    val base = account.push(deviceId, clientToken, edits, hiddenLock, cursor, chapterMarks)
                    val applied = (base.chapterMarks as ChapterMarksResult.Applied).applied
                    return base.copy(
                        cursor = null,
                        chapterMarks = ChapterMarksResult.Applied(
                            ChapterMarksApplied(seqs = applied.seqs, pullNeeded = true),
                        ),
                    )
                }
                return account.push(deviceId, clientToken, edits, hiddenLock, cursor, chapterMarks)
            }
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                account.nowMillis = clock.now
                return account.pull(deviceId, cursor, limit)
            }
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int, blocks: Boolean): PullResponse {
                account.nowMillis = clock.now
                return account.pull(deviceId, cursor, limit, blocks)
            }
        }
        val a = LibraryInstall(remote, Random(1), Random(2), clock = clock)
        val b = LibraryInstall(remote, Random(3), Random(4), clock = clock)
        a.insertNovelWithChapters(205)
        b.insertNovelWithChapters(205)
        a.install(); b.install()
        a.engine.sync(); b.engine.sync(); a.engine.sync()

        a.mark(true, 1..205, account.nowMillis)
        a.engine.sync(); b.engine.sync()
        assertEquals(205L, a.long("SELECT SUM(read) FROM chapters"))

        // A marks 1..205 unread offline while B later marks 1..205 read.
        clock.now += 50
        a.mark(false, 1..205, account.nowMillis + 1_000)
        a.mirror.seed(a.store)
        clock.now += 50
        b.mark(true, 1..205, account.nowMillis + 2_000)
        b.engine.sync()

        // A pre-fetches B's 205 winning read marks while A's unread list waits: sync_chapter_states holds 205 read,
        // chapters keeps A's pending 0 read while the list is still queued.
        a.engine.fetch()
        assertEquals(205L, a.long("SELECT SUM(read) FROM sync_chapter_states"))
        assertEquals(0L, a.long("SELECT SUM(read) FROM chapters"))

        // Now B flips chapters 201..205 unread AFTER A's pre-fetch (so the post-pullNeeded delta has a mixture:
        // 1..200 unchanged in delta, 201..205 newly changed in delta!).
        clock.now += 50
        b.mark(false, 201..205, account.nowMillis + 3_000)
        b.engine.sync()

        remote.forcePullNeeded = true
        a.engine.sync()
        assertEquals(200L, a.long("SELECT SUM(read) FROM sync_chapter_states"))
        assertEquals(200L, a.long("SELECT SUM(read) FROM chapters"))
        assertEquals(0L, a.long("SELECT COUNT(*) FROM sync_outbox"))

        // Second round: pure empty delta after pullNeeded (0 changes returned by follow-up pull).
        clock.now += 50
        a.mark(true, 1..205, account.nowMillis + 4_000)
        a.mirror.seed(a.store)
        clock.now += 50
        b.mark(false, 1..205, account.nowMillis + 5_000)
        b.engine.sync()
        a.engine.fetch()
        assertEquals(0L, a.long("SELECT SUM(read) FROM sync_chapter_states"))
        assertEquals(205L, a.long("SELECT SUM(read) FROM chapters"))

        a.engine.sync()
        assertEquals(0L, a.long("SELECT SUM(read) FROM sync_chapter_states"))
        assertEquals(0L, a.long("SELECT SUM(read) FROM chapters"))
        assertEquals(0L, a.long("SELECT COUNT(*) FROM sync_outbox"))
    }

    @Test fun livePullNeededReconcilesWinningStoredMarksWithEmptyDelta() = runBlocking {
        assumeTrue("GRIMOIRE_SYNC_SERVICE names no service binary", LocalSyncService.binary != null)
        val db = File.createTempFile("pull-needed-live", ".sqlite").also { it.delete() }
        try {
            LocalSyncService.start("packing,chapterMarks,pushCursor,blocks,actions", db).use { service ->
                val wire = HttpSyncRemote(service.endpoint, { service.token }, OkHttpSyncTransport(OkHttpClient()))
                val a = LibraryInstall(wire, Random(1), Random(2))
                val b = LibraryInstall(wire, Random(3), Random(4))
                a.insertNovelWithChapters(201)
                b.insertNovelWithChapters(201)
                a.install(); b.install()
                a.engine.sync()
                assumeTrue("Service binary does not advertise chapterMarks", a.store.transaction { state()?.features?.chapterMarks } == true)
                b.engine.sync(); a.engine.sync()

                a.mark(true, 1..201, System.currentTimeMillis())
                a.engine.sync(); b.engine.sync()
                Thread.sleep(150)
                a.mark(false, 1..201, System.currentTimeMillis())
                a.mirror.seed(a.store)
                Thread.sleep(150)
                b.mark(true, 1..201, System.currentTimeMillis())
                b.engine.sync()

                a.engine.fetch()
                assertEquals(201L, a.long("SELECT SUM(read) FROM sync_chapter_states"))
                assertEquals(0L, a.long("SELECT SUM(read) FROM chapters"))

                a.engine.sync()
                a.engine.sync()
                assertEquals(201L, a.long("SELECT SUM(read) FROM sync_chapter_states"))
                assertEquals(201L, a.long("SELECT SUM(read) FROM chapters"))
                assertEquals(0L, a.long("SELECT COUNT(*) FROM sync_outbox"))
            }
        } finally {
            db.delete()
        }
        Unit
    }

    @Test fun novelEnteringThroughCollectAndSeedDrainsBeyondTwoThousandChaptersAndPlaces() = runBlocking {
        // A pre-existing non-favorite novel with 2,001 read chapters and a 33% place on chapter 2,001
        // must not lose chapters beyond 2,000 when entering sync via collect()/fetch() OR via seed().
        for (viaSeed in listOf(false, true)) {
            val account = FeatureAccount()
            val a = LibraryInstall(account, Random(1), Random(2))
            a.install()
            a.engine.sync()
            // Insert non-favorite novel with 2,001 read chapters + 33% place on 2,001, then favorite it.
            val novel = a.save(NovelEntity(sourceId = 17, url = "/n/1", title = "Long", favorite = false))
            a.database.sql.execute("BEGIN")
            try {
                for (n in 1..2_001) {
                    a.database.sql.execute(
                        "INSERT INTO chapters (novelId, url, name, uploadDate, chapterNumber, read, firstReadAt, readProgress, " +
                            "readAnchorItemIndex, readAnchorItemOffset, downloadStatus, queueOrder, wordCount, locked) " +
                            "VALUES (?, ?, ?, 0, ?, 1, 1699000000000, ?, 0, 0, 0, 0, 0, 0)",
                        listOf(novel, "/c/$n", "Chapter $n", n.toDouble(), if (n == 2_001) 0.33 else 0.0),
                    )
                }
                a.database.sql.execute("COMMIT")
            } catch (t: Throwable) {
                a.database.sql.execute("ROLLBACK")
                throw t
            }
            a.exec("UPDATE novels SET favorite = 1 WHERE id = ?", novel)
            if (viaSeed) {
                a.mirror.seed(a.store)
            } else {
                a.engine.fetch()
            }
            val queued = a.edits()
            val marks = queued.filterIsInstance<SyncEdit.PutChapterMarks>()
            val singles = queued.filterIsInstance<SyncEdit.PutChapterState>()
            assertEquals("viaSeed=$viaSeed must queue 2,000-chapter list", listOf(2_000), marks.map { it.chapters.size })
            val ch2001 = singles.firstOrNull { it.chapterUrl == "/c/2001" }
            assertNotNull("viaSeed=$viaSeed must not drop chapter 2,001", ch2001)
            assertEquals(true, ch2001?.read?.read)
            // The place has its own time, and so its own edit.
            val place = singles.firstNotNullOfOrNull { edit -> edit.progress?.takeIf { edit.chapterUrl == "/c/2001" } }
            assertEquals(0.33, place?.fraction ?: -1.0, 1e-3)
            assertEquals(0L, a.long("SELECT COUNT(*) FROM sync_changes"))
        }
    }

    @Test fun twoTapsAtTheSameTimeKeepSeparateStampsDespiteALaterClockSample() = runBlocking {
        val account = FeatureAccount().apply { nowMillis = System.currentTimeMillis() }
        val a = LibraryInstall(account, Random(1), Random(2))
        a.insertNovelWithChapters(20)
        a.install()
        a.engine.sync()
        val at = System.currentTimeMillis() + 100
        val state = a.sync { checkNotNull(state()) }
        val first = Hlc.stamp(state.time(at), state.deviceId, state.floor, state.lastQueued)
        a.mark(false, 1..10, at, actionAtMillis = at)
        a.mark(false, 11..20, at, actionAtMillis = at)
        // Change both the clock estimate and the observed floor before a fresh mirror collects.
        a.exec("UPDATE sync_state SET serverTime = serverTime + 5000, floor = ?", "${first.wallMillis + 6000}:0:other")
        val edits = SqlSyncStore(a.database, LibraryMirror()).transaction { queued(0, 10) }
        assertEquals(listOf(first, first.after(state.deviceId)), edits.map { it.hlc })
    }

    @Test fun separateSameBooleanActionsKeepDistinctTimestampsAndAskedNotesStaySeparate() = runBlocking {
        // Two separate unread actions with no intervening note must not merge into one list
        // or take the later timestamp, and an ASKED note must stay single with its own timestamp.
        val account = FeatureAccount().apply { nowMillis = System.currentTimeMillis() }
        val a = LibraryInstall(account, Random(1), Random(2))
        a.insertNovelWithChapters(25)
        a.install()
        a.engine.sync()

        val baseNow = System.currentTimeMillis()
        a.mark(false, 1..10, account.nowMillis, actionAtMillis = baseNow)
        a.mark(false, 11..20, account.nowMillis + 100_000, actionAtMillis = baseNow + 100_000)
        // Add an ASKED note on chapter 21 with an older timestamp; it must not sweep into either list.
        a.exec(
            "INSERT INTO sync_changes (kind, localId, field, at, sourceId, url) VALUES ('chapter', 21, 'asked', ?, NULL, NULL)",
            baseNow - 50_000,
        )
        val queued = a.queue()
        val markEntries = queued.filter { it.edit is SyncEdit.PutChapterMarks }
        assertEquals("Two separate unread actions must stay two separate outbox entries", 2, markEntries.size)
        assertEquals(10, (markEntries[0].edit as SyncEdit.PutChapterMarks).chapters.size)
        assertEquals(10, (markEntries[1].edit as SyncEdit.PutChapterMarks).chapters.size)
        assertTrue(
            "First action must keep its earlier stamp (${markEntries[0].hlc} + 50s < ${markEntries[1].hlc})",
            markEntries[0].hlc.wallMillis + 50_000L < markEntries[1].hlc.wallMillis,
        )
    }

    @Test fun firstReadAtSurvivesReadThenUnreadAndNeverSpreadsToOtherChapters() = runBlocking {
        // Read then unread before collection keeps firstReadAt via single edit.
        val account1 = FeatureAccount()
        val a = LibraryInstall(account1, Random(1), Random(2))
        a.insertNovelWithChapters(15)
        a.install()
        a.engine.sync()
        a.mark(true, 1..1, 1_699_000_000_000L)
        a.mark(false, 1..15, 1_699_010_000_000L)
        assertEquals(1_699_000_000_000L, a.long("SELECT firstReadAt FROM chapters WHERE id = 1"))
        a.engine.sync()
        assertEquals(1_699_000_000_000L, a.long("SELECT firstReadAt FROM chapters WHERE id = 1"))
        val novelId = SyncIds.novelId(17L, "/n/1")
        val ch1 = account1.records[RecordRef(RecordKind.CHAPTER_STATE, SyncIds.chapterId(novelId, "/c/1"))] as SyncRecord.ChapterState
        assertEquals(false, ch1.read)
        assertEquals(1_699_000_000_000L, ch1.firstReadAt)

        // Earlier unsent firstReadAt on chapter 1 must NEVER spread to chapters 2..15.
        val account2 = FeatureAccount()
        val b = LibraryInstall(account2, Random(3), Random(4))
        b.insertNovelWithChapters(15)
        b.install()
        b.engine.sync()
        b.mark(true, 2..15, 1_699_010_000_000L)
        b.engine.sync()
        b.mark(true, 1..1, 1_699_000_000_000L)
        b.mark(true, 1..15, 1_699_020_000_000L)
        assertEquals(1_699_010_000_000L, b.long("SELECT firstReadAt FROM chapters WHERE id = 2"))
        b.engine.sync()
        assertEquals(1_699_000_000_000L, b.long("SELECT firstReadAt FROM chapters WHERE id = 1"))
        assertEquals(1_699_010_000_000L, b.long("SELECT firstReadAt FROM chapters WHERE id = 2"))
        val ch2 = account2.records[RecordRef(RecordKind.CHAPTER_STATE, SyncIds.chapterId(novelId, "/c/2"))] as SyncRecord.ChapterState
        assertEquals(1_699_010_000_000L, ch2.firstReadAt)

        // Entering novel with mixed dates + an undated read chapter: undated chapter must not acquire another's date.
        val account3 = FeatureAccount()
        val c = LibraryInstall(account3, Random(5), Random(6))
        c.install(); c.engine.sync()
        val novel = c.save(NovelEntity(sourceId = 17, url = "/n/1", title = "Mixed", favorite = false))
        for (n in 1..15) {
            val date = when (n) {
                1 -> null
                2 -> 1_699_000_000_000L
                else -> 1_699_010_000_000L
            }
            c.database.sql.execute(
                "INSERT INTO chapters (novelId, url, name, uploadDate, chapterNumber, read, firstReadAt, readProgress, " +
                    "readAnchorItemIndex, readAnchorItemOffset, downloadStatus, queueOrder, wordCount, locked) " +
                    "VALUES (?, ?, ?, 0, ?, 1, ?, 0.0, 0, 0, 0, 0, 0, 0)",
                listOf(novel, "/c/$n", "Chapter $n", n.toDouble(), date),
            )
        }
        c.exec("UPDATE novels SET favorite = 1 WHERE id = ?", novel)
        c.engine.sync()
        assertNull("Undated read chapter must not acquire batch date", c.long("SELECT firstReadAt FROM chapters WHERE id = 1"))
        assertEquals(1_699_000_000_000L, c.long("SELECT firstReadAt FROM chapters WHERE id = 2"))
        assertEquals(1_699_010_000_000L, c.long("SELECT firstReadAt FROM chapters WHERE id = 3"))
    }

    @Test fun absentChaptersClearOptimisticReadWithoutStoredRowWhileProtectingPrivateAndNewerEdits() = runBlocking {
        // Absent positions with no stored sync_chapter_states row must clear local optimistic reads,
        // while keeping private Incognito marks and newer queued local edits intact.
        val account = FeatureAccount()
        val remote = object : SyncRemote by account {
            override suspend fun push(
                deviceId: String,
                clientToken: String,
                edits: List<StampedEdit>,
                hiddenLock: StampedHiddenLock?,
                cursor: String?,
                chapterMarks: ChapterMarks?,
            ): PushResponse {
                if (chapterMarks != null) {
                    return PushResponse(
                        results = emptyList(),
                        serverTime = account.nowMillis,
                        chapterMarks = ChapterMarksResult.Applied(
                            ChapterMarksApplied(absent = chapterMarks.chapters.indices.toList()),
                        ),
                        cursor = cursor,
                        features = account.features,
                    )
                }
                return account.push(deviceId, clientToken, edits, hiddenLock, cursor, null)
            }
        }
        val a = LibraryInstall(remote, Random(1), Random(2))
        a.insertNovelWithChapters(12)
        a.install()
        a.engine.sync()

        // Seed a legacy private mark on chapter 1 (onlyHere = 2), mark chapters 2..10 read publicly,
        // and enqueue a list covering 1..10 so an absent response tests legacy private protection (ch 1),
        // newer waiting edit protection (ch 2), and optimistic clear with no stored row (ch 3..10).
        a.legacyPrivateMark(1, read = true, firstReadAt = 1_699_000_000_000L)
        a.exec("UPDATE chapters SET read = 1, firstReadAt = 1699000000000 WHERE id BETWEEN 2 AND 10")
        a.exec("DELETE FROM sync_changes")
        val novelId = SyncIds.novelId(17L, "/n/1")
        a.engine.markChapters(
            novelId = novelId,
            read = true,
            cause = io.grimoire.reading.sync.ReadCause.BULK,
            chapters = (1..10).map { ChapterMark("/c/$it", "Chapter $it", it.toDouble()) },
            firstReadAt = 1_699_000_000_000L,
        )
        val ch2Id = SyncIds.chapterId(novelId, "/c/2")
        // Queue a newer single edit for chapter 2 directly so it remains waiting after the list settles absent.
        a.engine.queue(
            SyncEdit.PutChapterState(
                chapterId = ch2Id, novelId = novelId, chapterUrl = "/c/2",
                read = io.grimoire.reading.sync.ReadIntent(true, io.grimoire.reading.sync.ReadCause.EXPLICIT),
            ),
        )
        a.engine.sync()

        assertEquals("Private Incognito chapter 1 stays read", 1L, a.long("SELECT read FROM chapters WHERE id = 1"))
        assertEquals("Newer edit for chapter 2 stays read", 1L, a.long("SELECT read FROM chapters WHERE id = 2"))
        assertEquals("Absent chapters 3..10 with no stored row are cleared to unread", 0L, a.long("SELECT SUM(read) FROM chapters WHERE id BETWEEN 3 AND 10"))
        assertEquals(0L, a.long("SELECT COUNT(*) FROM sync_chapter_states WHERE chapterUrl IN ('/c/3','/c/4','/c/5','/c/6','/c/7','/c/8','/c/9','/c/10')"))
        assertEquals(0L, a.long("SELECT COUNT(*) FROM sync_outbox"))
    }

    @Test fun promotedRequestKeepsTheTapTimeDespiteANewerUnrelatedChange() = runBlocking {
        val account = FeatureAccount(SyncFeatures()).apply { nowMillis = System.currentTimeMillis() }
        val phone = LibraryInstall(account, Random(1), Random(2))
        phone.insertNovelWithChapters(2)
        phone.install()
        phone.engine.sync()
        val novel = account.records.values.filterIsInstance<SyncRecord.Novel>().single().novelId
        val at = account.nowMillis - 20_000
        phone.mark(false, 1..1, at)
        account.push("other", "other", (1..2).map { n ->
            val url = "/c/$n"
            StampedEdit(
                SyncEdit.PutChapterState(SyncIds.chapterId(novel, url), novel, url, ReadIntent(true, ReadCause.EXPLICIT)),
                Hlc(if (n == 1) at - 10_000 else at + 10_000, 0, "other"),
            )
        })
        phone.engine.fetch()
        val request = phone.queue().single { (it.edit as? SyncEdit.PutChapterState)?.read != null }
        assertEquals("1", request.requestEpoch)
        assertEquals(at, request.queuedWallMillis)
        assertTrue(request.hlc.wallMillis < at + 10_000)
        phone.sync { replace(request.copy(rejection = Rejection.INVALID)) }
        phone.exec("UPDATE chapters SET readProgress = 0.25 WHERE id = 1")
        assertEquals(request.copy(rejection = Rejection.INVALID), phone.queue().single { (it.edit as? SyncEdit.PutChapterState)?.read != null })
    }

    @Test fun splitActionTailOfOneToNineUnchangedUnreadChaptersIsStillSentWithActionStamp() = runBlocking {
        // Marking 2,001 already-unread chapters unread on a 10,000-chapter novel must send
        // both the 2,000-chapter list AND the 1-chapter tail with the action stamp, leaving 0 read_requests.
        val account = FeatureAccount().apply { nowMillis = System.currentTimeMillis() }
        val a = LibraryInstall(account, Random(1), Random(2))
        a.insertNovelWithChapters(10_000)
        a.install()
        a.engine.sync()

        a.mark(false, 1..2_001, account.nowMillis)
        a.mirror.seed(a.store)
        val queued = a.queue()
        assertEquals(2, queued.size)
        assertEquals(2_000, (queued[0].edit as SyncEdit.PutChapterMarks).chapters.size)
        assertEquals(queued[0].hlc, queued[1].hlc)
        val tail = queued[1].edit as SyncEdit.PutChapterState
        assertEquals("/c/2001", tail.chapterUrl)
        assertEquals(false, tail.read?.read)
        assertEquals(0L, a.long("SELECT COUNT(*) FROM read_requests"))

        // Also test a PROGRESS note on chapter 1,995 before an unread action of 2,001 unchanged chapters:
        // progress keeps its own single edit and timestamp while all 2,001 chapters get their unread mark
        // (2,000 in PutChapterMarks + tail chapter 2,001 as a single).
        a.engine.sync()
        a.exec("UPDATE chapters SET readProgress = 0.25 WHERE id = 1995")
        a.mark(false, 1..2_001, account.nowMillis + 5_000)
        a.mirror.seed(a.store)
        val mixedEdits = a.edits()
        val listEdit = mixedEdits.filterIsInstance<SyncEdit.PutChapterMarks>().single()
        assertEquals(2_000, listEdit.chapters.size)
        assertTrue(listEdit.chapters.any { it.chapterUrl == "/c/1995" })
        val singles = mixedEdits.filterIsInstance<SyncEdit.PutChapterState>()
        val ch1995 = singles.single { it.chapterUrl == "/c/1995" }
        assertEquals(0.25, ch1995.progress?.fraction ?: -1.0, 1e-3)
        val ch2001 = singles.single { it.chapterUrl == "/c/2001" }
        assertEquals(false, ch2001.read?.read)
        assertEquals(0L, a.long("SELECT COUNT(*) FROM read_requests"))
    }

    @Test fun statementCountsAndAlternatingRowDecodesStayBounded() = runBlocking {
        // 2,000-chapter seed uses bulk queries (not 12,020 statements), settlement runs in
        // bounded 200-chapter transactions (not one 22,007-statement tx), and 200 alternating marks do not decode O(N^2) rows.
        val account = FeatureAccount().apply { nowMillis = System.currentTimeMillis() }
        val a = LibraryInstall(account, Random(1), Random(2))
        a.insertNovelWithChapters(10_000)
        a.install()
        a.engine.sync()

        var txCount = 0
        var totalCalls = 0
        var maxTxCalls = 0
        var decodedBatchRows = 0
        val countingDb = object : SyncSqlDatabase {
            override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T = a.database.transaction { orig ->
                txCount++
                val before = totalCalls
                val value = block(object : SyncSql {
                    override fun execute(sql: String, args: List<Any?>) {
                        totalCalls++
                        orig.execute(sql, args)
                    }
                    override fun <R> query(sql: String, args: List<Any?>, read: (SyncSqlRow) -> R): List<R> {
                        totalCalls++
                        val res = orig.query(sql, args, read)
                        if (sql.startsWith("SELECT c.id, c.url") && sql.contains("WHERE c.id IN")) decodedBatchRows += res.size
                        return res
                    }
                })
                maxTxCalls = maxOf(maxTxCalls, totalCalls - before)
                value
            }
        }
        val store = SqlSyncStore(countingDb, a.mirror)
        val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0"), store, account)

        a.mark(false, 1..2_000, account.nowMillis)
        a.mirror.seed(store)
        assertTrue("2,000-chapter seed must stay under 150 SQL statements (was $totalCalls)", totalCalls <= 150)

        val txBeforeSync = txCount
        maxTxCalls = 0
        engine.sync()
        val syncTxs = txCount - txBeforeSync
        assertTrue("2,000-chapter settle must chunk into >= 10 bounded transactions (was $syncTxs)", syncTxs >= 10)
        assertTrue("No single settle transaction may monopolize DB (> 1500 statements; max was $maxTxCalls)", maxTxCalls <= 1_500)

        decodedBatchRows = 0
        for (i in 1..200) a.mark(i % 2 == 0, i..i, account.nowMillis + i)
        a.mirror.seed(store)
        assertTrue("200 alternating marks must not quadratically decode chapter rows (decoded $decodedBatchRows)", decodedBatchRows <= 400)

        decodedBatchRows = 0
        a.exec("UPDATE chapters SET read = 1 - read WHERE id <= 200")
        a.mirror.seed(store)
        assertTrue("200 raw SQL alternating flips must not quadratically decode chapter rows (decoded $decodedBatchRows)", decodedBatchRows <= 400)

        // 2,000 chapters read then immediately unread before collection: every chapter preserves firstReadAt
        // as singles in bounded seed transactions (<= 1,500 SQL calls per transaction).
        val account2 = FeatureAccount().apply { nowMillis = System.currentTimeMillis() }
        val b = LibraryInstall(account2, Random(3), Random(4))
        b.insertNovelWithChapters(10_000)
        b.install()
        b.engine.sync()
        b.mark(true, 1..2_000, account2.nowMillis)
        b.mark(false, 1..2_000, account2.nowMillis + 1_000)
        var maxReadUnreadCalls = 0
        var readUnreadTxs = 0
        val countingDb2 = object : SyncSqlDatabase {
            override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T = b.database.transaction { orig ->
                var calls = 0
                val res = block(object : SyncSql {
                    override fun execute(sql: String, args: List<Any?>) { calls++; orig.execute(sql, args) }
                    override fun <R> query(sql: String, args: List<Any?>, read: (SyncSqlRow) -> R): List<R> {
                        calls++
                        return orig.query(sql, args, read)
                    }
                })
                readUnreadTxs++
                maxReadUnreadCalls = maxOf(maxReadUnreadCalls, calls)
                res
            }
        }
        b.mirror.seed(SqlSyncStore(countingDb2, b.mirror))
        assertTrue("Read-then-unread 2,000 singles must stay bounded (max=$maxReadUnreadCalls, txs=$readUnreadTxs)", maxReadUnreadCalls <= 1_500)
        assertEquals(2_000L, b.long("SELECT COUNT(*) FROM sync_outbox"))
        assertTrue("Must span >= 10 bounded transactions (was $readUnreadTxs)", readUnreadTxs >= 10)

        // The same workload can arrive while the engine is already running.
        b.mark(true, 2_001..4_000, account2.nowMillis + 2_000)
        b.mark(false, 2_001..4_000, account2.nowMillis + 3_000)
        readUnreadTxs = 0
        maxReadUnreadCalls = 0
        var calls = 0
        SqlSyncStore(countingDb2, b.mirror).transaction {
            calls++
            assertEquals(4_000, queued(0, 4_001).size)
        }
        assertEquals(1, calls)
        assertEquals(4_000L, b.long("SELECT COUNT(*) FROM sync_outbox"))
        assertTrue("Collection during sync used $readUnreadTxs transactions", readUnreadTxs >= 10)
        assertTrue("Collection ran $maxReadUnreadCalls statements in one transaction", maxReadUnreadCalls <= 1_500)
    }

    @Test fun privateMarkMadeAfterPendingPublicNoteAndPrivateDatedChapterInEnteringNovelStayLocal() = runBlocking {
        // (a) Public note pending on ch 10, then legacy private row restored on ch 10 before
        // collection inside a matching 20-chapter run -> ch 10 excluded from list and never sent;
        // (b) entering novel with a legacy private dated chapter (onlyHere = 2) -> private chapter & date never sent.
        val account = FeatureAccount().apply { nowMillis = System.currentTimeMillis() }
        val a = LibraryInstall(account, Random(1), Random(2))
        a.insertNovelWithChapters(20)
        a.install()
        a.engine.sync()

        // (a) Mark 1..20 read publicly (action pending), then restore a legacy private mark on ch 10.
        a.mark(true, 1..20, 1_699_050_000_000L)
        a.legacyPrivateMark(10, read = false, firstReadAt = null, onlyHere = 1)
        a.mirror.seed(a.store)
        val outbox = a.edits()
        val listEdit = outbox.single { it is SyncEdit.PutChapterMarks } as SyncEdit.PutChapterMarks
        assertEquals(19, listEdit.chapters.size)
        assertTrue("Legacy private chapter 10 must not enter list", listEdit.chapters.none { it.chapterUrl == "/c/10" })
        assertTrue(outbox.filterIsInstance<SyncEdit.PutChapterState>().none { it.chapterUrl == "/c/10" })

        // (b) Entering novel with a legacy private dated chapter (onlyHere = 2) alongside 14 public dated chapters.
        val account2 = FeatureAccount()
        val b = LibraryInstall(account2, Random(3), Random(4))
        b.install(); b.engine.sync()
        val novel = b.save(NovelEntity(sourceId = 17, url = "/n/1", title = "EnterPriv", favorite = false))
        for (n in 1..15) {
            b.save(ChapterEntity(novelId = novel, url = "/c/$n", name = "Chapter $n", chapterNumber = n.toFloat()))
        }
        b.legacyPrivateMark(5, read = true, firstReadAt = 1_699_000_000_000L)
        for (n in 1..15) {
            if (n != 5) b.exec("UPDATE chapters SET read = 1, firstReadAt = 1699050000000 WHERE id = ?", n.toLong())
        }
        b.exec("UPDATE novels SET favorite = 1 WHERE id = ?", novel)
        b.engine.sync()

        val novelId = SyncIds.novelId(17L, "/n/1")
        assertNull("Private dated chapter 5 must never be uploaded", account2.records[RecordRef(RecordKind.CHAPTER_STATE, SyncIds.chapterId(novelId, "/c/5"))])
        val ch1 = account2.records[RecordRef(RecordKind.CHAPTER_STATE, SyncIds.chapterId(novelId, "/c/1"))] as SyncRecord.ChapterState
        assertEquals("Private chapter 5's earlier date must never leak onto public chapters", 1_699_050_000_000L, ch1.firstReadAt)
    }

    @Test fun livePullNeededMixedDeltaPreservesLaterPrivateIncognitoMark() = runBlocking {
        // Live service check: mixed pullNeeded answer must NEVER release a later Incognito mark
        // by projecting stale pre-pull cached rows before the required pull fetches the real results.
        assumeTrue("GRIMOIRE_SYNC_SERVICE names no sync service", LocalSyncService.binary != null)
        val dbFile = File.createTempFile("grimoire-pullneeded-priv-", ".sqlite").also { it.delete() }
        try {
            LocalSyncService.start(features = "packing,chapterMarks,pushCursor,blocks,actions", dbFile = dbFile).use { svc ->
                val client = OkHttpClient()
                val wire = HttpSyncRemote(svc.endpoint, { svc.token }, OkHttpSyncTransport(client))
                var sawPullNeeded = false
                val observed = object : SyncRemote by wire {
                    override suspend fun push(
                        deviceId: String,
                        clientToken: String,
                        edits: List<StampedEdit>,
                        hiddenLock: StampedHiddenLock?,
                        cursor: String?,
                        chapterMarks: ChapterMarks?,
                    ): PushResponse {
                        val r = wire.push(deviceId, clientToken, edits, hiddenLock, cursor, chapterMarks)
                        if ((r.chapterMarks as? ChapterMarksResult.Applied)?.applied?.pullNeeded == true) sawPullNeeded = true
                        return r
                    }
                }
                val a = LibraryInstall(observed, Random(1), Random(2))
                val b = LibraryInstall(wire, Random(3), Random(4))
                a.insertNovelWithChapters(202)
                b.insertNovelWithChapters(202)
                a.install(); b.install()
                a.engine.sync(); b.engine.sync(); a.engine.sync()
                assumeTrue("Service build does not advertise chapterMarks", a.store.transaction { state()?.features?.chapterMarks == true })

                a.mark(false, 1..202, System.currentTimeMillis())
                a.engine.sync()
                b.engine.sync()
                assertEquals(202L, a.long("SELECT COUNT(*) FROM sync_chapter_states WHERE read = 0"))

                Thread.sleep(150)
                a.mark(true, 1..202, System.currentTimeMillis())
                a.mirror.seed(a.store)
                a.legacyPrivateMark(202, read = false, firstReadAt = null, onlyHere = 1)
                assertEquals(1L, a.long("SELECT COUNT(*) FROM read_requests WHERE chapterId = 202 AND onlyHere > 0"))

                Thread.sleep(150)
                b.mark(false, 1..201, System.currentTimeMillis())
                b.engine.sync()

                sawPullNeeded = false
                a.engine.sync()
                assertTrue("Expected pullNeeded on mixed 201-losing + 1-winning push", sawPullNeeded)
                assertEquals("Cloud holds public read = 1 for chapter 202", 1L, a.long("SELECT read FROM sync_chapter_states WHERE chapterUrl = '/c/202'"))
                assertEquals("Local chapter 202 must keep private unread = 0", 0L, a.long("SELECT read FROM chapters WHERE id = 202"))
                assertEquals("Private onlyHere protection on chapter 202 must survive pullNeeded", 1L, a.long("SELECT COUNT(*) FROM read_requests WHERE chapterId = 202 AND onlyHere > 0"))
            }
        } finally {
            dbFile.delete()
            File(dbFile.path + "-wal").delete()
            File(dbFile.path + "-shm").delete()
        }
    }

    @Test fun accountRestoreDropsPromotedUnchangedRequestsAndChunk0RestartDoesNotRepeatReset() = runBlocking {
        // (a) Unchanged unread requests promoted into a whole-list before an account restore MUST be
        // invalidated on epoch change, matching feature-off behavior.
        for (feature in listOf(false, true)) {
            val account = FeatureAccount(SyncFeatures(chapterMarks = feature)).apply { nowMillis = System.currentTimeMillis() }
            val a = LibraryInstall(account, Random(1), Random(2))
            a.insertNovelWithChapters(10)
            a.install()
            a.engine.sync()
            a.mark(false, 1..10, account.nowMillis)

            val novel = account.records.values.filterIsInstance<SyncRecord.Novel>().single()
            val oldStamp = Hlc(account.nowMillis - 30_000, 0, "other")
            val restoredReads = (1..10).map { i ->
                StampedEdit(
                    SyncEdit.PutChapterState(
                        SyncIds.chapterId(novel.novelId, "/c/$i"), novel.novelId, "/c/$i",
                        ReadIntent(true, ReadCause.EXPLICIT),
                    ),
                    oldStamp,
                )
            }
            account.push("other", "snapshot", restoredReads)
            val restoredRemote = object : SyncRemote by account {
                override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                    if (cursor?.startsWith("c1.1.") == true) throw SyncRemoteException(RemoteFailure.CURSOR_EXPIRED)
                    val page = account.pull(deviceId, cursor, limit)
                    return page.copy(cursor = page.cursor.replace("c1.1.", "c1.2."))
                }
            }
            val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1"), a.store, restoredRemote)
            engine.fetch()
            engine.sync()
            val readCount = account.records.values.filterIsInstance<SyncRecord.ChapterState>().count { it.read }
            assertEquals("Restore must win with chapterMarks=$feature", 10, readCount)
        }

        // (b) Restarting after chunk 0 of an epoch-2 block scan must NOT run accountReset() a second time
        // or wipe a post-reset request on chapter 401.
        class Cut : RuntimeException()
        for (kill in listOf(false, true)) {
            val account = FeatureAccount().apply { nowMillis = System.currentTimeMillis() }
            val a = LibraryInstall(account, Random(1), Random(2))
            a.insertNovelWithChapters(401)
            a.install()
            a.engine.sync()
            val novel = account.records.values.filterIsInstance<SyncRecord.Novel>().single()
            val at = System.currentTimeMillis()
            val old = Hlc(at - 30_000L, 1, "other")
            var rerequested = false
            val remote = object : SyncRemote by account {
                override suspend fun pull(deviceId: String, cursor: String?, limit: Int, blocks: Boolean): PullResponse {
                    if (cursor?.startsWith("c1.1.") == true) throw SyncRemoteException(RemoteFailure.CURSOR_EXPIRED)
                    if (cursor != null) return PullResponse(emptyList(), cursor, true, at, features = account.features)
                    val rows = (1..401).map { ChapterBlockRow(chapterUrl = "/c/$it") }
                    return PullResponse(
                        listOf(novel), "c1.2.402", true, at,
                        blocks = listOf(ChapterBlock(novel.novelId, 402, true, old, chapters = rows)),
                        features = account.features,
                    )
                }
            }
            val db = object : SyncSqlDatabase {
                override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T {
                    val value = a.database.transaction(block)
                    if (!rerequested && a.long("SELECT scanDirty FROM sync_state") == 1L) {
                        rerequested = true
                        a.mark(false, 401..401, System.currentTimeMillis())
                        if (kill) throw Cut()
                    }
                    return value
                }
            }
            val device = SyncDevice(SyncDevice.Platform.ANDROID, "1")
            try {
                SyncEngine("owner", device, SqlSyncStore(db, a.mirror), remote).fetch()
            } catch (_: Cut) {
                SyncEngine("owner", device, SqlSyncStore(a.database, LibraryMirror()), remote).fetch()
            }
            assertTrue(rerequested)
            assertEquals("Post-reset request on chapter 401 must survive kill=$kill", 0L, a.long("SELECT read FROM chapters WHERE id = 401"))
        }
    }

    @Test fun noopMarkWithFeaturesOffNeverShiftsProgressAndBulkMarkKeepsProgressTimestampSeparate() = runBlocking {
        val clock = TestClock()
        // (a) Features OFF: no-op unread mark on chapter 1 must not shift its earlier 45% progress timestamp.
        val accountOff = FeatureAccount(SyncFeatures()).apply { nowMillis = clock.now }
        val a = LibraryInstall(accountOff, Random(1), Random(2), clock = clock)
        a.insertNovelWithChapters(2)
        a.install()
        a.engine.sync()
        a.exec("UPDATE chapters SET readProgress = 0.45")
        clock.now += 250
        a.mark(false, 1..1, clock.now)
        val places = a.queue().associateBy { (it.edit as SyncEdit.PutChapterState).chapterUrl }
        assertEquals(2, places.size)
        val before = places.getValue("/c/2").hlc.wallMillis
        val after = places.getValue("/c/1").hlc.wallMillis
        assertEquals("No-op mark with features off must not change earlier progress timestamp", before, after)
        val otherTime = before + 100
        accountOff.nowMillis += 500
        val novel = SyncIds.novelId(17L, "/n/1")
        val later = (1..2).map { i ->
            StampedEdit(
                SyncEdit.PutChapterState(SyncIds.chapterId(novel, "/c/$i"), novel, "/c/$i", progress = ChapterProgress(0.65)),
                Hlc(otherTime, 0, "other"),
            )
        }
        accountOff.push("other", "other", later)
        a.engine.sync()
        for (edit in later) {
            val fraction = (accountOff.records[edit.edit.target] as SyncRecord.ChapterState).progress?.fraction
            assertEquals(0.65, fraction ?: -1.0, 1e-5)
        }

        // (b) Features ON: later progress after bulk unread keeps its later timestamp and beats competing 55%.
        val accountOn = FeatureAccount().apply { nowMillis = clock.now }
        val b = LibraryInstall(accountOn, Random(1), Random(2), clock = clock)
        b.insertNovelWithChapters(15)
        b.install()
        b.engine.sync()
        b.mark(false, 1..15, accountOn.nowMillis)
        b.exec("UPDATE chapters SET readProgress = 0.65 WHERE id = 15")
        b.exec("UPDATE sync_changes SET at = at + 3500 WHERE field = 'progress' AND localId = 15")
        val edits = b.queue()
        val action = edits.single { it.edit is SyncEdit.PutChapterMarks }
        val progress = edits.single { (it.edit as? SyncEdit.PutChapterState)?.progress != null }
        val remoteTime = action.hlc.wallMillis + 1_500
        val other = SyncEdit.PutChapterState(SyncIds.chapterId(novel, "/c/15"), novel, "/c/15", progress = ChapterProgress(0.55))
        accountOn.push("other", "other", listOf(StampedEdit(other, Hlc(remoteTime, 0, "other"))))
        accountOn.nowMillis += 5_000
        b.engine.sync()
        val held = (accountOn.records[other.target] as SyncRecord.ChapterState).progress?.fraction
        assertEquals("Later progress (0.65 at +3.5s) must beat competing 0.55 at +1.5s", 0.65, held ?: -1.0, 1e-5)

        // (c) Features ON: earlier progress BEFORE bulk unread keeps its earlier timestamp (never pulled forward).
        val accountPre = FeatureAccount().apply { nowMillis = clock.now }
        val c = LibraryInstall(accountPre, Random(1), Random(2), clock = clock)
        c.insertNovelWithChapters(15)
        c.install()
        c.engine.sync()
        val base = clock.now
        c.exec("UPDATE chapters SET readProgress = 0.45 WHERE id = 15")
        c.exec("UPDATE sync_changes SET at = ? WHERE field = 'progress' AND localId = 15", base)
        c.mark(false, 1..15, accountPre.nowMillis, actionAtMillis = base + 3_500)
        val cQueue = c.queue()
        val cProg = cQueue.single { (it.edit as? SyncEdit.PutChapterState)?.progress != null }
        val cMark = cQueue.single { it.edit is SyncEdit.PutChapterMarks }
        assertTrue("Earlier progress must stay strictly before later bulk mark", cProg.hlc.wallMillis + 2_000 < cMark.hlc.wallMillis)
    }

    @Test fun placeArrivingDuringSettlementAndMovedTailAfterKillAndOverlappingRequests() = runBlocking {
        class Cut : RuntimeException()

        // (a) Place saved between settlement chunks of a 401-chapter list waits for look() and keeps 85% offer.
        for (kill in listOf(false, true)) {
            val account = FeatureAccount().apply { nowMillis = System.currentTimeMillis() }
            val a = LibraryInstall(account, Random(1), Random(2))
            a.insertNovelWithChapters(402)
            a.install()
            a.engine.sync()
            val novelId = SyncIds.novelId(17L, "/n/1")
            val other = SyncEdit.PutChapterState(SyncIds.chapterId(novelId, "/c/402"), novelId, "/c/402", progress = ChapterProgress(0.85))
            account.push("other", "other", listOf(StampedEdit(other, Hlc(account.nowMillis - 100, 0, "other"))))
            a.mark(true, 1..401, account.nowMillis)
            a.mirror.seed(a.store)
            var arrived = false
            val receipts = HashMap<String, PushResponse>()
            val remote = object : SyncRemote by account {
                override suspend fun push(
                    deviceId: String,
                    clientToken: String,
                    edits: List<StampedEdit>,
                    hiddenLock: StampedHiddenLock?,
                    cursor: String?,
                    chapterMarks: ChapterMarks?,
                ): PushResponse = receipts[clientToken] ?: account.push(deviceId, clientToken, edits, hiddenLock, cursor, chapterMarks).also {
                    receipts[clientToken] = it
                }
                override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
                    push(deviceId, clientToken, edits, null, null, null)
            }
            val db = object : SyncSqlDatabase {
                override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T {
                    val v = a.database.transaction(block)
                    if (!arrived && a.long("SELECT COUNT(*) FROM sync_chapter_states") == 200L) {
                        arrived = true
                        a.exec("UPDATE chapters SET readProgress = 0.45 WHERE id = 402")
                        if (kill) throw Cut()
                    }
                    return v
                }
            }
            val device = SyncDevice(SyncDevice.Platform.ANDROID, "1")
            try {
                SyncEngine("owner", device, SqlSyncStore(db, a.mirror), remote).sync()
            } catch (_: Cut) {
                SyncEngine("owner", device, SqlSyncStore(a.database, LibraryMirror()), remote).sync()
            }
            assertTrue(arrived)
            assertEquals("85% offer must be kept for kill=$kill", 1L, a.long("SELECT COUNT(*) FROM kept_places WHERE chapterId = 402 AND ABS(fraction - 0.85) < 0.00001"))
            assertEquals(0.45, (account.records[other.target] as SyncRecord.ChapterState).progress?.fraction ?: -1.0, 1e-5)
        }

        // (b) Split 2,001 action with moved tail survives crash after commit 1 without dropping chapter 2,001 unread!
        for (kill in listOf(false, true)) {
            val account = FeatureAccount().apply { nowMillis = System.currentTimeMillis() }
            val a = LibraryInstall(account, Random(1), Random(2))
            a.insertNovelWithChapters(2_002)
            a.install()
            a.engine.sync()
            val base = System.currentTimeMillis()
            a.mark(false, 1..2_001, account.nowMillis, actionAtMillis = base)
            a.mark(true, 2_002..2_002, account.nowMillis + 100)
            a.exec("UPDATE chapters SET readProgress = 0.25 WHERE id = 2001")
            var commits = 0
            val db = object : SyncSqlDatabase {
                override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T {
                    val v = a.database.transaction(block)
                    if (kill && ++commits == 1) throw Cut()
                    return v
                }
            }
            try {
                a.mirror.seed(SqlSyncStore(db, a.mirror))
            } catch (_: Cut) {
                val fresh = LibraryMirror()
                fresh.seed(SqlSyncStore(a.database, fresh))
            }
            val ch2001Edits = a.edits().filterIsInstance<SyncEdit.PutChapterState>().filter { it.chapterUrl == "/c/2001" }
            assertTrue("Chapter 2,001 unread must survive kill=$kill: $ch2001Edits", ch2001Edits.any { it.read?.read == false })
            assertTrue("Chapter 2,001 progress 0.25 must survive kill=$kill: $ch2001Edits", ch2001Edits.any { it.progress?.fraction != null && kotlin.math.abs(it.progress!!.fraction - 0.25) < 1e-3 })
        }

        // (c) Overlapping 10-chapter unread + 1-chapter read still names all 10 chapters (never shrinks to 9 no-ops).
        val account = FeatureAccount().apply { nowMillis = System.currentTimeMillis() }
        val a = LibraryInstall(account, Random(1), Random(2))
        a.insertNovelWithChapters(10)
        a.install()
        a.engine.sync()
        a.mark(false, 1..10, account.nowMillis)
        a.mark(true, 1..1, account.nowMillis + 100)
        val edits = a.edits()
        val marked = edits.flatMap { edit ->
            when (edit) {
                is SyncEdit.PutChapterState -> listOfNotNull(edit.read?.let { edit.chapterUrl to it.read })
                is SyncEdit.PutChapterMarks -> edit.chapters.map { it.chapterUrl to edit.read }
                else -> emptyList()
            }
        }
        // The changed single owns chapter 1 now. Keeping its request too could send it twice.
        assertEquals(10, marked.size)
        assertEquals((1..10).associate { "/c/$it" to (it == 1) }, marked.toMap())
        assertEquals(0L, a.long("SELECT COUNT(*) FROM read_requests WHERE chapterId BETWEEN 1 AND 10"))
    }

    @Test fun wholeListRecoversIdempotentlyFromCrashAtEveryCommitBoundary() = runBlocking {
        class Cut : RuntimeException()
        var totalCommits = 0
        var cut = 0
        do {
            val account = FeatureAccount().apply { nowMillis = System.currentTimeMillis() }
            val receipts = HashMap<String, Pair<Pair<List<StampedEdit>, ChapterMarks?>, PushResponse>>()
            val remote = object : SyncRemote by account {
                override suspend fun push(
                    deviceId: String,
                    clientToken: String,
                    edits: List<StampedEdit>,
                    hiddenLock: StampedHiddenLock?,
                    cursor: String?,
                    chapterMarks: ChapterMarks?,
                ): PushResponse {
                    receipts[clientToken]?.let { (prevReq, prevResp) ->
                        assertEquals("Replayed token must carry identical payload at cut=$cut", prevReq, edits to chapterMarks)
                        return prevResp
                    }
                    return account.push(deviceId, clientToken, edits, hiddenLock, cursor, chapterMarks).also {
                        receipts[clientToken] = (edits to chapterMarks) to it
                    }
                }
                override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
                    push(deviceId, clientToken, edits, null, null, null)
            }
            val a = LibraryInstall(remote, Random(1), Random(2))
            a.insertNovelWithChapters(401)
            a.install()
            a.engine.sync()
            a.mark(true, 1..401, account.nowMillis)

            var commits = 0
            val cutDb = object : SyncSqlDatabase {
                override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T {
                    val value = a.database.transaction(block)
                    if (++commits == cut) throw Cut()
                    return value
                }
            }
            val device = SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0")
            try {
                val store = SqlSyncStore(cutDb, a.mirror)
                a.mirror.seed(store)
                SyncEngine("owner", device, store, remote, random = Random(311)).sync()
                if (cut == 0) totalCommits = commits else fail("Missed cut $cut/$totalCommits")
            } catch (_: Cut) {
                val written = a.long("SELECT COUNT(*) FROM sync_chapter_states")
                val cursor = a.text("SELECT cursor FROM sync_state")
                if (written in 1L..400L) {
                    assertEquals("Intermediate settle cut=$cut must hold old cursor", "c1.1.1", cursor)
                    assertEquals("Intermediate settle cut=$cut must keep frozen outbox token", 1L, a.long("SELECT COUNT(*) FROM sync_outbox WHERE batch IS NOT NULL"))
                }
                val freshMirror = LibraryMirror()
                freshMirror.install(a.database.sql)
                val freshStore = SqlSyncStore(a.database, freshMirror)
                freshMirror.seed(freshStore)
                SyncEngine("owner", device, freshStore, remote, random = Random(440)).sync()
            }

            assertEquals("cut=$cut library reads", 401L, a.long("SELECT SUM(read) FROM chapters"))
            assertEquals("cut=$cut stored reads", 401L, a.long("SELECT SUM(read) FROM sync_chapter_states"))
            assertEquals("cut=$cut remote reads", 401, account.records.values.filterIsInstance<SyncRecord.ChapterState>().count { it.read })
            assertEquals("cut=$cut outbox empty", 0L, a.long("SELECT COUNT(*) FROM sync_outbox"))
            assertEquals("cut=$cut mark actions empty", 0L, a.long("SELECT COUNT(*) FROM sync_mark_actions"))
            assertEquals("cut=$cut exactly one distinct chapterMarks push applied", 1, account.pushes.count { it.chapterMarks != null })
            assertEquals("cut=$cut final cursor", "c1.1.402", a.text("SELECT cursor FROM sync_state"))
            cut++
        } while (cut <= totalCommits)
        assertTrue("Expected >= 5 commit boundaries for 401-chapter list (was $totalCommits)", totalCommits >= 5)
    }
}
