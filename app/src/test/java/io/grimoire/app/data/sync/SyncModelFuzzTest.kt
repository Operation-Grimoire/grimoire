package io.grimoire.app.data.sync

import io.grimoire.app.data.local.dao.REQUEST_READ
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.ChapterBlock
import io.grimoire.reading.sync.ChapterBlockRow
import io.grimoire.reading.sync.ChapterMarks
import io.grimoire.reading.sync.ChapterMarksApplied
import io.grimoire.reading.sync.ChapterMarksResult
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.EditResult
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.Membership
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.ReadCause
import io.grimoire.reading.sync.ReadIntent
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.RecordRef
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
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs

/**
 * Randomized model-based test exercising 3 real Android SQLite installations sharing a controlled
 * sync service across bulk marks (including unchanged and overlapping marks), reading places,
 * private (Incognito) marks, first-read dates, account restores (epoch resets), feature switches
 * flipping ON/OFF, `pullNeeded` mixed/empty deltas, block pulls, and simulated crashes/restarts at
 * arbitrary SQLite commit boundaries.
 *
 * Runs a fixed set of seeds by default; set `-Dsync.fuzz.seeds=100` to run a wider local sweep.
 */
class SyncModelFuzzTest {
    private class SimulatedCrash : RuntimeException()

    /**
     * Controlled sync service implementing v3 contract rules: field-group HLC merge, whole-list
     * `chapterMarks` with `pullNeeded` + idempotent token receipts, `blocks`, `pushCursor`,
     * feature toggling, and account restores (epoch bumps with older snapshot stamps).
     */
    internal class ModelService(
        var nowMillis: Long,
        var features: SyncFeatures = SyncFeatures(chapterMarks = true, pushCursor = true, blocks = true),
        var maxReturnedRecords: Int = 8,
    ) : SyncRemote {
        var beforePull: (() -> Unit)? = null
        var epoch: Long = 1L
        var seq: Long = 0L
        val records = LinkedHashMap<RecordRef, SyncRecord>()
        private val stamps = HashMap<Pair<RecordRef, String>, Hlc>()
        private val addedFrom = HashMap<RecordRef, Long>()
        private val receipts = HashMap<String, PushResponse>()

        private fun newer(ref: RecordRef, field: String, hlc: Hlc): Boolean =
            (stamps[ref to field]?.let { it < hlc } != false).also { if (it) stamps[ref to field] = hlc }

        /** The title and number go together, by their own stamp, and not with an edit that lost everything else. */
        private fun label(old: SyncRecord.ChapterState?, ref: RecordRef, title: String?, number: Double?, hlc: Hlc, lost: Boolean): Pair<String?, Double?> =
            if ((title != null || number != null) && !lost && newer(ref, "label", hlc)) title to number else old?.chapterTitle to old?.chapterNumber

        fun restoreSnapshot(
            novelId: String,
            chapterReads: Map<Int, Boolean?>,
            oldStampMillis: Long,
        ) {
            epoch++
            receipts.clear()
            val oldHlc = Hlc(oldStampMillis, 0, "restore_$epoch")
            for ((num, read) in chapterReads) {
                val url = "/c/$num"
                val id = SyncIds.chapterId(novelId, url)
                val ref = RecordRef(RecordKind.CHAPTER_STATE, id)
                if (read == null) {
                    records.remove(ref)
                    stamps.remove(ref to "read")
                    stamps.remove(ref to "progress")
                    continue
                }
                val old = records[ref] as? SyncRecord.ChapterState
                val restored = SyncRecord.ChapterState(
                    chapterId = id,
                    novelId = novelId,
                    chapterUrl = url,
                    read = read,
                    firstReadAt = if (read) (old?.firstReadAt ?: oldStampMillis) else null,
                    progress = old?.progress,
                    seq = ++seq,
                    hlc = oldHlc,
                )
                records[ref] = restored
                stamps[ref to "read"] = oldHlc
                if (old?.progress != null) stamps[ref to "progress"] = oldHlc
            }
        }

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
            receipts[clientToken]?.let { cached ->
                return cached.copy(features = features)
            }
            val headBefore = seq
            val response = if (chapterMarks != null) {
                if (!features.chapterMarks) {
                    throw SyncRemoteException(RemoteFailure.INVALID, "chapterMarks disabled")
                }
                val firstSeq = seq + 1
                val differing = ArrayList<SyncRecord.ChapterState>()
                for (mark in chapterMarks.chapters) {
                    val id = SyncIds.chapterId(chapterMarks.novelId, mark.chapterUrl)
                    val ref = RecordRef(RecordKind.CHAPTER_STATE, id)
                    val old = records[ref] as? SyncRecord.ChapterState
                    val readWon = newer(ref, "read", chapterMarks.hlc)
                    val nextRead = if (readWon) chapterMarks.read else old!!.read
                    val nextFirst = listOfNotNull(old?.firstReadAt, chapterMarks.firstReadAt).minOrNull()
                    val (nextTitle, nextNumber) = label(
                        old, ref, mark.chapterTitle, mark.chapterNumber, chapterMarks.hlc,
                        lost = old != null && !readWon && old.read != chapterMarks.read && nextFirst == old.firstReadAt,
                    )
                    val changedOnServer = old == null || readWon || nextFirst != old.firstReadAt ||
                        nextTitle != old.chapterTitle || nextNumber != old.chapterNumber
                    val latestHlc = if (changedOnServer) checkNotNull(Hlc.newest(old?.hlc, chapterMarks.hlc)) else old!!.hlc
                    val stored = SyncRecord.ChapterState(
                        chapterId = id,
                        novelId = chapterMarks.novelId,
                        chapterUrl = mark.chapterUrl,
                        read = nextRead,
                        firstReadAt = nextFirst,
                        progress = old?.progress,
                        seq = if (changedOnServer) ++seq else old!!.seq,
                        hlc = latestHlc,
                        chapterTitle = nextTitle,
                        chapterNumber = nextNumber,
                    )
                    records[ref] = stored
                    if (!readWon || stored.hlc > chapterMarks.hlc || stored.progress != null ||
                        (chapterMarks.firstReadAt != null && stored.firstReadAt != chapterMarks.firstReadAt)
                    ) {
                        differing += stored
                    }
                }
                val pullNeeded = differing.size > maxReturnedRecords
                val returnedCursor = if (features.pushCursor && !pullNeeded && cursor == "c1.$epoch.$headBefore") {
                    "c1.$epoch.$seq"
                } else null
                PushResponse(
                    results = emptyList(),
                    serverTime = nowMillis,
                    cursor = returnedCursor,
                    chapterMarks = ChapterMarksResult.Applied(
                        ChapterMarksApplied(
                            seqs = if (seq >= firstSeq) SeqRange(firstSeq, seq) else null,
                            records = if (pullNeeded) emptyList() else differing,
                            pullNeeded = pullNeeded,
                        ),
                    ),
                    features = features,
                )
            } else {
                val results = edits.map { stamped ->
                    val rec: SyncRecord = when (val e = stamped.edit) {
                        is SyncEdit.PutNovel -> {
                            val old = records[e.target] as? SyncRecord.Novel
                            // As on the service: a choice counts when it was made knowing the last one, and a removal
                            // also when it was made knowing what the last add knew.
                            val choice = e.membership?.takeIf { it.inLibrary != (old?.inLibrary ?: false) }?.takeIf {
                                it.baseRevision >= (old?.membershipRevision ?: 0L) || !it.inLibrary && it.baseRevision >= (addedFrom[e.target] ?: 0L)
                            }
                            if (choice?.inLibrary == true) addedFrom[e.target] = choice.baseRevision
                            val rev = (old?.membershipRevision ?: 0L) + if (choice != null) 1 else 0
                            SyncRecord.Novel(
                                e.novelId, e.sourceId, e.novelUrl,
                                choice?.inLibrary ?: old?.inLibrary ?: false, rev,
                                e.snapshot ?: old?.snapshot, e.overrides ?: old?.overrides,
                                old?.categoryId, old?.rating, ++seq, checkNotNull(Hlc.newest(old?.hlc, stamped.hlc)),
                            )
                        }
                        is SyncEdit.PutCategory -> SyncRecord.Category(
                            e.categoryId, e.name ?: "Cat", e.order ?: 0, e.hidden ?: false, ++seq, stamped.hlc,
                        )
                        is SyncEdit.DeleteCategory -> SyncRecord.Deleted(e.target, ++seq, stamped.hlc)
                        is SyncEdit.PutChapterState -> {
                            val old = records[e.target] as? SyncRecord.ChapterState
                            val readWon = e.read != null && newer(e.target, "read", stamped.hlc)
                            val progressWon = e.progress != null && newer(e.target, "progress", stamped.hlc)
                            val nextRead = if (readWon) e.read!!.read else (old?.read ?: false)
                            val nextProg = if (progressWon) e.progress else old?.progress
                            val nextFirst = listOfNotNull(old?.firstReadAt, e.firstReadAt).minOrNull()
                            val (title, number) = label(
                                old, e.target, e.chapterTitle, e.chapterNumber, stamped.hlc,
                                lost = old != null && !readWon && !progressWon && nextFirst == old.firstReadAt &&
                                    (e.read != null && e.read!!.read != old.read || e.progress != null && e.progress != old.progress),
                            )
                            SyncRecord.ChapterState(
                                e.chapterId, e.novelId, e.chapterUrl, nextRead, nextFirst, nextProg,
                                ++seq, checkNotNull(Hlc.newest(old?.hlc, stamped.hlc)),
                                title, number,
                            )
                        }
                        is SyncEdit.PutResume ->
                            if (newer(e.target, "resume", stamped.hlc)) SyncRecord.Resume(e.novelId, e.chapterId, e.anchor, ++seq, stamped.hlc, e.chapterTitle, e.chapterNumber)
                            else records.getValue(e.target)
                        else -> error("Unexpected edit $e")
                    }
                    records[rec.ref] = rec
                    EditResult.Accepted(EditResult.Outcome.APPLIED, rec)
                }
                val returnedCursor = if (features.pushCursor && cursor == "c1.$epoch.$headBefore") "c1.$epoch.$seq" else null
                PushResponse(results, nowMillis, cursor = returnedCursor, features = features)
            }
            receipts[clientToken] = response
            return response
        }

        override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse =
            pull(deviceId, cursor, limit, blocks = false)

        override suspend fun pull(deviceId: String, cursor: String?, limit: Int, blocks: Boolean): PullResponse {
            beforePull?.invoke()
            if (cursor != null) {
                val parts = cursor.split('.')
                val cursorEpoch = parts.getOrNull(1)?.toLongOrNull()
                if (cursorEpoch != null && cursorEpoch != epoch) {
                    throw SyncRemoteException(RemoteFailure.CURSOR_EXPIRED)
                }
            }
            val from = cursor?.split('.')?.getOrNull(2)?.toLongOrNull() ?: 0L
            val allAfter = records.values.filter { it.seq > from }.sortedBy { it.seq }
            val pageSize = if (blocks && features.blocks) 500 else limit.coerceAtMost(80)
            val slice = allAfter.take(pageSize)
            val upToDate = slice.size == allAfter.size
            val nextSeq = slice.lastOrNull()?.seq ?: from
            val nextCursor = "c1.$epoch.$nextSeq"
            if (blocks && features.blocks) {
                val chapters = slice.filterIsInstance<SyncRecord.ChapterState>()
                val others = slice.filter { it !is SyncRecord.ChapterState }
                val blockList = chapters.groupBy { it.novelId to it.read }.map { (key, list) ->
                    ChapterBlock(
                        novelId = key.first,
                        seq = list.maxOf { it.seq },
                        read = key.second,
                        hlc = list.first().hlc,
                        chapters = list.map { ch ->
                            ChapterBlockRow(
                                chapterUrl = ch.chapterUrl,
                                read = ch.read,
                                firstReadAt = ch.firstReadAt,
                                noFirstRead = ch.firstReadAt == null,
                                progress = ch.progress,
                                hlc = ch.hlc,
                                chapterTitle = ch.chapterTitle,
                                chapterNumber = ch.chapterNumber,
                            )
                        },
                    )
                }
                return PullResponse(others, nextCursor, upToDate, nowMillis, blocks = blockList, features = features)
            }
            return PullResponse(slice, nextCursor, upToDate, nowMillis, features = features)
        }
    }

    /** One simulated Android phone with real SQLite + LibraryMirror + IncognitoSwitch + crash injection. */
    private class SimPhone(
        val id: Int,
        val service: ModelService,
        private val clock: () -> Long,
        val rng: Random,
    ) {
        val db = LibraryDatabase().also { SYNC_SCHEMA_CALLBACK.onCreate(it.support) }
        val incognito = IncognitoSwitch(db)
        var mirror = LibraryMirror(clock = SyncClock.wallOnly(clock), random = Random(rng.nextLong()))
        var store = SqlSyncStore(db, mirror)
        var engine = SyncEngine(
            "owner", SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0", "Phone$id"),
            store, service, SyncClock.wallOnly(clock), Random(rng.nextLong()),
        )

        /** Legacy private marks (`chapterNum -> expectedLocalRead`) from an older version while `onlyHere > 0`. */
        val legacyPrivateMarks = HashMap<Int, Boolean>()
        /** Legacy private firstReadAt dates that must NEVER leak to the server or any other phone. */
        val legacyPrivateFirstReads = HashSet<Long>()
        /** Unique progress values written while Incognito is on (second lock: must NEVER reach server). */
        val privatePlaces = HashSet<Double>()

        fun seedLegacyPrivateMark(ch: Int, read: Boolean, firstReadAt: Long? = null) {
            val onlyHere = if (firstReadAt != null) LibraryMirror.ONLY_HERE_DATED else 1
            if (firstReadAt != null) {
                db.sql.execute(
                    "UPDATE chapters SET read = ?, firstReadAt = ? WHERE id = ?",
                    listOf(if (read) 1L else 0L, firstReadAt, ch.toLong()),
                )
                legacyPrivateFirstReads += firstReadAt
            } else {
                db.sql.execute("UPDATE chapters SET read = ? WHERE id = ?", listOf(if (read) 1L else 0L, ch.toLong()))
            }
            SyncIncognito.keepMark(db.support, ch.toLong(), read, onlyHere)
            legacyPrivateMarks[ch] = read
        }

        fun setup(chapterCount: Int) = runBlocking {
            db.sql.execute("BEGIN")
            try {
                db.sql.execute(
                    "INSERT INTO novels (id, sourceId, url, title, genres, status, favorite, lastUpdated, chapterSortOrder, " +
                        "lastReadAt, lastAccessedAt, readerTextAlign, notifyOnNewChapters, notifyOnNewLockedChapters, autoDownloadNewChapters) " +
                        "VALUES (1, 17, '/n/1', 'Fuzz Novel', '', 0, 1, 0, 0, 0, 0, 0, 0, 0, 0)",
                )
                for (i in 1..chapterCount) {
                    db.sql.execute(
                        "INSERT INTO chapters (id, novelId, url, name, uploadDate, chapterNumber, read, readProgress, " +
                            "readAnchorItemIndex, readAnchorItemOffset, downloadStatus, queueOrder, wordCount, locked) " +
                            "VALUES (?, 1, ?, ?, 0, ?, 0, 0, 0, 0, 0, 0, 0, 0)",
                        listOf(i.toLong(), "/c/$i", "Ch $i", i.toDouble()),
                    )
                }
                db.sql.execute("COMMIT")
            } catch (t: Throwable) {
                db.sql.execute("ROLLBACK")
                throw t
            }
            db.transaction { mirror.install(it) }
            db.sql.execute("UPDATE sync_changes SET at = ?", listOf(clock()))
        }

        fun restart() {
            mirror = LibraryMirror(clock = SyncClock.wallOnly(clock), random = Random(rng.nextLong()))
            store = SqlSyncStore(db, mirror)
            engine = SyncEngine(
                "owner", SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0", "Phone$id"),
                store, service, SyncClock.wallOnly(clock), Random(rng.nextLong()),
            )
        }

        /** Manual mark (works identically with Incognito OFF or ON; releases any legacy `onlyHere` rows). */
        suspend fun mark(read: Boolean, chapters: List<Int>, atMillis: Long, inIncognito: Boolean = false) {
            if (chapters.isEmpty()) return
            if (inIncognito) incognito.set(true)
            val flag = if (read) 1L else 0L
            val sqlRequest = REQUEST_READ.replace(Regex(":\\w+"), "?")
            db.sql.execute("BEGIN")
            try {
                val beforeChangeId = LibraryMirror.maxChangeId(db.sql)
                val privateBefore = db.sql.query("SELECT chapterId, onlyHere FROM read_requests WHERE onlyHere > 0") {
                    it.long(0)!! to it.long(1)!!
                }.toMap()
                val beforeById = HashMap<Long, Pair<Boolean, Long?>>()
                for (chunk in chapters.map { it.toLong() }.chunked(500)) {
                    db.sql.query(
                        "SELECT id, read, firstReadAt FROM chapters WHERE id IN (${chunk.joinToString { "?" }})",
                        chunk,
                    ) { beforeById[it.long(0)!!] = (it.long(1) != 0L) to it.long(2) }
                }
                val actionChapters = ArrayList<Pair<Long, Boolean>>(chapters.size)
                for (ch in chapters) {
                    val id = ch.toLong()
                    val before = beforeById[id]
                    val hadPrivateFirstRead = privateBefore[id] == LibraryMirror.ONLY_HERE_DATED.toLong()
                    val nextFirst = when {
                        hadPrivateFirstRead -> if (read) atMillis else null
                        read -> before?.second ?: atMillis
                        else -> before?.second
                    }
                    val changed = before == null || before.first != read || before.second != nextFirst || id in privateBefore
                    actionChapters += id to changed
                    db.sql.execute(
                        "UPDATE chapters SET read = ?, firstReadAt = ? WHERE id = ?",
                        listOf(flag, nextFirst, id),
                    )
                    db.sql.execute("UPDATE read_requests SET onlyHere = 0 WHERE chapterId = ? AND onlyHere > 0", listOf(id))
                    db.sql.execute("DELETE FROM read_requests WHERE chapterId = ? AND onlyHere = 0", listOf(id))
                    db.sql.execute(sqlRequest, listOf(id, flag, atMillis))
                    legacyPrivateMarks.remove(ch)
                }
                val afterChangeId = LibraryMirror.maxChangeId(db.sql)
                if (afterChangeId > beforeChangeId) {
                    db.sql.execute(
                        "UPDATE sync_changes SET at = ? WHERE id > ? AND id <= ?",
                        listOf(atMillis, beforeChangeId, afterChangeId),
                    )
                }
                LibraryMirror.recordMarkAction(
                    sql = db.sql,
                    novelLocalId = 1L,
                    read = read,
                    chapters = actionChapters,
                    changeStartId = beforeChangeId + 1,
                    changeEndId = afterChangeId,
                    atMillis = atMillis,
                    clock = SyncClock.wallOnly(clock),
                )
                db.sql.execute("COMMIT")
            } catch (t: Throwable) {
                db.sql.execute("ROLLBACK")
                throw t
            } finally {
                if (inIncognito) incognito.set(false)
            }
        }

        suspend fun setProgress(chapter: Int, fraction: Double, atMillis: Long, inIncognito: Boolean = false) {
            if (inIncognito) {
                incognito.set(true)
                try {
                    db.sql.execute("UPDATE chapters SET readProgress = ? WHERE id = ?", listOf(fraction, chapter.toLong()))
                    privatePlaces += fraction
                } finally {
                    incognito.set(false)
                }
                return
            }
            db.sql.execute("UPDATE chapters SET readProgress = ? WHERE id = ?", listOf(fraction, chapter.toLong()))
            db.sql.execute(
                "UPDATE sync_changes SET at = ? WHERE kind = 'chapter' AND localId = ? AND field = 'progress'",
                listOf(atMillis, chapter.toLong()),
            )
        }

        fun syncMaybeCrash(crashAtCommit: Int?) = runBlocking {
            if (crashAtCommit == null) {
                mirror.seed(store)
                engine.sync()
                return@runBlocking
            }
            var commits = 0
            val flakyDb = object : SyncSqlDatabase {
                override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T {
                    val v = db.transaction(block)
                    if (++commits == crashAtCommit) throw SimulatedCrash()
                    return v
                }
            }
            val flakyMirror = LibraryMirror(clock = SyncClock.wallOnly(clock), random = Random(rng.nextLong()))
            val flakyStore = SqlSyncStore(flakyDb, flakyMirror)
            val flakyEngine = SyncEngine(
                "owner", SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0", "Phone$id"),
                flakyStore, service, SyncClock.wallOnly(clock), Random(rng.nextLong()),
            )
            try {
                flakyMirror.seed(flakyStore)
                flakyEngine.sync()
            } catch (_: SimulatedCrash) {
                // Simulate fresh process reopening the SQLite file.
            }
            restart()
        }

        fun fetchMaybeCrash(crashAtCommit: Int?) = runBlocking {
            if (crashAtCommit == null) {
                engine.fetch()
                return@runBlocking
            }
            var commits = 0
            val flakyDb = object : SyncSqlDatabase {
                override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T {
                    val v = db.transaction(block)
                    if (++commits == crashAtCommit) throw SimulatedCrash()
                    return v
                }
            }
            val flakyMirror = LibraryMirror(clock = SyncClock.wallOnly(clock), random = Random(rng.nextLong()))
            val flakyStore = SqlSyncStore(flakyDb, flakyMirror)
            val flakyEngine = SyncEngine(
                "owner", SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0", "Phone$id"),
                flakyStore, service, SyncClock.wallOnly(clock), Random(rng.nextLong()),
            )
            try {
                flakyEngine.fetch()
            } catch (_: SimulatedCrash) {
            }
            restart()
        }

        fun long(sql: String, vararg args: Any?): Long =
            db.sql.query(sql, args.toList()) { it.long(0)!! }.single()
    }

    @Test fun aPendingRequestCannotMoveAnotherTapPastItsCalibratedTime() = runBlocking {
        val base = 1_700_000_000_000L
        for (offset in listOf(45_000L, 600_000L)) {
            var now = base
            val phone = SimPhone(1, ModelService(now), { now }, Random(17))
            phone.setup(12)
            phone.syncMaybeCrash(null)
            now += offset
            phone.mark(false, listOf(1), now)
            // Calibrate the fast phone without changing its wall clock. The first
            // request is still pending and its local timestamp precedes this tap.
            phone.store.transaction { saveState(state()!!.copy(serverTime = base, wallAtServerTime = now)) }
            now += 1_000
            phone.mark(false, (2..11).toList(), now)
            phone.restart()
            val queued = phone.store.transaction { queued(0, 10) }
            assertEquals(base + 1_000, queued.single().hlc.wallMillis)
            assertEquals(base + 1_000, phone.store.transaction { state()!!.lastQueued!!.wallMillis })
        }
    }

    @Test fun aDelayedTapDoesNotBorrowTheStampOfANewerPendingRequest() = runBlocking {
        var now = 1_700_000_000_000L
        val phone = SimPhone(1, ModelService(now), { now }, Random(18))
        phone.setup(11)
        phone.syncMaybeCrash(null)
        now += 1_000
        phone.mark(false, listOf(11), now)
        phone.mark(false, (1..10).toList(), now - 2_000)
        assertEquals(now - 2_000, phone.store.transaction { queued(0, 10) }.single().hlc.wallMillis)
    }

    @Test fun aRepeatedMarkUsesTheLastTapWhileTheOriginalReadNoteIsStillPending() = runBlocking {
        for (lists in listOf(true, false)) for (count in listOf(1, 3, 12)) {
            var now = 1_700_000_000_000L
            val phone = SimPhone(1, ModelService(now, SyncFeatures(chapterMarks = lists)), { now }, Random(22))
            phone.setup(count)
            phone.syncMaybeCrash(null)
            val ids = (1..count).toList()
            now += 1_000
            phone.mark(true, ids, now)
            now += 2_000
            phone.mark(true, ids, now)
            phone.restart()
            val edits = phone.store.transaction { queued(0, 20) }
            assertTrue(edits.isNotEmpty())
            for (entry in edits) assertEquals("lists=$lists count=$count", now, entry.hlc.wallMillis)
        }
    }

    private suspend fun ModelService.membership(inLibrary: Boolean, at: Long) {
        val novel = records.values.filterIsInstance<SyncRecord.Novel>().single()
        val edit = SyncEdit.PutNovel(
            novel.novelId, novel.sourceId, novel.novelUrl, Membership(inLibrary, novel.membershipRevision),
        )
        push("other", "membership-$at", listOf(StampedEdit(edit, Hlc(at, 0, "other"))))
    }

    @Test fun returningThroughSyncImportsLocalReadsTheAccountNeverSaw() = runBlocking {
        val base = 1_700_000_000_000L
        for (before in listOf(false, true)) {
            var now = base
            val service = ModelService(now)
            val phone = SimPhone(1, service, { now }, Random(1108691))
            phone.setup(3)
            phone.syncMaybeCrash(null)
            now = base + 1_000
            if (before) phone.mark(true, listOf(1), now)
            now = base + 2_000
            service.nowMillis = now
            if (before) {
                phone.db.sql.execute("UPDATE novels SET favorite = 0")
                phone.db.sql.execute("UPDATE sync_changes SET at = ? WHERE kind = 'novel'", listOf(now))
                phone.syncMaybeCrash(null)
            } else {
                service.membership(false, now)
                phone.fetchMaybeCrash(null)
            }
            assertEquals(0L, phone.long("SELECT favorite FROM novels"))
            now += 1_000
            phone.mark(true, if (before) listOf(2) else listOf(1, 2, 3), now)
            if (before) phone.mark(false, listOf(3), now)
            now += 1_000
            service.nowMillis = now
            service.membership(true, now)
            phone.fetchMaybeCrash(null)
            assertEquals(if (before) 2L else 3L, phone.long("SELECT SUM(read) FROM chapters"))
            phone.syncMaybeCrash(null)
            val synced = service.records.values.filterIsInstance<SyncRecord.ChapterState>()
            assertEquals(3, synced.size)
            for (row in synced) {
                if (before && row.chapterUrl == "/c/3") {
                    assertFalse(row.read)
                    assertNull(row.firstReadAt)
                    continue
                }
                assertTrue(row.read)
                val at = if (before && row.chapterUrl == "/c/1") base + 1_000 else base + 3_000
                assertEquals(at, row.firstReadAt)
                assertEquals(at, phone.long("SELECT firstReadAt FROM chapters WHERE url = ?", row.chapterUrl))
            }
        }
    }

    @Test fun aLatePageStillWeighsTheReturningRead() = returningRead(kill = false)

    @Test fun restartingBetweenPagesStillWeighsTheReturningRead() = returningRead(kill = true)

    private fun returningRead(kill: Boolean) = runBlocking {
        val base = 1_700_000_000_000L
        for (localWins in listOf(true, false)) {
            var now = base
            val service = ModelService(now)
            val phone = SimPhone(1, service, { now }, Random(3539824))
            phone.setup(2_050)
            phone.syncMaybeCrash(null)
            service.membership(false, base + 1_000)
            now = base + 2_000
            service.nowMillis = now
            phone.fetchMaybeCrash(null)
            assertEquals(0L, phone.long("SELECT favorite FROM novels"))
            service.membership(true, base + 3_000)
            val novel = SyncIds.novelId(17L, "/n/1")
            val other = Hlc(base + if (localWins) 5_665 else 9_000, 0, "other")
            // Membership on page one, chapter 1 on page five. Chapter 2050 never arrives.
            for (batch in (2_004 downTo 1).chunked(40)) {
                service.push("other", "unread-${batch.first()}", batch.map {
                    val url = "/c/$it"
                    val edit = SyncEdit.PutChapterState(
                        SyncIds.chapterId(novel, url), novel, url, ReadIntent(false, ReadCause.EXPLICIT),
                    )
                    StampedEdit(edit, other)
                })
            }
            val tap = base + 8_303
            now = tap
            phone.mark(true, listOf(1, 2_050), tap)
            now = base + 10_000
            service.nowMillis = now
            val lastPage = if (kill) 6 else 5
            var pulls = 0
            service.beforePull = {
                if (++pulls in 2..lastPage) {
                    assertEquals(1L, phone.long("SELECT favorite FROM novels"))
                    assertEquals(2L, phone.long("SELECT SUM(read) FROM chapters"))
                    assertEquals(0L, phone.long("SELECT COUNT(*) FROM sync_outbox"))
                    if (kill && pulls == 2) throw SimulatedCrash()
                }
            }
            try {
                phone.fetchMaybeCrash(null)
            } catch (_: SimulatedCrash) {
                phone.restart()
                phone.syncMaybeCrash(null)
            }
            service.beforePull = null
            assertTrue(pulls >= lastPage)
            phone.syncMaybeCrash(null)
            val chapters = service.records.values.filterIsInstance<SyncRecord.ChapterState>().associateBy { it.chapterUrl }
            assertEquals(localWins, chapters.getValue("/c/1").read)
            assertEquals(localWins, phone.long("SELECT read FROM chapters WHERE id = 1") == 1L)
            assertTrue(chapters.getValue("/c/2050").read)
            assertEquals(tap, chapters.getValue("/c/2050").firstReadAt)
        }
    }

    @Test fun aReadWhileRemovedKeepsItsDateWhenItBeatsTheReturningUnread() = runBlocking {
        var now = 1_700_000_000_000L
        val service = ModelService(now)
        val phone = SimPhone(1, service, { now }, Random(23))
        phone.setup(1)
        phone.syncMaybeCrash(null)
        phone.setProgress(1, 0.45, now)
        phone.syncMaybeCrash(null)
        phone.db.sql.execute("UPDATE novels SET favorite = 0")
        phone.db.sql.execute("UPDATE sync_changes SET at = ? WHERE kind = 'novel'", listOf(now))
        phone.syncMaybeCrash(null)
        now += 5_000
        service.nowMillis = now
        phone.mark(true, listOf(1), now)
        phone.db.sql.execute("UPDATE novels SET favorite = 1")
        phone.db.sql.execute("UPDATE sync_changes SET at = ? WHERE kind = 'novel'", listOf(now))
        repeat(2) { phone.syncMaybeCrash(null) }
        val record = service.records.values.filterIsInstance<SyncRecord.ChapterState>().single()
        assertTrue(record.read)
        assertEquals(now, record.firstReadAt)
        assertEquals(now, phone.long("SELECT firstReadAt FROM chapters"))
    }

    @Test fun returningToAMarkWithNoPlaceClearsProgressLeftWhileRemoved() = runBlocking {
        var now = 1_700_000_000_000L
        val phone = SimPhone(1, ModelService(now), { now }, Random(24))
        phone.setup(1)
        phone.syncMaybeCrash(null)
        phone.mark(true, listOf(1), now)
        phone.syncMaybeCrash(null)
        phone.db.sql.execute("UPDATE novels SET favorite = 0")
        phone.db.sql.execute("UPDATE sync_changes SET at = ? WHERE kind = 'novel'", listOf(now))
        phone.syncMaybeCrash(null)
        now += 1_000
        phone.setProgress(1, 0.38, now)
        phone.db.sql.execute("UPDATE novels SET favorite = 1")
        phone.db.sql.execute("UPDATE sync_changes SET at = ? WHERE kind = 'novel'", listOf(now))
        phone.restart()
        phone.syncMaybeCrash(null)
        assertEquals(0L, phone.long("SELECT round(readProgress * 100) FROM chapters"))
    }

    @Test fun aRestoredReadWithoutAPlaceReplacesTheLastSyncedPlace() = runBlocking {
        var now = 1_700_000_000_000L
        val service = ModelService(now)
        val phone = SimPhone(1, service, { now }, Random(25))
        phone.setup(1)
        phone.syncMaybeCrash(null)
        phone.setProgress(1, 0.25, now)
        phone.syncMaybeCrash(null)
        assertEquals(1L, phone.long("SELECT COUNT(*) FROM sync_chapter_states WHERE progress = 0.25"))
        val novel = SyncIds.novelId(17L, "/n/1")
        service.restoreSnapshot(novel, mapOf(1 to null), now - 1_000)
        service.restoreSnapshot(novel, mapOf(1 to true), now - 1_000)
        now += 1_000
        service.nowMillis = now
        phone.restart()
        phone.syncMaybeCrash(null)
        assertEquals(1L, phone.long("SELECT read FROM chapters"))
        assertEquals(0L, phone.long("SELECT round(readProgress * 100) FROM chapters"))
    }

    @Test fun aRestoreWhileRemovedClearsOnlyThePlaceThatHadSynced() = runBlocking {
        var now = 1_700_000_000_000L
        val service = ModelService(now)
        val phone = SimPhone(1, service, { now }, Random(26))
        phone.setup(4)
        phone.syncMaybeCrash(null)
        for (id in 1..3) phone.setProgress(id, 0.25, now)
        phone.syncMaybeCrash(null)
        service.restoreSnapshot(SyncIds.novelId(17L, "/n/1"), (1..4).associateWith { null }, now - 1_000)
        now += 1_000
        service.nowMillis = now
        phone.db.sql.execute("UPDATE novels SET favorite = 0")
        phone.db.sql.execute("UPDATE sync_changes SET at = ? WHERE kind = 'novel'", listOf(now))
        phone.syncMaybeCrash(null)
        assertEquals(25L, phone.long("SELECT round(readProgress * 100) FROM chapters WHERE id = 1"))
        phone.restart()
        phone.setProgress(2, 0.65, now)
        phone.setProgress(3, 0.8, now, inIncognito = true)
        phone.setProgress(3, 0.25, now, inIncognito = true)
        phone.setProgress(4, 0.38, now)
        phone.db.sql.execute("UPDATE novels SET favorite = 1")
        phone.db.sql.execute("UPDATE sync_changes SET at = ? WHERE kind = 'novel'", listOf(now))
        phone.restart()
        repeat(2) { phone.syncMaybeCrash(null) }
        val places = phone.db.sql.query("SELECT round(readProgress * 100) FROM chapters ORDER BY id") { it.long(0)!! }
        assertEquals(listOf(0L, 65L, 25L, 38L), places)
        val synced = service.records.values.filterIsInstance<SyncRecord.ChapterState>()
        assertEquals(setOf("/c/2", "/c/4"), synced.filter { it.progress != null }.map { it.chapterUrl }.toSet())
        assertEquals(0L, phone.long("SELECT COUNT(*) FROM sync_removed_places"))
    }

    @Test fun aRepeatAgainstAnAbsentAccountMarkSurvivesResetWithOrWithoutAList() = runBlocking {
        for (lists in listOf(true, false)) for (count in listOf(12, 3, 1)) {
            var now = 1_700_000_000_000L
            val service = ModelService(now, SyncFeatures(chapterMarks = lists))
            val phone = SimPhone(1, service, { now }, Random(21))
            phone.setup(count)
            phone.syncMaybeCrash(null)
            val ids = (1..count).toList()
            now += 1_000
            phone.mark(true, ids, now)
            phone.db.sql.execute("UPDATE novels SET favorite = 0")
            phone.db.sql.execute("UPDATE sync_changes SET at = ? WHERE kind = 'novel'", listOf(now))
            service.nowMillis = now
            phone.syncMaybeCrash(null)
            val novel = SyncIds.novelId(17L, "/n/1")
            phone.setProgress(1, 0.78, now)
            service.restoreSnapshot(novel, ids.associateWith { null }, now - 1_000)
            now += 1_000
            phone.db.sql.execute("UPDATE novels SET favorite = 1")
            phone.db.sql.execute("UPDATE sync_changes SET at = ? WHERE kind = 'novel'", listOf(now))
            now += 1_000
            phone.mark(true, ids, now)
            service.nowMillis = now
            phone.restart()
            repeat(2) { phone.syncMaybeCrash(null) }
            val chapters = service.records.values.filterIsInstance<SyncRecord.ChapterState>()
            assertEquals("lists=$lists count=$count", count, chapters.count { it.read })
            assertEquals(0.78, chapters.single { it.chapterUrl == "/c/1" }.progress!!.fraction, 1e-6)
        }
    }

    @Test fun ordinarySyncAfterRestartKeepsAWholeAccountRestoreOverEarlierRequests() = runBlocking {
        for (lists in listOf(false, true)) {
            var now = 1_700_000_000_000L
            val account = ModelService(now, SyncFeatures(chapterMarks = lists, pushCursor = lists, blocks = lists))
            val phone = SimPhone(1, account, { now }, Random(124))
            phone.setup(10)
            phone.syncMaybeCrash(null)
            now += 1_000
            phone.mark(false, (1..10).toList(), now)
            now += 1_000
            account.nowMillis = now
            account.restoreSnapshot(SyncIds.novelId(17L, "/n/1"), (1..10).associateWith { true }, now - 60_000)
            phone.restart()
            repeat(3) { phone.syncMaybeCrash(null) }
            val records = account.records.values.filterIsInstance<SyncRecord.ChapterState>()
            assertEquals(10, records.count { it.read })
            assertEquals(10L, phone.long("SELECT SUM(read) FROM chapters"))
        }
    }

    @Test fun epochChangeDropsOnlyTheUnchangedMarkWhenASingleAlsoFillsAProgressGap() = runBlocking {
        var now = 1_700_000_000_000L
        val account = ModelService(now, SyncFeatures(chapterMarks = true))
        val phone = SimPhone(1, account, { now }, Random(124))
        phone.setup(10)
        phone.syncMaybeCrash(null)
        // Earlier releases can leave a local place that the account lacks.
        phone.db.sql.execute("UPDATE chapters SET readProgress = 0.65 WHERE id = 10")
        phone.db.sql.execute("DELETE FROM sync_changes WHERE field = 'progress'")
        now += 1_000
        phone.mark(false, (1..10).toList(), now)
        phone.mirror.seed(phone.store)
        now += 1_000
        account.nowMillis = now
        account.restoreSnapshot(SyncIds.novelId(17L, "/n/1"), (1..10).associateWith { true }, now - 60_000)
        phone.restart()
        phone.syncMaybeCrash(null)
        val records = account.records.values.filterIsInstance<SyncRecord.ChapterState>()
        assertEquals(10, records.count { it.read })
        assertEquals(0.65, records.single { it.chapterUrl == "/c/10" }.progress!!.fraction, 1e-5)
    }

    @Test fun aRepeatedSingleMarkWinsItsChapterAndKeepsTheRestOfTheListAtItsOriginalTime() = runBlocking {
        for ((lists, queued) in listOf(false to false, true to false, true to true)) for (read in listOf(false, true)) {
            var now = 1_700_000_000_000L
            val account = ModelService(now, SyncFeatures(chapterMarks = lists, pushCursor = lists, blocks = lists))
            val a = SimPhone(1, account, { now }, Random(124))
            val b = SimPhone(2, account, { now }, Random(125))
            for (phone in listOf(a, b)) {
                phone.setup(10)
                phone.syncMaybeCrash(null)
            }
            a.syncMaybeCrash(null)
            val chapters = (1..10).toList()
            if (read) {
                a.mark(true, chapters, now)
                a.syncMaybeCrash(null)
                b.syncMaybeCrash(null)
            }
            now += 1_000
            a.mark(read, chapters, now)
            if (queued) a.mirror.seed(a.store)
            now += 1_000
            b.mark(!read, listOf(1, 2), now)
            now += 1_000
            a.mark(read, listOf(1), now, inIncognito = true)
            account.nowMillis = now
            a.restart()
            repeat(3) {
                b.syncMaybeCrash(null)
                a.syncMaybeCrash(null)
            }
            val winner = account.records.values.filterIsInstance<SyncRecord.ChapterState>().associateBy { it.chapterUrl }
            val pair = (1..2).map { winner.getValue("/c/$it").read }
            assertEquals("lists=$lists, read=$read, queued=$queued", listOf(read, !read), pair)
        }
    }

    private fun runSeed(seed: Long) = runBlocking {
        val rng = Random(seed)
        val chapterCount = 45
        val novelId = SyncIds.novelId(17L, "/n/1")
        var now = 1_700_000_000_000L
        val service = ModelService(
            nowMillis = now,
            features = SyncFeatures(
                chapterMarks = rng.nextBoolean(),
                pushCursor = rng.nextBoolean(),
                blocks = rng.nextBoolean(),
            ),
            maxReturnedRecords = 6,
        )
        val phones = (1..3).map { SimPhone(it, service, { now }, Random(rng.nextLong())) }
        // Track all legacy private-only firstReadAt timestamps across all phones (distinct unique values).
        var privateStampSeq = 1_690_000_000_000L + (seed and 0xFFFF) * 100_000L
        for (p in phones) {
            p.setup(chapterCount)
            // Seed 2 legacy private marks per phone (simulating marks left over from an older version).
            val chA = 1 + rng.nextInt(chapterCount)
            val chB = 1 + ((chA + 5) % chapterCount)
            privateStampSeq += 7L
            p.seedLegacyPrivateMark(chA, read = true, firstReadAt = privateStampSeq)
            p.seedLegacyPrivateMark(chB, read = false, firstReadAt = null)
        }
        for (p in phones) p.syncMaybeCrash(null)

        // Track chapters whose public firstReadAt must never be lost once synced (until a restore clears them).
        val publicFirstReadBound = HashMap<Int, Long>()
        val trace = ArrayList<String>()
        for (p in phones) trace += "init p${p.id} legacy=${p.legacyPrivateMarks}"

        val steps = 45
        for (step in 1..steps) {
            now += 100L + rng.nextInt(900)
            service.nowMillis = now
            val phone = phones[rng.nextInt(phones.size)]
            when (rng.nextInt(100)) {
                in 0..27 -> {
                    // Manual mark (sizes 1, 5, 10, 14, 25, or all 45), randomly with Incognito OFF or ON!
                    // Under the owner's Incognito rule, hand marks in Incognito sync like any other.
                    val size = when (rng.nextInt(6)) {
                        0 -> 1
                        1 -> 5
                        2 -> 10
                        3 -> 14
                        4 -> 25
                        else -> chapterCount
                    }
                    val start = 1 + rng.nextInt((chapterCount - size + 1).coerceAtLeast(1))
                    val read = rng.nextBoolean()
                    val slice = (start until start + size).toList()
                    val inc = rng.nextInt(4) == 0
                    trace += "s$step p${phone.id} mark($read, $start..${start + size - 1}, inc=$inc, now=$now)"
                    phone.mark(read, slice, atMillis = now, inIncognito = inc)
                }
                in 28..43 -> {
                    // Save reading place (progress) on a random chapter (public).
                    val ch = 1 + rng.nextInt(chapterCount)
                    val frac = ((1 + rng.nextInt(9)) * 0.1)
                    trace += "s$step p${phone.id} prog($ch, $frac)"
                    phone.setProgress(ch, frac, atMillis = now, inIncognito = false)
                }
                in 44..53 -> {
                    // Second-lock check: raw readProgress written while Incognito is ON must never leave device!
                    val ch = 1 + rng.nextInt(chapterCount)
                    val privateFrac = 0.13 + (rng.nextInt(7) * 0.1) // distinct from 0.1..0.9 public fractions
                    trace += "s$step p${phone.id} privProg($ch, $privateFrac)"
                    phone.setProgress(ch, privateFrac, atMillis = now, inIncognito = true)
                }
                in 54..75 -> {
                    // Sync (with 35% chance of crashing at commit 1..4 and restarting!).
                    val crashAt = if (rng.nextInt(100) < 35) 1 + rng.nextInt(4) else null
                    trace += "s$step p${phone.id} sync(crash=$crashAt)"
                    phone.syncMaybeCrash(crashAt)
                }
                in 76..84 -> {
                    // Fetch (with 35% chance of crashing at commit 1..3 and restarting!).
                    val crashAt = if (rng.nextInt(100) < 35) 1 + rng.nextInt(3) else null
                    trace += "s$step p${phone.id} fetch(crash=$crashAt)"
                    phone.fetchMaybeCrash(crashAt)
                }
                in 85..92 -> {
                    // Toggle optional service features mid-flight!
                    service.features = SyncFeatures(
                        chapterMarks = rng.nextBoolean(),
                        pushCursor = rng.nextBoolean(),
                        blocks = rng.nextBoolean(),
                    )
                    trace += "s$step features=${service.features}"
                }
                else -> {
                    // Account restore: bump epoch and reset/remove a subset of chapters with older snapshot stamps!
                    val subset = (1..chapterCount).filter { rng.nextInt(3) == 0 }.associateWith {
                        when (rng.nextInt(3)) {
                            0 -> true
                            1 -> false
                            else -> null // removed in older snapshot
                        }
                    }
                    trace += "s$step restore(epoch=${service.epoch + 1}, ch6=${subset[6]}, size=${subset.size})"
                    service.restoreSnapshot(novelId, subset, oldStampMillis = now - 60_000L)
                    for ((ch, read) in subset) {
                        if (read != true) publicFirstReadBound.remove(ch)
                    }
                }
            }

            // Step invariant 1: NO legacy private firstReadAt AND NO Incognito progress may EVER appear on the server!
            val allPrivateDates = phones.flatMapTo(HashSet()) { it.legacyPrivateFirstReads }
            val allPrivatePlaces = phones.flatMapTo(HashSet()) { it.privatePlaces }
            for (rec in service.records.values.filterIsInstance<SyncRecord.ChapterState>()) {
                val fr = rec.firstReadAt
                if (fr != null) {
                    assertFalse(
                        "seed=$seed step=$step: legacy private firstReadAt=$fr leaked to server on ${rec.chapterUrl}",
                        fr in allPrivateDates,
                    )
                }
                val prog = rec.progress?.fraction
                if (prog != null) {
                    assertFalse(
                        "seed=$seed step=$step: Incognito progress=$prog leaked to server on ${rec.chapterUrl}",
                        allPrivatePlaces.any { abs(it - prog) < 1e-4 },
                    )
                }
            }
            // Step invariant 2: A phone's legacy private mark may end ONLY when the server's real record agrees with it!
            for (p in phones) {
                val onlyHereSet = p.db.sql.query("SELECT chapterId FROM read_requests WHERE onlyHere > 0") {
                    it.long(0)!!.toInt()
                }.toHashSet()
                val it = p.legacyPrivateMarks.entries.iterator()
                while (it.hasNext()) {
                    val (ch, privRead) = it.next()
                    val srv = service.records[RecordRef(RecordKind.CHAPTER_STATE, SyncIds.chapterId(novelId, "/c/$ch"))] as? SyncRecord.ChapterState
                    if (ch !in onlyHereSet) {
                        assertEquals(
                            "seed=$seed step=$step phone=${p.id} legacy private mark on ch=$ch ($privRead) was lost while server=${srv?.read}\ntrace=${trace.joinToString("\n")}",
                            privRead,
                            srv?.read ?: false,
                        )
                        it.remove()
                    } else {
                        val localRead = p.long("SELECT read FROM chapters WHERE id = ?", ch.toLong()) != 0L
                        assertEquals(
                            "seed=$seed step=$step phone=${p.id} legacy private ch=$ch local read overwritten while onlyHere>0",
                            privRead,
                            localRead,
                        )
                    }
                }
            }
            // Record server-confirmed public firstReadAt bounds and verify they never disappear without a restore.
            for (ch in 1..chapterCount) {
                val rec = service.records[RecordRef(RecordKind.CHAPTER_STATE, SyncIds.chapterId(novelId, "/c/$ch"))] as? SyncRecord.ChapterState
                val fr = rec?.firstReadAt
                val bound = publicFirstReadBound[ch]
                if (bound != null) {
                    assertTrue(
                        "seed=$seed step=$step: public firstReadAt regressed or lost on /c/$ch (was <= $bound, now $fr)",
                        fr != null && fr <= bound,
                    )
                }
                if (fr != null && (bound == null || fr < bound)) {
                    publicFirstReadBound[ch] = fr
                }
            }
        }

        // Converge all 3 phones cleanly (multiple passes so ASKED compensating edits & post-pull reconciles all settle).
        for (round in 1..4) {
            now += 500L
            service.nowMillis = now
            for (p in phones) {
                p.syncMaybeCrash(null)
                val onlyHereSet = p.db.sql.query("SELECT chapterId FROM read_requests WHERE onlyHere > 0") {
                    it.long(0)!!.toInt()
                }.toHashSet()
                val it = p.legacyPrivateMarks.entries.iterator()
                while (it.hasNext()) {
                    val (ch, privRead) = it.next()
                    val srv = service.records[RecordRef(RecordKind.CHAPTER_STATE, SyncIds.chapterId(novelId, "/c/$ch"))] as? SyncRecord.ChapterState
                    if (ch !in onlyHereSet) {
                        assertEquals(
                            "seed=$seed converge round=$round phone=${p.id} legacy private mark on ch=$ch ($privRead) was lost while server=${srv?.read}",
                            privRead,
                            srv?.read ?: false,
                        )
                        it.remove()
                    }
                }
            }
        }

        // Final invariants across all 3 phones!
        for (p in phones) {
            assertEquals("seed=$seed phone=${p.id} outbox must be empty", 0L, p.long("SELECT COUNT(*) FROM sync_outbox"))
            assertEquals("seed=$seed phone=${p.id} sync_changes must be empty", 0L, p.long("SELECT COUNT(*) FROM sync_changes"))
            assertEquals("seed=$seed phone=${p.id} sync_mark_actions must be empty", 0L, p.long("SELECT COUNT(*) FROM sync_mark_actions"))
            assertEquals("seed=$seed phone=${p.id} sync_pending_reconcile must be empty", 0L, p.long("SELECT COUNT(*) FROM sync_pending_reconcile"))
            assertEquals("seed=$seed phone=${p.id} scanDirty=0", 0L, p.long("SELECT scanDirty FROM sync_state"))
            assertEquals("seed=$seed phone=${p.id} pullFirst=0", 0L, p.long("SELECT pullFirst FROM sync_state"))
            assertEquals("seed=$seed phone=${p.id} fullResync=0", 0L, p.long("SELECT fullResync FROM sync_state"))
            assertNull("seed=$seed phone=${p.id} previousCursor=null", p.db.sql.query("SELECT previousCursor FROM sync_state") { it.text(0) }.single())

            // Stored sync_chapter_states MUST match server's live ChapterState records!
            val serverChapters = service.records.values.filterIsInstance<SyncRecord.ChapterState>().associateBy { it.chapterUrl }
            val localSynced = p.db.sql.query("SELECT chapterUrl, read, firstReadAt, progress FROM sync_chapter_states") {
                it.text(0)!! to Triple(it.long(1) != 0L, it.long(2), it.double(3))
            }.toMap()
            assertEquals("seed=$seed phone=${p.id} stored chapter count", serverChapters.size, localSynced.size)
            for ((url, srv) in serverChapters) {
                val loc = localSynced[url]
                assertEquals("seed=$seed phone=${p.id} stored read $url", srv.read, loc?.first)
                assertEquals("seed=$seed phone=${p.id} stored firstReadAt $url", srv.firstReadAt, loc?.second)
                if (srv.progress == null) {
                    assertNull("seed=$seed phone=${p.id} stored progress $url", loc?.third)
                } else {
                    assertEquals("seed=$seed phone=${p.id} stored progress $url", srv.progress!!.fraction, loc?.third ?: -1.0, 1e-5)
                }
            }

            // Local chapters table MUST match server for every non-private chapter, and keep legacy private read where disagreed!
            val onlyHereNow = p.db.sql.query("SELECT chapterId FROM read_requests WHERE onlyHere > 0") { it.long(0)!!.toInt() }.toHashSet()
            val incogProgNow = if (p.db.sql.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = '${LibraryMirror.INCOGNITO_PROGRESS}'") { it }.isNotEmpty()) {
                p.db.sql.query("SELECT chapterId FROM ${LibraryMirror.INCOGNITO_PROGRESS}") { it.long(0)!!.toInt() }.toHashSet()
            } else emptySet()
            for (ch in 1..chapterCount) {
                val url = "/c/$ch"
                val srv = serverChapters[url]
                val row = p.db.sql.query("SELECT read, firstReadAt, readProgress FROM chapters WHERE id = ?", listOf(ch.toLong())) {
                    Triple(it.long(0) != 0L, it.long(1), it.double(2)!!)
                }.single()
                val expectedPriv = p.legacyPrivateMarks[ch]
                if (expectedPriv != null && (srv == null || srv.read != expectedPriv)) {
                    assertEquals("seed=$seed phone=${p.id} legacy private chapter $ch must keep private read", expectedPriv, row.first)
                    assertTrue("seed=$seed phone=${p.id} legacy private chapter $ch must retain onlyHere", ch in onlyHereNow)
                } else if (ch !in onlyHereNow) {
                    val srvRead = srv?.read ?: false
                    assertEquals(
                        "seed=$seed phone=${p.id} public chapter $ch read mismatch (srv=$srv, row=$row, trace=${trace.joinToString("; ")})",
                        srvRead,
                        row.first,
                    )
                    assertEquals(
                        "seed=$seed phone=${p.id} public chapter $ch firstReadAt mismatch (srv=$srv, row=$row, trace=${trace.joinToString("; ")})",
                        srv?.firstReadAt,
                        row.second,
                    )
                    if (srv?.progress != null && ch !in incogProgNow) {
                        val expectedProg = if (!srvRead && srv.progress!!.fraction >= 1.0) 0.0 else srv.progress!!.fraction
                        assertTrue(
                            "seed=$seed phone=${p.id} chapter $ch progress=${row.third} vs server=${srv.progress!!.fraction}",
                            abs(row.third - srv.progress!!.fraction) < 1e-4 || abs(row.third - expectedProg) < 1e-4,
                        )
                    }
                }
            }
        }
    }

    @Test fun randomizedMultiDeviceModelConvergesAcrossSeeds() {
        val count = System.getenv("SYNC_FUZZ_SEEDS")?.toIntOrNull()?.coerceAtLeast(1)
            ?: System.getProperty("sync.fuzz.seeds")?.toIntOrNull()?.coerceAtLeast(1)
            ?: 16
        val start = System.getenv("SYNC_FUZZ_START")?.toLongOrNull()
            ?: System.getProperty("sync.fuzz.start")?.toLongOrNull()
            ?: 1L
        val failures = ArrayList<String>()
        for (i in 0L until count.toLong()) {
            val actualSeed = (start + i) * 9973L + 17L
            try {
                runSeed(actualSeed)
            } catch (t: Throwable) {
                val summary = (t.message ?: t.toString()).lineSequence().firstOrNull().orEmpty()
                failures += "seed=$actualSeed: $summary"
            }
        }
        if (failures.isNotEmpty()) {
            throw AssertionError("${failures.size}/$count seeds failed:\n${failures.joinToString("\n")}")
        }
    }

    @Test fun featureOffSequenceProducesExactBeta416EditsOrderAndTimestamps() = runBlocking {
        featureOffSequence(repeatUnread = false)
    }

    @Test fun featureOffRepeatChangesOnlyThePendingMarksTime() = runBlocking {
        featureOffSequence(repeatUnread = true)
    }

    private suspend fun featureOffSequence(repeatUnread: Boolean) {
        val base = 1_700_000_000_000L
        var now = base
        val sentTrace = ArrayList<String>()
        val service = ModelService(nowMillis = base, features = SyncFeatures())
        val tracingRemote = object : SyncRemote by service {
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
                assertNull("No PutChapterMarks may be sent when features are OFF", chapterMarks)
                for (se in edits) {
                    val e = se.edit
                    if (e is SyncEdit.PutChapterState) {
                        sentTrace += "${e.chapterUrl}|read=${e.read?.read}/${e.read?.cause}|first=${e.firstReadAt?.minus(base)}|prog=${e.progress?.fraction}|dt=${se.hlc.wallMillis - base}|c=${se.hlc.counter}"
                    }
                }
                return service.push(deviceId, clientToken, edits, hiddenLock, cursor, chapterMarks)
            }
        }
        val phone = SimPhone(1, service, { now }, Random(42))
        phone.setup(15)
        // Rebind engine to tracingRemote.
        phone.engine = SyncEngine(
            "owner", SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0", "Phone1"),
            phone.store, tracingRemote, SyncClock.wallOnly { now }, Random(42),
        )
        phone.engine.sync()
        sentTrace.clear()

        // Step 1: progress on ch 1 & 2 at +1000
        now = base + 1_000L; service.nowMillis = now
        phone.setProgress(1, 0.45, now)
        phone.setProgress(2, 0.45, now)

        // Step 2: no-op unread on already-unread ch 1 at +1500 (must NOT shift ch 1's progress stamp!)
        now = base + 1_500L; service.nowMillis = now
        phone.mark(false, listOf(1), now)

        // Step 3: 12-chapter bulk mark read (3..14) at +2000
        now = base + 2_000L; service.nowMillis = now
        phone.mark(true, (3..14).toList(), now)

        // Step 4: progress 0.70 on ch 3 at +2500
        now = base + 2_500L; service.nowMillis = now
        phone.setProgress(3, 0.70, now)

        // Step 5: 12-chapter bulk mark unread (3..14) at +3000 (read->unread; firstReadAt = +2000 stays!)
        now = base + 3_000L; service.nowMillis = now
        phone.mark(false, (3..14).toList(), now)

        // A repeat of the still-pending unread is a later command. Unlike
        // the no-op in step 2, it has a real read note waiting for collection.
        if (repeatUnread) {
            now = base + 3_500L; service.nowMillis = now
            phone.mark(false, (3..14).toList(), now)
        }

        // Step 7: legacy private mark on ch 10 (must NOT leave device!)
        now = base + 4_000L; service.nowMillis = now
        phone.seedLegacyPrivateMark(10, read = true, firstReadAt = base - 100_000L)

        // Step 8: progress on ch 15 at +4500
        now = base + 4_500L; service.nowMillis = now
        phone.setProgress(15, 0.25, now)

        phone.engine.sync()

        System.getenv("SYNC_TRACE_FILE")?.let { java.io.File(it).writeText(sentTrace.joinToString("\n") + "\n") }
        if (System.getProperty("sync.print.trace") == "true") {
            println("TRACE_BEGIN")
            sentTrace.forEach { println(it) }
            println("TRACE_END")
        }

        // Without a repeat the trace is exactly beta.416. With one, only
        // the unread moves to +3500. The place and first read keep their dates.
        val expected = buildList {
            add("/c/1|read=null/null|first=null|prog=0.45|dt=1000|c=0")
            add("/c/2|read=null/null|first=null|prog=0.45|dt=1000|c=1")
            if (repeatUnread) {
                add("/c/3|read=null/null|first=2000|prog=0.7|dt=3000|c=0")
                add("/c/3|read=false/EXPLICIT|first=null|prog=null|dt=3500|c=0")
            } else {
                add("/c/3|read=false/EXPLICIT|first=2000|prog=0.7|dt=3000|c=0")
            }
            val at = if (repeatUnread) 3500 else 3000
            for ((index, id) in ((4..9) + (11..14)).withIndex()) {
                add("/c/$id|read=false/EXPLICIT|first=2000|prog=null|dt=$at|c=${index + 1}")
            }
            add("/c/15|read=null/null|first=null|prog=0.25|dt=4500|c=0")
        }
        assertEquals(expected, sentTrace)
    }
}
