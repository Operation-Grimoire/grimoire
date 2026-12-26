package io.grimoire.app.data.sync

import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.reading.place.PlaceArrival
import io.grimoire.reading.place.PlaceOffer
import io.grimoire.reading.place.PlaceRule
import io.grimoire.reading.place.ResumeConflict
import io.grimoire.reading.place.ResumeDecision
import io.grimoire.reading.place.ResumeRule
import io.grimoire.reading.place.StampedPlace
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.Choice
import io.grimoire.reading.sync.DEFAULT_SEED_CHUNK_SIZE
import io.grimoire.reading.sync.EARLIEST_FIRST_READ
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.Membership
import io.grimoire.reading.sync.MonotonicAnchor
import io.grimoire.reading.sync.NovelOverrides
import io.grimoire.reading.sync.NovelSnapshot
import io.grimoire.reading.sync.QueuedEdit
import io.grimoire.reading.sync.ReadCause
import io.grimoire.reading.sync.ReadIntent
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncLimits
import io.grimoire.reading.sync.SyncMirror
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlRow
import io.grimoire.reading.sync.SyncTransaction
import io.grimoire.reading.sync.queue
import java.security.SecureRandom
import java.util.Random
import kotlin.math.abs

/**
 * Keeps the library in the app's tables (`novels`, `categories`, `chapters`) and the
 * sync records in step. The app goes on reading and writing its tables as before.
 *
 * Synced: whether a novel is in the library, its category, the user's rating and the
 * title and author the user gave it; each category; each chapter's read flag, first
 * read, progress and label (title and number); and the chapter opened last in each
 * novel, as where to resume it. Only novels in the library. The default category belongs
 * to the device: a novel in it has no category.
 *
 * **An imported book** syncs when it is keyed by its file (`epub:sha256:<hex>` or
 * `txt:sha256:<hex>`): here under the local source, on the service under
 * [LocalBooks.SOURCE_ID]. One from before books were keyed by their file stays on the
 * device. Its file goes to the Book Locker apart from this mirror (see `BookLockerSync`);
 * a novel that comes from sync without its file here has a row and no chapters until the
 * file is downloaded. Its cover is a file of this device and is not sent.
 *
 * Progress and resumes sync two-way: incoming chapter progress updates `chapters.readProgress`
 * and clears stale local viewport/checkpoint anchors so the reader opens at the synced
 * percentage, while incoming resumes update `reading_history` and `novels.lastReadAt` when
 * newer. Chapter labels (`chapterTitle`, `chapterNumber`) remain one-way: local chapters keep
 * the names and numbers their source gave them.
 *
 * **Text is read as the service takes it** ([SyncLimits]): a title, an author or a
 * name of more than 500 characters is read as its first 500, and an empty author,
 * cover or override as none, and a chapter number below 0 as none. The row keeps what
 * it holds until sync next writes it. A novel or a chapter whose address the service
 * would refuse is not synced.
 *
 * **From the app to sync.** [install] adds triggers that note which row changed, and
 * when, in `sync_changes`. [collect] compares each noted row with what sync knows of
 * it (the stored record with the queued edits applied) and queues an edit for what
 * differs, stamped with the time of the change. A change made and undone queues nothing.
 * [seed] does the same in many short transactions, for a first sync.
 *
 * **From sync to the app.** [stored] writes a record over its row, except a value
 * that an edit still queued sets. A novel the service holds in the library gets a row
 * here if it has none. [removed] takes back a record the service has no longer.
 * Only chapters of a novel in the library here are written.
 *
 * **An edit the service refused** has its answer: it holds no value back, and sync
 * does not count it as known. When its row is next compared with sync, the edit is
 * dropped and what the row says then is queued in its place.
 *
 * **A novel that enters the library**, here or on the service, keeps what the user set
 * on it on this device and takes the rest from sync. That holds for its chapters too,
 * and for a chapter row made later.
 *
 * **What is lost is offered, and what was asked is kept.** A clearly further place that an
 * incoming one replaces, or that arrives while a later one of this device waits, is kept
 * in `kept_places` for the reader ([PlaceRule]). A read or unread mark the user asked for
 * stays in `read_requests` also where it changed nothing: a chapter another device marked
 * the other way before that is not changed here, and an edit says so ([ASKED]). Both
 * tables belong to this device and are never sent.
 *
 * One mirror per store. Its calls come one transaction at a time.
 */
class LibraryMirror(
    private val random: Random = SecureRandom(),
    private val clock: SyncClock = SyncClock.SYSTEM,
    /** Package name for a synced novel's source id, used when applying synced resumes to reading history. */
    private val sourcePackageFor: (Long) -> String? = ::defaultSourcePackageFor,
    /** Human-readable name of an installed source, sent in a novel's snapshot so other devices can name a missing extension. */
    private val sourceNameFor: (Long) -> String? = { null },
    /**
     * Atomically checks whether a chapter row is currently open in the active reader and, if so,
     * defers remote progress reconciliation (`reset = true` when a tombstone removed the record).
     */
    private val deferIfChapterActive: (Long, Boolean) -> Boolean = { _, _ -> false },
    /** Whether a chapter row is open in the reader. The page never moves by itself, so the reader is offered what arrives. */
    private val isChapterOpen: (Long) -> Boolean = { false },
    /** Formats a fallback display name when a synced resume's chapter has no local or remote title. */
    private val fallbackChapterName: (Double?) -> String = ::defaultFallbackChapterName,
    /** The engine's anchor: with it, a wall clock that was set back does not date an edit too early. */
    private val anchor: () -> MonotonicAnchor? = { null },
) : SyncMirror {
    /** The newest note that was there when the transaction began. Later ones are this mirror's own writes. */
    private var before = 0L

    /** The chapter rows of a novel by URL, read once in a transaction: `chapters` has no index on the URL. */
    private val chapterRows = HashMap<Long, Map<String, List<Long>>>()

    /** The rows of the novels in the library by sync id, worked out once in a transaction. */
    private var libraryRows: Map<String, Long>? = null

    /** Novel rows sync put in the library in this transaction. The next [collect] weighs them; until then they are not written. */
    private val entering = HashSet<Long>()

    /**
     * The place sync held for a chapter when the first record arrived that the open reader
     * put off. By the time the reader closes, that record has replaced it.
     */
    private val beforeReader = HashMap<Long, StampedPlace?>()

    private fun forget() {
        chapterRows.clear()
        libraryRows = null
        entering.clear()
    }

    /**
     * Starts noting changes to the library. The first time, it notes the whole library
     * as it is, so the next sync sends it. Call it in a transaction, when sync is set
     * up and at every start after that: it replaces triggers an older version made.
     */
    fun install(sql: SyncSql) {
        watchPrivately(sql)
        val hadMirroredResumes = sql.query(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?",
            listOf(MIRRORED_RESUMES),
        ) { it }.isNotEmpty()
        sql.execute(MIRRORED_RESUMES_TABLE)
        // Rows with neither a history row nor an appliedLastReadAt were left behind by older
        // versions (such as 5b5e2e6d) after a missing-extension novel was later opened locally.
        // Delete them rather than treating them as adopted overrides.
        sql.execute(
            "DELETE FROM $MIRRORED_RESUMES " +
                "WHERE historyRowId IS NULL AND appliedLastReadAt IS NULL",
        )
        // While the notes of a large library wait, each place that is saved still looks for its own.
        sql.execute(CHANGES_INDEX)
        val before = triggers(sql).keys
        val installed = before.isNotEmpty()
        val changed = replaceTriggers(sql, PREFIX, TRIGGERS)
        if (!hadMirroredResumes && hasStoredProgressOrResumes(sql)) {
            sql.execute(
                "$NOTE SELECT '$UPGRADE', 0, '$RECONCILE', $NOW, NULL, NULL WHERE NOT EXISTS " +
                    "(SELECT 1 FROM sync_changes WHERE kind = '$UPGRADE' AND field = '$RECONCILE')",
            )
        }
        if (installed) {
            if (changed) noteImportedBooks(sql)
            // An older version sent no labels, progress or resumes: they go once, for what was read by then.
            if (!before.containsAll(SENDS_WHAT_WAS_READ)) noteWhatWasRead(sql)
            return
        }
        sql.execute("DELETE FROM sync_category_rows WHERE localId NOT IN (SELECT id FROM categories WHERE isDefault = 0)")
        sql.execute("$NOTE SELECT '$CATEGORY', id, '$CHANGED', $NOW, NULL, NULL FROM categories WHERE isDefault = 0 ORDER BY id")
        sql.execute(
            "$NOTE SELECT '$NOVEL', id, '$ENTERED', $NOW, NULL, NULL FROM novels " +
                "WHERE favorite = 1 AND ${synced()} ORDER BY id",
        )
    }

    private fun hasStoredProgressOrResumes(sql: SyncSql): Boolean =
        sql.query("SELECT 1 FROM sync_chapter_states WHERE progress IS NOT NULL LIMIT 1") { it }.isNotEmpty() ||
            sql.query("SELECT 1 FROM sync_resumes LIMIT 1") { it }.isNotEmpty()

    /** An older version left imported books on the device: those keyed by their file enter sync once. */
    private fun noteImportedBooks(sql: SyncSql) = sql.execute(
        "$NOTE SELECT '$NOVEL', id, '$ENTERED', $NOW, NULL, NULL FROM novels " +
            "WHERE favorite = 1 AND sourceId = $LOCAL_SOURCE_ID AND ${synced()} ORDER BY id",
    )

    private fun noteWhatWasRead(sql: SyncSql) {
        sql.execute(
            "$NOTE SELECT '$CHAPTER', c.id, '$BACKFILL', $NOW, NULL, NULL FROM chapters c JOIN novels n ON n.id = c.novelId " +
                "WHERE n.favorite = 1 AND ${synced("n.")} AND (c.read = 1 OR c.firstReadAt IS NOT NULL " +
                "OR c.readProgress > 0) ORDER BY c.id",
        )
        sql.execute(
            "$NOTE SELECT '$RESUME', id, '$BACKFILL', $NOW, NULL, NULL FROM novels WHERE favorite = 1 " +
                "AND ${synced()} AND id IN (SELECT novelId FROM reading_history) ORDER BY id",
        )
    }

    /**
     * Stops noting changes and forgets the notes. Keep category IDs with the library
     * so signing back into the same account does not create duplicate categories.
     */
    fun uninstall(sql: SyncSql) {
        triggers(sql).keys.forEach { sql.execute("DROP TRIGGER $it") }
        sql.execute("DELETE FROM sync_changes")
        sql.execute("DROP INDEX IF EXISTS index_sync_changes_row")
    }

    override suspend fun collect(sql: SyncSql, sync: SyncTransaction) {
        forget()
        before = sql.query("SELECT COALESCE(MAX(id), 0) FROM sync_changes") { it.long(0)!! }.single()
        // Without a sync state nothing can be stamped: the notes wait.
        if (before == 0L || sync.state() == null) return
        val notes = notes(sql)
        val pass = Pass(sql, sync, chaptersIn(notes))
        val settled = pass.settled()
        pass.resumesFollow(notes)
        for (note in notes) if (settled || !note.waits) pass.take(note)?.let { pass.chaptersOf(it, note.at) }
        // What waits for the account's own records stays until a pull has brought them.
        sql.execute("DELETE FROM sync_changes WHERE id <= ?${if (settled) "" else " AND field != '$BACKFILL'"}", listOf(before))
    }

    private fun chaptersIn(notes: Collection<Note>): Set<Long> =
        notes.filter { it.kind == CHAPTER }.mapTo(HashSet()) { it.localId }

    /**
     * Queues what [collect] would, in transactions of at most about [chunkSize] edits.
     * Call it before a sync: the first one sends the whole library, and in one
     * transaction that would keep the app from its database for the whole time.
     *
     * A note is deleted with the last edit it led to, so a seed that stops half way is
     * taken up again by the next one, and an edit already queued is not queued twice.
     * A change made during the seed has a note of its own, for the next [collect].
     */
    suspend fun seed(store: SqlSyncStore, chunkSize: Int = DEFAULT_SEED_CHUNK_SIZE) {
        var found: Seed? = null
        store.seedInChunks(chunkSize) { sql, sync, limit ->
            forget()
            before = sql.query("SELECT COALESCE(MAX(id), 0) FROM sync_changes") { it.long(0)!! }.single()
            if (before == 0L || sync.state() == null) return@seedInChunks false
            val seed = found ?: notes(sql).let { Seed(ArrayDeque(it), chaptersIn(it)) }.also { found = it }
            val pass = Pass(sql, sync, seed.noted)
            if (!seed.resumesFollowed) {
                pass.resumesFollow(seed.notes)
                seed.resumesFollowed = true
            }
            val done = ArrayList<Long>()
            var room = limit
            while (room > 0) {
                val note = seed.notes.firstOrNull() ?: break
                if (note.waits && !pass.settled()) {
                    seed.notes.removeFirst()
                    continue
                }
                if (note.kind == UPGRADE && RECONCILE in note.fields) {
                    val progress = seed.reconcile ?: ReconcileProgress().also { seed.reconcile = it }
                    val step = pass.reconcileStoredPage(progress, room)
                    room -= step.processed
                    if (!step.finished) continue
                    seed.reconcile = null
                    seed.notes.removeFirst()
                    done += note.ids
                    continue
                }
                val entered = seed.entered ?: pass.take(note).also { room-- }
                if (entered != null) {
                    val weighed = pass.chaptersOf(entered, note.at, seed.after, room)
                    room -= weighed.count
                    if (weighed.last != null) {
                        seed.entered = entered
                        seed.after = weighed.last
                        continue
                    }
                }
                seed.entered = null
                seed.after = 0
                seed.notes.removeFirst()
                done += if (pass.settled()) note.ids else note.ids - note.waiting.toSet()
            }
            settle(sql)
            for (some in done.chunked(MAX_ARGUMENTS)) {
                sql.execute("DELETE FROM sync_changes WHERE id IN (${some.joinToString { "?" }})", some)
            }
            seed.notes.isNotEmpty()
        }
    }

    /** How far [seed] has come. It lives as long as the call. */
    private class Seed(val notes: ArrayDeque<Note>, val noted: Set<Long>) {
        /** The novel of the first note when its chapters are being weighed, and the last one that was. */
        var entered: Entered? = null
        var after = 0L
        var resumesFollowed = false

        /** Cursor through a paged one-shot upgrade reconciliation across transactions. */
        var reconcile: ReconcileProgress? = null
    }

    /** Cursor through stored chapter progress (phase 0) and resumes (phase 1) during upgrade reconciliation. */
    private class ReconcileProgress(var phase: Int = 0, var afterId: String = "")

    /** One bounded page of upgrade reconciliation. */
    private class ReconcileStep(val processed: Int, val finished: Boolean)

    /** A novel that came into sync: its chapters are to be weighed too. */
    private class Entered(val novelId: String, val localId: Long)

    /** Chapters weighed in one go. [last] is the row to go on after, or null when there are no more. */
    private class Weighed(val count: Int, val last: Long?)

    override suspend fun stored(sql: SyncSql, sync: SyncTransaction, record: SyncRecord) = stored(sql, sync, record, null)

    override suspend fun stored(sql: SyncSql, sync: SyncTransaction, record: SyncRecord, previous: SyncRecord.ChapterState?) {
        val pass = Pass(sql, sync, emptySet())
        when (record) {
            is SyncRecord.Novel -> pass.show(record)
            is SyncRecord.Category -> pass.show(record)
            is SyncRecord.ChapterState -> pass.show(record, known = previous.place())
            is SyncRecord.Resume -> pass.show(record)
            is SyncRecord.Deleted, is SyncRecord.Other -> Unit
        }
    }

    /**
     * The service has the record no longer: a category was deleted, or a restore took
     * the account back to before the record was made. A category goes here too. A
     * novel leaves the library and a chapter is unread, and both keep their rows.
     */
    override suspend fun removed(sql: SyncSql, sync: SyncTransaction, record: SyncRecord) {
        val pass = Pass(sql, sync, emptySet())
        when (record) {
            is SyncRecord.Novel -> pass.show(record.copy(inLibrary = false))
            is SyncRecord.Category -> pass.remove(record)
            is SyncRecord.ChapterState -> pass.show(
                record.copy(read = false, firstReadAt = null, progress = ChapterProgress(0.0)),
                removing = true,
            )
            is SyncRecord.Resume -> pass.remove(record)
            is SyncRecord.Deleted, is SyncRecord.Other -> Unit
        }
    }

    /** What comes now is older than some requests, and still wins: the account was put back on purpose. */
    override suspend fun accountReset(sql: SyncSql, sync: SyncTransaction) {
        sql.execute("DELETE FROM $READ_REQUESTS WHERE onlyHere = 0")
    }

    /** Reconciles waiting local resumes against pulled read marks and remote resumes before pushing. */
    override suspend fun pulled(sql: SyncSql, sync: SyncTransaction) {
        Pass(sql, sync, emptySet()).reconcileResumes()
    }

    /**
     * Reconciles stored remote progress for [localId] after the active reader closes without
     * writing newer local progress. When [reset] is true and no newer stored progress exists,
     * clears local progress, legacy offsets, and portable checkpoint. Runs in one sync
     * transaction, collecting pending notes first and settling mirror writes so no compensating
     * edit is queued.
     */
    suspend fun reconcileDeferredChapter(store: SqlSyncStore, localId: Long, reset: Boolean = false) {
        store.seedInChunks(1) { sql, sync, _ ->
            collect(sql, sync)
            Pass(sql, sync, emptySet()).reconcileChapterProgress(localId, reset)
            settle(sql)
            false
        }
    }

    override suspend fun settle(sql: SyncSql) {
        forget()
        sql.execute("DELETE FROM sync_changes WHERE id > ? AND field NOT IN ('$ENTERED', '$BACKFILL', '$ASKED')", listOf(before))
    }

    /** One row that changed: what changed in it, and when it last did. */
    private class Note(val kind: String, val localId: Long, val left: Pair<Long, String>?) {
        val ids = ArrayList<Long>()

        /** Those of [ids] that are [BACKFILL] notes: before a full pull ends they stay. */
        val waiting = ArrayList<Long>()
        val fields = HashSet<String>()
        var at = 0L

        /** The address of the chapter opened last, of a [RESUME] note that names one. */
        var opened: String? = null
        /** Latest `sync_changes.id` for an [OPENED] note on this novel. */
        var openedId = 0L

        /** The addresses the chapter had before, of a [CHAPTER] note that names them. */
        val moved = LinkedHashSet<String>()

        /** Only asks what sync lacks: it is weighed once sync holds what the account has. */
        val waits get() = fields == setOf(BACKFILL)
    }

    /** The notes up to [before], one for each row, in the order of each row's last change. */
    private fun notes(sql: SyncSql): Collection<Note> {
        val notes = LinkedHashMap<Any, Note>()
        sql.query(
            "SELECT kind, localId, field, at, sourceId, url, id FROM sync_changes WHERE id <= ? ORDER BY id", listOf(before),
        ) { row ->
            val kind = row.text(0)!!
            val localId = row.long(1)!!
            val field = row.text(2)!!
            // A novel that left is known by what it was, not by its row.
            val left = if (field == LEFT) row.long(4)!! to row.text(5)!! else null
            val key: Any = left ?: (kind to localId)
            val note = notes.remove(key) ?: Note(kind, localId, left)
            note.ids += row.long(6)!!
            if (field == BACKFILL) note.waiting += row.long(6)!!
            note.fields += field
            if (field == OPENED) {
                note.opened = row.text(5) ?: note.opened
                note.openedId = maxOf(note.openedId, row.long(6)!!)
            }
            if (field == NEW) row.text(5)?.let { note.moved += it }
            note.at = maxOf(note.at, row.long(3)!!)
            notes[key] = note
        }
        return notes.values
    }

    private class NovelRow(
        val localId: Long,
        val sourceId: Long,
        val url: String,
        val inLibrary: Boolean,
        /** The address when there is no title: what a device shows for a novel that came with none. */
        val title: String,
        val author: String?,
        val cover: String?,
        /** Null in the default category, and when the row names a category that is not there. */
        val category: Long?,
        /** Null when the row holds a value that is not a rating. */
        val rating: Int?,
        val overrides: NovelOverrides,
    ) {
        /** The novel's source on the service: [LocalBooks.SOURCE_ID] for an imported book. Null when it is not synced. */
        val wireSource: Long? = wireSource(sourceId, url)

        /** An imported book from before books were keyed by their file stays on the device, and so does a novel whose address the service would refuse. */
        val synced get() = wireSource != null && SyncLimits.url(url) != null

        /** Its sync id. Only for one that is [synced]. */
        val novelId get() = SyncIds.novelId(checkNotNull(wireSource), url)

        /** An imported book's cover is a file on this device: another one could not show it. */
        val sentCover get() = cover.takeUnless { sourceId == LOCAL_SOURCE_ID }
    }

    /** A category with an empty name has a space for one: the service takes no empty name. */
    private class CategoryRow(val localId: Long, val name: String, val order: Int, val hidden: Boolean)

    private data class ChapterRow(
        val localId: Long,
        val url: String,
        val read: Boolean,
        val firstReadAt: Long?,
        val label: Label,
        /** Null when the row holds a value that is not a fraction. */
        val progress: Double?,
        val novelLocalId: Long,
        val rawName: String,
        val rawChapterNumber: Double,
    )

    /** What a chapter is called. The source may give no title, no number, or neither. */
    private data class Label(val title: String?, val number: Double?) {
        val isEmpty get() = title == null && number == null
    }

    /** What sync knows of a novel: its record with the queued edits applied. */
    private class KnownNovel(record: SyncRecord.Novel?) {
        var inLibrary = record?.inLibrary ?: false
        val revision = record?.membershipRevision ?: 0
        var category = record?.categoryId
        var rating = record?.rating
        var overrides = record?.overrides ?: NovelOverrides()
        var snapshot = record?.snapshot
        val sourceName get() = snapshot?.sourceName?.takeIf { it.isNotBlank() }

        /** The fields a queued edit sets. */
        val waiting = HashSet<String>()

        /** The fields of edits the service refused, dropped now: the row is asked about them again. */
        val refused = HashSet<String>()
    }

    private class KnownCategory(val name: String?, val order: Int?, val hidden: Boolean?)

    /** [noted] are the chapter rows with a note of their own in this transaction. */
    private inner class Pass(private val sql: SyncSql, private val sync: SyncTransaction, private val noted: Set<Long>) {
        private val records = SyncRecords(sql)
        private var settledState: Boolean? = null
        private var incognitoState: Boolean? = null
        private var incognitoProgressTablePresent: Boolean? = null
        private var mirroredResumesTablePresent: Boolean? = null

        private fun isIncognito(): Boolean = incognitoState ?: (
            sql.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?", listOf(INCOGNITO)) { it }.isNotEmpty() &&
                sql.query("SELECT 1 FROM $INCOGNITO LIMIT 1") { it }.isNotEmpty()
            ).also { incognitoState = it }

        private fun hasIncognitoProgressTable(): Boolean = incognitoProgressTablePresent ?: sql.query(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?",
            listOf(INCOGNITO_PROGRESS),
        ) { it }.isNotEmpty().also { incognitoProgressTablePresent = it }

        private fun hasMirroredResumesTable(): Boolean = mirroredResumesTablePresent ?: sql.query(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?",
            listOf(MIRRORED_RESUMES),
        ) { it }.isNotEmpty().also { mirroredResumesTablePresent = it }

        private fun isIncognitoProgress(chapterId: Long): Boolean = hasIncognitoProgressTable() &&
            sql.query("SELECT 1 FROM $INCOGNITO_PROGRESS WHERE chapterId = ?", listOf(chapterId)) { it }.isNotEmpty()

        /**
         * Sync holds every record the account had when this device last pulled all of them.
         * Before that, a record missing here may be on the service: what fills a gap waits.
         */
        suspend fun settled(): Boolean = settledState ?: (sync.state()?.let { it.cursor != null && !it.fullResync } == true)
            .also { settledState = it }

        /** Weighs the row again once [settled]. */
        private fun later(kind: String, localId: Long) = sql.execute(
            "$NOTE SELECT ?, ?, '$BACKFILL', $NOW, NULL, NULL WHERE NOT EXISTS " +
                "(SELECT 1 FROM sync_changes WHERE kind = ? AND localId = ? AND field = '$BACKFILL')",
            listOf(kind, localId, kind, localId),
        )

        // ---- What the app's rows say ----

        private fun novelRow(where: String, vararg args: Any?): NovelRow? = sql.query(
            "SELECT n.id, n.sourceId, n.url, n.favorite, n.title, n.author, n.thumbnailUrl, " +
                "(SELECT c.id FROM categories c WHERE c.id = n.categoryId AND c.isDefault = 0), " +
                "n.userRating, n.overrideTitle, n.overrideAuthor FROM novels n WHERE $where",
            args.toList(),
        ) {
            NovelRow(
                localId = it.long(0)!!, sourceId = it.long(1)!!, url = it.text(2)!!, inLibrary = it.long(3) != 0L,
                title = SyncLimits.text(it.text(4)) ?: SyncLimits.text(it.text(2)).orEmpty(),
                author = SyncLimits.text(it.text(5)), cover = SyncLimits.url(it.text(6)), category = it.long(7),
                rating = it.long(8)?.takeIf { rating -> rating in 1..10 }?.toInt(),
                overrides = NovelOverrides(SyncLimits.text(it.text(9)), SyncLimits.text(it.text(10))),
            )
        }.firstOrNull()

        private fun categoryRow(localId: Long): CategoryRow? = sql.query(
            "SELECT id, name, `order`, isHidden FROM categories WHERE id = ? AND isDefault = 0", listOf(localId),
        ) {
            CategoryRow(
                it.long(0)!!, SyncLimits.text(it.text(1)) ?: NO_NAME, it.long(2)!!.coerceIn(0, MAX_ORDER).toInt(), it.long(3) != 0L,
            )
        }.firstOrNull()

        /** Reads a row of [CHAPTER_COLUMNS]. */
        private fun chapterRow(row: SyncSqlRow) = ChapterRow(
            row.long(0)!!, row.text(1)!!, row.long(2) != 0L, row.long(3),
            Label(SyncLimits.chapterTitle(row.text(4)), SyncLimits.chapterNumber(row.float(5))),
            row.float(6)?.takeIf { it in 0.0..1.0 },
            row.long(7)!!,
            row.text(4).orEmpty(),
            row.double(5) ?: -1.0,
        )

        /** The app keeps a Float: 12.1 is sent as 12.1, and not as the nearest Float written out in full. */
        private fun SyncSqlRow.float(column: Int): Double? = double(column)?.toFloat()?.toString()?.toDouble()

        /** The row of the category with this sync id, if it has one here. */
        private fun categoryRowOf(id: String?): Long? = if (id == null) null else sql.query(
            "SELECT m.localId FROM sync_category_rows m JOIN categories c ON c.id = m.localId WHERE m.id = ?", listOf(id),
        ) { it.long(0)!! }.firstOrNull()

        private fun categoryIdOf(localId: Long): String? =
            sql.query("SELECT id FROM sync_category_rows WHERE localId = ?", listOf(localId)) { it.text(0)!! }.firstOrNull()

        private fun hasUncollectedNote(kind: String, localId: Long, field: String): Boolean = sql.query(
            "SELECT 1 FROM sync_changes WHERE kind = ? AND localId = ? AND field = ? AND id <= ? LIMIT 1",
            listOf(kind, localId, field, before),
        ) { it }.isNotEmpty()

        /**
         * Finds the local novel row with mirrored resume provenance for [novelId], regardless of
         * whether the novel is still marked favorite (a restore removes the novel before its resume).
         */
        private fun mirroredResumeNovelRow(novelId: String): Long? {
            if (!hasMirroredResumesTable()) return null
            return sql.query(
                "SELECT n.id, n.sourceId, n.url FROM $MIRRORED_RESUMES m JOIN novels n ON n.id = m.novelId WHERE ${synced("n.")}",
            ) { row ->
                val id = wireSource(row.long(1)!!, row.text(2)!!)?.let { SyncIds.novelId(it, row.text(2)!!) }
                if (id == novelId) row.long(0)!! else null
            }.firstOrNull { it != null }
        }
        private fun libraryRow(novelId: String): Long? {
            val rows = libraryRows ?: sql.query(
                "SELECT id, sourceId, url FROM novels WHERE favorite = 1 AND ${synced()}",
            ) { row -> wireSource(row.long(1)!!, row.text(2)!!)?.let { SyncIds.novelId(it, row.text(2)!!) to row.long(0)!! } }
                .filterNotNull().toMap().also { libraryRows = it }
            return rows[novelId]
        }

        // ---- What sync knows ----

        /**
         * The edits queued for a record: first those that wait for the service's
         * answer, then those it refused. A refused edit has its answer. With
         * [weighing], the row is being compared with sync, and what it says now
         * takes the place of the refused edits: they leave the queue.
         */
        private suspend fun queued(ref: RecordRef, weighing: Boolean = false): Pair<List<SyncEdit>, List<SyncEdit>> {
            val (refused, waiting) = sync.queuedFor(ref, 0).partition { it.rejection != null }
            if (weighing && refused.isNotEmpty()) sync.dequeue(refused.map { it.position })
            return waiting.map { it.edit } to refused.map { it.edit }
        }

        private suspend fun waiting(ref: RecordRef, weighing: Boolean = false): List<SyncEdit> = queued(ref, weighing).first

        private suspend fun known(novelId: String, weighing: Boolean = false): KnownNovel {
            val known = KnownNovel(records.novel(novelId))
            val (waiting, refused) = queued(RecordRef(RecordKind.NOVEL, novelId), weighing)
            if (weighing) {
                for (edit in refused.filterIsInstance<SyncEdit.PutNovel>()) {
                    if (edit.membership != null) known.refused += MEMBERSHIP
                    if (edit.category != null) known.refused += IN_CATEGORY
                    if (edit.rating != null) known.refused += RATING
                    if (edit.overrides != null) known.refused += OVERRIDES
                }
            }
            for (edit in waiting) {
                if (edit !is SyncEdit.PutNovel) continue
                edit.membership?.let { known.inLibrary = it.inLibrary; known.waiting += MEMBERSHIP }
                edit.snapshot?.let { known.snapshot = it }
                edit.category?.let { known.category = (it as? Choice.Set)?.value; known.waiting += IN_CATEGORY }
                edit.rating?.let { known.rating = (it as? Choice.Set)?.value; known.waiting += RATING }
                edit.overrides?.let { known.overrides = it; known.waiting += OVERRIDES }
            }
            return known
        }

        /** Null when neither the service nor the queue has the category, or the queue deletes it. */
        private suspend fun knownCategory(id: String): KnownCategory? {
            var known = records.category(id)?.let { KnownCategory(it.name, it.order, it.hidden) }
            for (edit in waiting(RecordRef(RecordKind.CATEGORY, id), weighing = true)) {
                known = when (edit) {
                    is SyncEdit.PutCategory ->
                        KnownCategory(edit.name ?: known?.name, edit.order ?: known?.order, edit.hidden ?: known?.hidden)
                    is SyncEdit.DeleteCategory -> null
                    else -> known
                }
            }
            return known
        }

        // ---- From the app to sync ----

        /** Compares the row of [note] with sync. Returns the novel whose chapters are to be weighed next, if any. */
        suspend fun take(note: Note): Entered? {
            when {
                note.left != null -> novelLeft(note.left.first, note.left.second, note.at)
                note.kind == NOVEL -> return novelChanged(note.localId, note.fields, note.at)
                note.kind == CATEGORY -> categoryChanged(note.localId, note.at)
                note.kind == CHAPTER -> chapterChanged(note.localId, note.fields, note.at)
                note.kind == RESUME -> resumed(note.localId, note.opened, note.at, note.openedId)
                note.kind == UPGRADE && RECONCILE in note.fields -> reconcileStoredState()
            }
            return null
        }

        private suspend fun reconcileStoredState() {
            val progress = ReconcileProgress()
            while (!reconcileStoredPage(progress, DEFAULT_SEED_CHUNK_SIZE).finished) Unit
        }

        suspend fun reconcileStoredPage(progress: ReconcileProgress, limit: Int): ReconcileStep {
            var remaining = limit
            var processed = 0
            if (progress.phase == 0) {
                val ids = sql.query(
                    "SELECT id FROM sync_chapter_states WHERE progress IS NOT NULL AND id > ? ORDER BY id LIMIT ?",
                    listOf(progress.afterId, remaining.toLong()),
                ) { it.text(0)!! }
                for (id in ids) {
                    records.chapterState(id)?.takeIf { it.progress != null }?.let {
                        show(it, progressOnly = true, respectUncollectedNotes = true)
                    }
                }
                processed += ids.size
                remaining -= ids.size
                if (ids.size >= limit) {
                    progress.afterId = ids.last()
                    return ReconcileStep(processed, finished = false)
                }
                progress.phase = 1
                progress.afterId = ""
            }
            if (remaining <= 0) return ReconcileStep(processed, finished = false)
            val resumeLimit = remaining
            val resumeIds = sql.query(
                "SELECT id FROM sync_resumes WHERE id > ? ORDER BY id LIMIT ?",
                listOf(progress.afterId, resumeLimit.toLong()),
            ) { it.text(0)!! }
            for (id in resumeIds) {
                records.resume(id)?.let { show(it, respectUncollectedNotes = true) }
            }
            processed += resumeIds.size
            if (resumeIds.size >= resumeLimit) {
                progress.afterId = resumeIds.last()
                return ReconcileStep(processed, finished = false)
            }
            return ReconcileStep(processed, finished = true)
        }

        suspend fun reconcileChapterProgress(localId: Long, reset: Boolean = false) {
            val known = beforeReader.remove(localId)
            val found = sql.query(
                "SELECT c.url, n.sourceId, n.url FROM chapters c JOIN novels n ON n.id = c.novelId " +
                    "WHERE c.id = ? AND n.favorite = 1 AND ${synced("n.")}",
                listOf(localId),
            ) { row ->
                val chapterUrl = SyncLimits.url(row.text(0))
                val novelUrl = SyncLimits.url(row.text(2))
                val wire = novelUrl?.let { wireSource(row.long(1)!!, it) }
                if (chapterUrl != null && novelUrl != null && wire != null) {
                    val novelId = SyncIds.novelId(wire, novelUrl)
                    Triple(novelId, SyncIds.chapterId(novelId, chapterUrl), chapterUrl)
                } else null
            }.firstOrNull() ?: return
            val (novelId, chapterId, chapterUrl) = found
            val stored = records.chapterState(chapterId)
            when {
                stored?.progress != null -> show(stored, progressOnly = true, known = known)
                reset -> show(
                    SyncRecord.ChapterState(
                        chapterId = chapterId,
                        novelId = novelId,
                        chapterUrl = chapterUrl,
                        read = false,
                        progress = ChapterProgress(0.0),
                        seq = 0,
                        hlc = Hlc(0, 0, ""),
                    ),
                    progressOnly = true,
                    removing = true,
                )
            }
        }

        /**
         * Queues [edit] with the time of the note it comes from. A note has only the wall
         * clock's time, so its monotonic time is reckoned back from now by its age. An age
         * below zero says the clock was set back since: the change is then taken as made now.
         */
        private suspend fun queue(edit: SyncEdit, at: Long) {
            sync.queue(edit, at, monotonicAt(at), clock.generation(), anchor())
        }

        private fun monotonicAt(at: Long): Long? =
            clock.monotonicMillis()?.let { it - (clock.wallMillis() - at).coerceAtLeast(0) }

        /**
         * A first read made now, by the service's time. The app dates it by the wall clock,
         * which can be years off. One dated at another time than the change of its row is
         * older than this change, and nothing is known of the clock it was dated by.
         */
        private suspend fun firstRead(shown: Long, changed: Boolean, at: Long): Long {
            if (!changed || abs(at - shown) > SAME_MOMENT) return shown
            val state = sync.state()?.takeIf { it.serverTime != null } ?: return shown
            val off = state.time(at, monotonicAt(at), clock.generation(), anchor()) - at
            return if (abs(off) > Hlc.MAX_AHEAD_MILLIS) shown + off else shown
        }

        private fun installedSourceName(sourceId: Long): String? =
            if (sourceId == LOCAL_SOURCE_ID) null
            else SyncLimits.text(sourceNameFor(sourceId)?.trim())?.trimEnd()?.takeIf { it.isNotEmpty() }

        /** Returns the novel when it came into sync, so that its chapters are weighed too. */
        private suspend fun novelChanged(localId: Long, fields: Set<String>, at: Long): Entered? {
            // A row that is gone has said so in a note of its own.
            val row = novelRow("n.id = ?", localId) ?: return null
            if (!row.synced) return null
            val id = row.novelId
            val known = known(id, weighing = true)
            val nothing = SyncEdit.PutNovel(id, checkNotNull(row.wireSource), row.url)
            // What the user changed here, and what the service refused: both are asked about.
            val asked = fields + known.refused
            if (!row.inLibrary) {
                if (MEMBERSHIP in asked && known.inLibrary) {
                    queue(nothing.copy(membership = Membership(false, known.revision)), at)
                }
                return null
            }
            val entering = MEMBERSHIP in fields || ENTERED in fields
            // The user set it here: it changed, or the novel comes in with a value of its own.
            fun mine(field: String, unset: Boolean) = field in asked || (entering && !unset)
            var edit = nothing
            val installedSource = installedSourceName(row.sourceId)
            // In the library here and not on the service: said with whatever else there is to say.
            if (!known.inLibrary) {
                edit = edit.copy(
                    membership = Membership(true, known.revision),
                    snapshot = NovelSnapshot(row.title, row.author, row.sentCover, installedSource ?: known.sourceName),
                )
            }
            val category = categoryRowOf(known.category)
            if (row.category != category) {
                if (mine(IN_CATEGORY, row.category == null)) {
                    edit = edit.copy(category = row.category?.let { Choice.Set(categoryId(it, at)) } ?: Choice.Clear)
                } else if (entering) {
                    sql.execute("UPDATE novels SET categoryId = ? WHERE id = ?", listOf(category, localId))
                }
            }
            if (row.rating != known.rating) {
                if (mine(RATING, row.rating == null)) {
                    edit = edit.copy(rating = row.rating?.let { Choice.Set(it) } ?: Choice.Clear)
                } else if (entering) {
                    sql.execute("UPDATE novels SET userRating = ? WHERE id = ?", listOf(known.rating?.toLong(), localId))
                }
            }
            if (row.overrides != known.overrides) {
                if (mine(OVERRIDES, row.overrides == NovelOverrides())) {
                    edit = edit.copy(overrides = row.overrides)
                } else if (entering) {
                    sql.execute(
                        "UPDATE novels SET overrideTitle = ?, overrideAuthor = ? WHERE id = ?",
                        listOf(known.overrides.title, known.overrides.author, localId),
                    )
                }
            }
            if (edit != nothing) {
                // Fill in a missing source name when another edit is already going out, without
                // re-uploading untouched novels or overwriting a name sync already knows.
                if (edit.snapshot == null && known.sourceName == null && installedSource != null) {
                    edit = edit.copy(
                        snapshot = NovelSnapshot(
                            title = row.title,
                            author = row.author ?: known.snapshot?.author,
                            coverUrl = row.sentCover ?: known.snapshot?.coverUrl,
                            sourceName = installedSource,
                        ),
                    )
                }
                queue(edit, at)
            }
            if (!entering) return null
            if (settled()) {
                resume(id, localId, null, at)
            } else if (sql.query("SELECT 1 FROM reading_history WHERE novelId = ? LIMIT 1", listOf(localId)) { it }.isNotEmpty()) {
                later(RESUME, localId)
            }
            records.resume(id)?.let { show(it) }
            return Entered(id, localId)
        }

        /**
         * Weighs at most [limit] chapters of [novel], by row, from the one after [after].
         * When sync holds no chapter of the novel, only those with something to say are read.
         */
        suspend fun chaptersOf(novel: Entered, at: Long, after: Long = 0, limit: Int = Int.MAX_VALUE): Weighed {
            val chapters = sql.query(
                "SELECT $CHAPTER_COLUMNS FROM chapters c WHERE c.novelId = ? AND c.id > ? AND (c.read = 1 OR c.firstReadAt IS NOT NULL " +
                    "OR c.readProgress > 0 OR EXISTS (SELECT 1 FROM sync_chapter_states WHERE novelId = ?)) ORDER BY c.id LIMIT ?",
                listOf(novel.localId, after, novel.novelId, limit.toLong()), ::chapterRow,
            )
            // A chapter with its own note has its turn, at the time of its own change.
            for (chapter in chapters) if (chapter.localId !in noted) chapterChanged(novel.novelId, chapter, emptySet(), at)
            return Weighed(chapters.size, if (chapters.size < limit) null else chapters.lastOrNull()?.localId ?: after)
        }

        /** A novel in the library lost its row, or its row now names another novel. */
        private suspend fun novelLeft(sourceId: Long, url: String, at: Long) {
            if (novelRow("n.sourceId = ? AND n.url = ?", sourceId, url)?.inLibrary == true) return
            val wire = wireSource(sourceId, url) ?: return
            val id = SyncIds.novelId(wire, url)
            val known = known(id, weighing = true)
            if (known.inLibrary) queue(SyncEdit.PutNovel(id, wire, url, Membership(false, known.revision)), at)
        }

        private suspend fun categoryChanged(localId: Long, at: Long) {
            val row = categoryRow(localId)
            val id = categoryIdOf(localId)
            if (row == null) {
                // Deleted, or made the default category.
                id ?: return
                sql.execute("DELETE FROM sync_category_rows WHERE localId = ?", listOf(localId))
                if (knownCategory(id) != null) queue(SyncEdit.DeleteCategory(id), at)
                return
            }
            if (id == null) {
                create(row, at)
                return
            }
            val known = knownCategory(id)
            val nothing = SyncEdit.PutCategory(id)
            val edit = nothing.copy(
                name = row.name.takeIf { it != known?.name },
                order = row.order.takeIf { it != known?.order },
                hidden = row.hidden.takeIf { it != known?.hidden },
            )
            if (edit != nothing) queue(edit, at)
        }

        /** The sync id of a category row. A category sync has not heard of is queued first. */
        private suspend fun categoryId(localId: Long, at: Long): String =
            categoryIdOf(localId) ?: create(checkNotNull(categoryRow(localId)), at)

        private suspend fun create(row: CategoryRow, at: Long): String {
            val id = SyncIds.newCategoryId(random)
            sql.execute("INSERT INTO sync_category_rows (localId, id) VALUES (?, ?)", listOf(row.localId, id))
            queue(SyncEdit.PutCategory(id, row.name, row.order, row.hidden), at)
            return id
        }

        private suspend fun chapterChanged(localId: Long, fields: Set<String>, at: Long) {
            val found = sql.query(
                "SELECT $CHAPTER_COLUMNS, n.sourceId, n.url FROM chapters c JOIN novels n ON n.id = c.novelId " +
                    "WHERE c.id = ? AND n.favorite = 1 AND ${synced("n.")}",
                listOf(localId),
            ) { row ->
                chapterRow(row) to SyncLimits.url(row.text(9))?.let { url -> wireSource(row.long(8)!!, url)?.let { SyncIds.novelId(it, url) } }
            }.firstOrNull() ?: return
            chapterChanged(found.second ?: return, found.first, fields, at)
        }

        /**
         * [fields] names nothing that changed for a chapter that only came into sync, with
         * its novel or as a new row: one nobody has read here takes what sync knows.
         */
        private suspend fun chapterChanged(novelId: String, stored: ChapterRow, noted: Set<String>, at: Long) {
            if (SyncLimits.url(stored.url) == null) return
            var row = stored
            var fields = noted
            val id = SyncIds.chapterId(novelId, row.url)
            val record = records.chapterState(id)
            var read = record?.read ?: false
            var firstReadAt = record?.firstReadAt
            var fraction = record?.progress?.fraction
            var label = Label(record?.chapterTitle, record?.chapterNumber)
            val (waiting, refused) = queued(RecordRef(RecordKind.CHAPTER_STATE, id), weighing = true)
            for (edit in waiting) {
                if (edit !is SyncEdit.PutChapterState) continue
                edit.read?.let { read = it.read }
                firstReadAt = earliest(firstReadAt, edit.firstReadAt)
                edit.progress?.let { fraction = it.fraction }
                Label(edit.chapterTitle, edit.chapterNumber).takeUnless { it.isEmpty }?.let { label = it }
            }
            if (isOnlyHere(row.localId)) {
                if (row.read && PROGRESS in fields && (row.progress ?: 0.0) >= 1.0 && !isIncognitoProgress(row.localId)) {
                    // Read to its end once more, where everybody may know. That is its first read then.
                    row = row.copy(firstReadAt = forgetOnlyHere(row, at))
                    fields = fields + READ
                } else {
                    // Sync says the same by now, or it is not told: either way the row has nothing to say.
                    // Of the address the chapter has just come to, sync may only not have heard yet.
                    if (row.read == read && (NEW !in fields || record != null || waiting.isNotEmpty())) forgetOnlyHere(row, firstReadAt)
                    row = row.copy(read = read, firstReadAt = firstReadAt)
                    fields = fields - READ
                }
            }
            val normalizedFraction = fraction?.asProgress()
            // What the user asked for before sync knew otherwise is a change of theirs too.
            val asked = ASKED in fields || (READ !in fields && record != null && read != row.read && opposes(row, record))
            // What the service refused is asked about again, as for a novel.
            val changed = READ in fields || asked || (fields.any { it == PROGRESS || it == LABEL } &&
                refused.any { it is SyncEdit.PutChapterState && (it.read != null || it.firstReadAt != null) })
            // Progress made here, or that of a chapter sync has none for. A gap in what sync holds
            // is filled only once sync has pulled all the account has: the service may have one.
            val settled = settled()
            // Progress made in incognito stays on the device.
            val shareable = row.progress?.takeIf { !isIncognitoProgress(row.localId) }
            val gap = shareable?.takeIf { it > 0 && fraction == null && PROGRESS !in fields }
            // A chapter that came to this address may have a place here, and another device one there: the
            // further one counts for both.
            val further = NEW in fields && shareable != null && normalizedFraction != null && shareable > normalizedFraction
            val progress = shareable
                ?.takeIf { it != normalizedFraction && (PROGRESS in fields || (settled && gap != null) || further) }
                ?.let { ChapterProgress(it) }
            // A new or entering chapter without progress here takes what sync has. One that came to this
            // address takes it when it is further.
            val enteringChapter = NEW in fields || fields.isEmpty()
            val wantsAdopt = normalizedFraction?.takeIf {
                enteringChapter && PROGRESS !in fields &&
                    (row.progress == null || row.progress == 0.0 || (NEW in fields && it > row.progress)) &&
                    it != row.progress && !(isIncognito() && isIncognitoProgress(row.localId))
            }
            val adoptedProgress = wantsAdopt?.takeUnless { deferIfChapterActive(row.localId, false) }
            // The label goes with whatever else there is to say. By itself it goes when the source
            // renames a chapter, and for a chapter sync knows without one, as an older version left it.
            val known = record != null || waiting.isNotEmpty()
            val unlabelled = !row.label.isEmpty && known && label.isEmpty
            val relabelled = !row.label.isEmpty && known && row.label != label && ((settled && label.isEmpty) || LABEL in fields)
            if (!settled && (gap != null || unlabelled)) later(CHAPTER, row.localId)
            val edit = SyncEdit.PutChapterState(
                id, novelId, row.url, progress = progress, chapterTitle = row.label.title, chapterNumber = row.label.number,
            )
            if (!changed && !row.read && row.firstReadAt == null) {
                val readChanged = read || firstReadAt != null
                when {
                    adoptedProgress != null && readChanged -> writeChapterState(row.localId, read, firstReadAt, adoptedProgress)
                    adoptedProgress != null -> writeSyncedProgress(row.localId, adoptedProgress)
                    readChanged -> sql.execute(
                        "UPDATE chapters SET read = ?, firstReadAt = ? WHERE id = ?",
                        listOf(if (read) 1L else 0L, firstReadAt, row.localId),
                    )
                }
                if (readChanged) wroteRead(row.localId)
                if (progress != null || relabelled) queue(edit, at)
                if (NEW in fields) reconcileStoredResume(novelId, id, row)
                return
            }
            if (adoptedProgress != null) writeSyncedProgress(row.localId, adoptedProgress)
            val earliest = firstReadAt
            val shown = row.firstReadAt?.let { if (earliest == null) firstRead(it, changed, at) else it }
            // A chapter that moved to an address sync knows as read, from a device that has the new list,
            // is read here too. That it was unread at its old address is no news about the new one.
            if (NEW in fields && !changed && read && !row.read) {
                sql.execute("UPDATE chapters SET read = 1 WHERE id = ?", listOf(row.localId))
                wroteRead(row.localId)
            }
            val shownRead = row.read || (NEW in fields && !changed && read)
            // The row says what is sent, or the wrong time would be sent again as the earlier one.
            if (shown != row.firstReadAt) sql.execute("UPDATE chapters SET firstReadAt = ? WHERE id = ?", listOf(shown, row.localId))
            val said = edit.copy(
                read = ReadIntent(shownRead, if (changed) ReadCause.EXPLICIT else ReadCause.BULK).takeIf { shownRead != read },
                // The service keeps the earliest first read, and refuses one before the app existed.
                firstReadAt = shown?.takeIf { it >= EARLIEST_FIRST_READ && (earliest == null || it < earliest) },
            )
            if (said.read != null || said.firstReadAt != null || progress != null || relabelled) {
                // An answer without the mark would carry the time of this edit, and seem newer than the request.
                val again = said.read == null && READ in fields && askedAt(row) != null
                queue(if (again) said.copy(read = ReadIntent(shownRead, ReadCause.EXPLICIT)) else said, at)
                // The edit carries the time of the request to the service, where an older mark loses against it.
                if (asked && (said.read != null || again)) forgetAsked(row.localId)
            }
            if (NEW in fields) reconcileStoredResume(novelId, id, row)
        }

        private suspend fun reconcileStoredResume(novelId: String, chapterId: String, row: ChapterRow) {
            val stored = records.resume(novelId) ?: return
            if (stored.chapterId == chapterId) applyResume(stored, row.novelLocalId, row)
        }

        /**
         * Of the chapters in [notes] that got another address, sends the one its novel is resumed at
         * again: it has another id now. With the time of the resume it replaces, so that it does not
         * win from a chapter opened since on another device. A stamp is never older than the last
         * one, so this comes before the other edits.
         */
        suspend fun resumesFollow(notes: Collection<Note>) {
            val moved = notes.filter { it.kind == CHAPTER && it.moved.isNotEmpty() }.associateBy { it.localId }
            if (moved.isEmpty()) return
            val byNovel = moved.keys.chunked(MAX_ARGUMENTS).flatMap { ids ->
                sql.query("SELECT $CHAPTER_COLUMNS FROM chapters c WHERE c.id IN (${ids.joinToString { "?" }})", ids, ::chapterRow)
            }.groupBy { it.novelLocalId }
            for ((localId, chapters) in byNovel) {
                val novel = novelRow("n.id = ?", localId)?.takeIf { it.synced && it.inLibrary } ?: continue
                var known = records.resume(novel.novelId)?.let { it.chapterId to it.hlc.wallMillis }
                for (entry in sync.queuedFor(RecordRef(RecordKind.RESUME, novel.novelId), 0)) {
                    val edit = entry.edit
                    if (edit is SyncEdit.PutResume && entry.rejection == null) known = edit.chapterId to entry.hlc.wallMillis
                }
                val (resumeId, at) = known ?: continue
                val chapter = chapters.firstOrNull { row ->
                    SyncLimits.url(row.url) != null && moved.getValue(row.localId).moved.any {
                        SyncLimits.url(it) != null && SyncIds.chapterId(novel.novelId, it) == resumeId
                    }
                } ?: continue
                val id = SyncIds.chapterId(novel.novelId, chapter.url)
                if (id == resumeId) continue
                // The stamp was in the service's time: the queue takes the time this device's clock had then.
                val off = sync.state()?.let { it.time(at) - at } ?: 0
                sync.queue(
                    SyncEdit.PutResume(novel.novelId, id, chapterTitle = chapter.label.title, chapterNumber = chapter.label.number),
                    at - off,
                )
            }
        }

        /** The address the chapter opened at [url] has now, if it got another since. */
        private fun currentUrl(novelLocalId: Long, url: String): String = sql.query(
            "SELECT c.url FROM sync_changes s JOIN chapters c ON c.id = s.localId WHERE s.kind = '$CHAPTER' AND s.field = '$NEW' " +
                "AND s.url = ? AND c.novelId = ? AND NOT EXISTS (SELECT 1 FROM chapters o WHERE o.novelId = c.novelId AND o.url = s.url) " +
                "ORDER BY s.id DESC LIMIT 1",
            listOf(url, novelLocalId),
        ) { it.text(0)!! }.firstOrNull() ?: url

        /** The reader opened the chapter at [opened] of the novel in row [localId]. */
        private suspend fun resumed(localId: Long, opened: String?, at: Long, openedId: Long = 0L) {
            val url = opened?.let { currentUrl(localId, it) }
            if (url != null && hasMirroredResumesTable()) {
                val prior = readMirroredResume(localId)
                if (prior != null) {
                    if (prior.chapterUrl == url || prior.historyRowId == null || prior.historyRowId == ADOPTED_HISTORY_ROW_ID) {
                        sql.execute("DELETE FROM $MIRRORED_RESUMES WHERE novelId = ?", listOf(localId))
                    } else {
                        sql.execute(
                            "UPDATE $MIRRORED_RESUMES SET appliedLastReadAt = NULL, previousLastReadAt = NULL WHERE novelId = ?",
                            listOf(localId),
                        )
                    }
                }
            }
            val row = novelRow("n.id = ?", localId) ?: return
            if (row.synced && row.inLibrary) resume(row.novelId, localId, url, at, openedId)
        }

        /**
         * Queues the chapter at [url] as where to resume the novel. Without a [url] it is the
         * last one in this device's history, and only if sync knows of none: it may be old.
         */
        private suspend fun resume(novelId: String, localId: Long, url: String?, at: Long, openedId: Long = 0L) {
            var known = records.resume(novelId)?.let { it.chapterId to Label(it.chapterTitle, it.chapterNumber) }
            for (edit in waiting(RecordRef(RecordKind.RESUME, novelId), weighing = true)) {
                if (edit is SyncEdit.PutResume) known = edit.chapterId to Label(edit.chapterTitle, edit.chapterNumber)
            }
            if (url == null && known != null) return
            val chapter = if (url != null) {
                sql.query("SELECT $CHAPTER_COLUMNS FROM chapters c WHERE c.novelId = ? AND c.url = ? LIMIT 1", listOf(localId, url), ::chapterRow)
            } else {
                sql.query(
                    "SELECT $CHAPTER_COLUMNS FROM reading_history h JOIN chapters c ON c.novelId = h.novelId AND c.url = h.chapterUrl " +
                        "WHERE h.novelId = ? ORDER BY h.openedAt DESC, h.id DESC LIMIT 1",
                    listOf(localId), ::chapterRow,
                )
            }.firstOrNull()?.takeIf { SyncLimits.url(it.url) != null } ?: return
            val id = SyncIds.chapterId(novelId, chapter.url)
            if (known != id to chapter.label) {
                val markedReadAfterOpen = chapter.read && records.chapterState(id)?.read != true && openedId > 0L &&
                    sql.query(
                        "SELECT 1 FROM sync_changes WHERE kind = '$CHAPTER' AND localId = ? AND field = '$READ' AND id > ? LIMIT 1",
                        listOf(chapter.localId, openedId),
                    ) { it }.isNotEmpty()
                val knownRead = chapter.read && !markedReadAfterOpen
                queue(
                    SyncEdit.PutResume(
                        novelId, id, chapterTitle = chapter.label.title, chapterNumber = chapter.label.number,
                        knownRead = knownRead,
                    ),
                    at,
                )
            }
        }

        /**
         * Reconciles waiting unsent resumes against pulled read marks and remote resumes using
         * [ResumeRule.resolve], so two devices reading apart converge on the further chapter
         * without rolling Continue back onto an already-finished chapter.
         */
        suspend fun reconcileResumes() {
            val state = sync.state() ?: return
            val deviceId = state.deviceId
            var after = 0L
            val waitingResumes = ArrayList<QueuedEdit>()
            while (true) {
                val page = sync.queued(after, 200)
                for (entry in page) {
                    if (entry.rejection == null && entry.batch == null && entry.edit is SyncEdit.PutResume) {
                        waitingResumes += entry
                    }
                }
                if (page.size < 200) break
                after = page.last().position
            }
            if (waitingResumes.isEmpty()) return
            for ((_, group) in waitingResumes.groupBy { (it.edit as SyncEdit.PutResume).novelId }) {
                val entry = group.last()
                val edit = entry.edit as SyncEdit.PutResume
                val arriving = records.resume(edit.novelId)?.takeUnless { it.hlc.deviceId == deviceId }
                val novelRow = libraryRow(edit.novelId) ?: continue
                val chapters = sql.query(
                    "SELECT $CHAPTER_COLUMNS FROM chapters c WHERE c.novelId = ? ORDER BY c.chapterNumber ASC, c.id ASC",
                    listOf(novelRow), ::chapterRow,
                )
                val waitingIndex = chapters.indexOfFirst {
                    SyncLimits.url(it.url) != null && SyncIds.chapterId(edit.novelId, it.url) == edit.chapterId
                }.takeIf { it >= 0 }
                val arrivingIndex = arriving?.let { remote ->
                    chapters.indexOfFirst {
                        SyncLimits.url(it.url) != null && SyncIds.chapterId(edit.novelId, it.url) == remote.chapterId
                    }.takeIf { it >= 0 }
                }

                val syncedWaitingChapter = records.chapterState(edit.chapterId)
                val latestWaitingRead = waiting(RecordRef(RecordKind.CHAPTER_STATE, edit.chapterId))
                    .filterIsInstance<SyncEdit.PutChapterState>()
                    .lastOrNull { it.read != null }?.read?.read
                val localUnreadWaiting = latestWaitingRead == false
                val waitingArrivedRead = syncedWaitingChapter != null && syncedWaitingChapter.read &&
                    syncedWaitingChapter.hlc.deviceId != deviceId && !localUnreadWaiting

                val arrivingFinishWaitingHere = arriving != null &&
                    records.chapterState(arriving.chapterId)?.read != true &&
                    waiting(RecordRef(RecordKind.CHAPTER_STATE, arriving.chapterId))
                        .filterIsInstance<SyncEdit.PutChapterState>()
                        .lastOrNull { it.read != null }?.read?.read == true

                val decision = ResumeRule.resolve(
                    ResumeConflict(
                        waitingChapterId = edit.chapterId,
                        waitingStamp = entry.hlc,
                        waitingOrder = waitingIndex,
                        waitingKnownRead = edit.knownRead,
                        waitingArrivedRead = waitingArrivedRead,
                        arrivingChapterId = arriving?.chapterId,
                        arrivingStamp = arriving?.hlc,
                        arrivingOrder = arrivingIndex,
                        arrivingFinishWaitingHere = arrivingFinishWaitingHere,
                    ),
                )
                when (decision) {
                    ResumeDecision.NEWEST_WINS -> Unit
                    ResumeDecision.TAKE_ARRIVING -> {
                        sync.dequeue(group.map { it.position })
                        if (arriving != null) {
                            val arrivingChapter = arrivingIndex?.let(chapters::get)
                                ?: chapterForResume(edit.novelId, novelRow, arriving.chapterId)
                            if (arrivingChapter != null) {
                                adoptResumeOverLocalHistory(novelRow, arrivingChapter.url, arriving.hlc.wallMillis)
                            }
                        } else {
                            // Chapter was finished elsewhere with no remote resume further on:
                            // record a suppressed marker so local Continue does not treat it as a reread.
                            val waitingChapter = waitingIndex?.let(chapters::get)
                            if (waitingChapter != null) {
                                adoptResumeOverLocalHistory(novelRow, waitingChapter.url, syncedWaitingChapter?.firstReadAt ?: 0L)
                            }
                        }
                    }
                    ResumeDecision.KEEP_WAITING_FRESH -> {
                        sync.dequeue(group.map { it.position })
                        sync.queue(edit, clock, anchor())
                    }
                }
            }
        }

        private fun adoptResumeOverLocalHistory(novelRow: Long, chapterUrl: String, openedAt: Long) {
            if (!hasMirroredResumesTable()) return
            val prior = readMirroredResume(novelRow)
            if (prior != null && prior.historyRowId != null && prior.historyRowId > 0L) {
                revertMirroredHistoryRow(prior)
            }
            sql.execute(
                "INSERT OR REPLACE INTO $MIRRORED_RESUMES " +
                    "(novelId, historyRowId, chapterUrl, openedAt, previousOpenedAt, appliedLastReadAt, previousLastReadAt) " +
                    "VALUES (?, ?, ?, ?, NULL, NULL, NULL)",
                listOf(novelRow, ADOPTED_HISTORY_ROW_ID, chapterUrl, openedAt),
            )
        }

        // ---- What stays on this device ----

        /** The user marked the chapter as it is in incognito. */
        private fun isOnlyHere(localId: Long): Boolean =
            sql.query("SELECT 1 FROM $READ_REQUESTS WHERE chapterId = ? AND onlyHere > 0", listOf(localId)) { it }.isNotEmpty()

        /** Ends that. A first read that was private too becomes [firstReadAt]. Returns the first read of the row now. */
        private fun forgetOnlyHere(row: ChapterRow, firstReadAt: Long?): Long? {
            val dated = sql.query("SELECT 1 FROM $READ_REQUESTS WHERE chapterId = ? AND onlyHere = $ONLY_HERE_DATED", listOf(row.localId)) { it }.isNotEmpty()
            if (dated) sql.execute("UPDATE chapters SET firstReadAt = ? WHERE id = ?", listOf(firstReadAt, row.localId))
            endOnlyHere(row.localId)
            return if (dated) firstReadAt else row.firstReadAt
        }

        private fun endOnlyHere(localId: Long) = sql.execute("DELETE FROM $READ_REQUESTS WHERE chapterId = ? AND onlyHere > 0", listOf(localId))

        /** What sync wrote to the row is no secret, also when incognito is on. */
        private fun wroteRead(localId: Long) {
            if (isIncognito()) endOnlyHere(localId)
        }

        // ---- What the user asked for ----

        /**
         * The user marked the chapter as it is in [row], later than another device marked it as
         * [record] says. The time of a record is that of its latest change of any kind.
         */
        private suspend fun opposes(row: ChapterRow, record: SyncRecord.ChapterState): Boolean {
            if (row.read == record.read) return false
            val at = askedAt(row) ?: return false
            return record.hlc.wallMillis < (sync.state()?.time(at, monotonicAt(at), clock.generation(), anchor()) ?: at)
        }

        /**
         * When the user last marked the chapter as it is in [row], if that is not too long ago. A time
         * that has not come yet was read from a clock that was wrong: nobody knows when it was.
         */
        private fun askedAt(row: ChapterRow): Long? = sql.query(
            "SELECT at FROM $READ_REQUESTS WHERE chapterId = ? AND read = ? AND onlyHere = 0", listOf(row.localId, if (row.read) 1L else 0L),
        ) { it.long(0)!! }.firstOrNull()?.takeIf {
            val ago = clock.wallMillis() - it
            if (ago < -SAME_MOMENT) forgetAsked(row.localId)
            ago in -SAME_MOMENT until PlaceRule.KEEP_MILLIS
        }

        private fun forgetAsked(localId: Long) = sql.execute("DELETE FROM $READ_REQUESTS WHERE chapterId = ? AND onlyHere = 0", listOf(localId))

        // ---- The place that would be lost ----

        private fun kept(localId: Long): PlaceOffer? =
            sql.query("SELECT fraction, keptAt FROM $KEPT_PLACES WHERE chapterId = ?", listOf(localId)) { row ->
                val fraction = row.double(0)
                if (fraction == null) PlaceOffer.Finished(row.long(1)!!) else PlaceOffer.Further(fraction, row.long(1)!!)
            }.firstOrNull()

        private fun keep(localId: Long, offer: PlaceOffer?) {
            if (offer == null) {
                sql.execute("DELETE FROM $KEPT_PLACES WHERE chapterId = ?", listOf(localId))
                return
            }
            sql.execute(
                "INSERT OR REPLACE INTO $KEPT_PLACES (chapterId, fraction, keptAt) VALUES (?, ?, ?)",
                listOf(localId, (offer as? PlaceOffer.Further)?.fraction, offer.keptAt),
            )
        }

        // ---- From sync to the app ----

        suspend fun show(record: SyncRecord.Novel) {
            // An imported book is under the local source here; one this version cannot key by its file is passed over.
            val sourceId = localSource(record.sourceId, record.novelUrl) ?: return
            val waiting = known(record.novelId).waiting
            val category = categoryRowOf(record.categoryId)
            val overrides = record.overrides ?: NovelOverrides()
            // A Book Locker file that was cleared changes nothing here: the copy on this device stays.
            val row = novelRow("n.sourceId = ? AND n.url = ?", sourceId, record.novelUrl)
            if (row == null) {
                if (!record.inLibrary || MEMBERSHIP in waiting) return
                sql.execute(
                    "INSERT INTO novels (sourceId, url, title, thumbnailUrl, author, genres, status, favorite, lastUpdated, " +
                        "chapterSortOrder, categoryId, lastReadAt, lastAccessedAt, userRating, readerTextAlign, " +
                        "notifyOnNewChapters, notifyOnNewLockedChapters, autoDownloadNewChapters, overrideTitle, overrideAuthor) " +
                        "VALUES (?, ?, ?, ?, ?, '', 0, 1, 0, 0, ?, 0, 0, ?, 0, 0, 0, 0, ?, ?)",
                    listOf(
                        sourceId, record.novelUrl, record.snapshot?.title ?: record.novelUrl,
                        record.snapshot?.coverUrl.takeUnless { sourceId == LOCAL_SOURCE_ID },
                        record.snapshot?.author, category, record.rating?.toLong(), overrides.title, overrides.author,
                    ),
                )
                libraryRows = null
                return
            }
            if (MEMBERSHIP !in waiting && row.inLibrary != record.inLibrary) {
                sql.execute("UPDATE novels SET favorite = ? WHERE id = ?", listOf(if (record.inLibrary) 1L else 0L, row.localId))
                libraryRows = null
                // What the row holds of its own is weighed against sync in the next transaction.
                if (record.inLibrary) {
                    sql.execute("$NOTE VALUES ('$NOVEL', ?, '$ENTERED', $NOW, NULL, NULL)", listOf(row.localId))
                    entering += row.localId
                }
                return
            }
            if (!row.inLibrary || row.localId in entering) return
            if (IN_CATEGORY !in waiting && row.category != category) {
                sql.execute("UPDATE novels SET categoryId = ? WHERE id = ?", listOf(category, row.localId))
            }
            if (RATING !in waiting && row.rating != record.rating) {
                sql.execute("UPDATE novels SET userRating = ? WHERE id = ?", listOf(record.rating?.toLong(), row.localId))
            }
            if (OVERRIDES !in waiting && row.overrides != overrides) {
                sql.execute(
                    "UPDATE novels SET overrideTitle = ?, overrideAuthor = ? WHERE id = ?",
                    listOf(overrides.title, overrides.author, row.localId),
                )
            }
        }

        suspend fun show(record: SyncRecord.Category) {
            val queued = waiting(record.ref)
            // Deleted here: the service has not heard yet.
            if (queued.any { it is SyncEdit.DeleteCategory }) return
            val row = categoryRowOf(record.categoryId)?.let(::categoryRow)
            if (row == null) {
                sql.execute(
                    "INSERT INTO categories (name, `order`, isDefault, isHidden) VALUES (?, ?, 0, ?)",
                    listOf(record.name, record.order.toLong(), if (record.hidden) 1L else 0L),
                )
                val localId = sql.query("SELECT last_insert_rowid()") { it.long(0)!! }.single()
                sql.execute("INSERT OR REPLACE INTO sync_category_rows (localId, id) VALUES (?, ?)", listOf(localId, record.categoryId))
                // Its novels may have been stored before it, with no category to show.
                for (novel in records.novelsIn(record.categoryId)) show(novel)
                return
            }
            val waiting = queued.filterIsInstance<SyncEdit.PutCategory>()
            val name = if (waiting.any { it.name != null }) row.name else record.name
            val order = if (waiting.any { it.order != null }) row.order else record.order
            val hidden = if (waiting.any { it.hidden != null }) row.hidden else record.hidden
            if (name != row.name || order != row.order || hidden != row.hidden) {
                sql.execute(
                    "UPDATE categories SET name = ?, `order` = ?, isHidden = ? WHERE id = ?",
                    listOf(name, order.toLong(), if (hidden) 1L else 0L, row.localId),
                )
            }
        }

        fun remove(record: SyncRecord.Category) {
            val row = sql.query("SELECT localId FROM sync_category_rows WHERE id = ?", listOf(record.categoryId)) { it.long(0)!! }
                .firstOrNull() ?: return
            // What the app does when the user deletes a category.
            sql.execute("UPDATE novels SET categoryId = NULL WHERE categoryId = ?", listOf(row))
            sql.execute("DELETE FROM categories WHERE id = ? AND isDefault = 0", listOf(row))
            sql.execute("DELETE FROM sync_category_rows WHERE localId = ?", listOf(row))
        }

        private fun writeChapterState(localId: Long, read: Boolean, firstReadAt: Long?, progress: Double) {
            sql.execute(
                "UPDATE chapters SET read = ?, firstReadAt = ?, readProgress = ?, readAnchorItemIndex = 0, readAnchorItemOffset = 0 WHERE id = ?",
                listOf(if (read) 1L else 0L, firstReadAt, progress, localId),
            )
            sql.execute("DELETE FROM reading_checkpoints WHERE chapterId = ?", listOf(localId))
            if (isIncognito() && hasIncognitoProgressTable()) {
                sql.execute("DELETE FROM $INCOGNITO_PROGRESS WHERE chapterId = ?", listOf(localId))
            }
        }

        private fun writeSyncedProgress(localId: Long, progress: Double) {
            sql.execute(
                "UPDATE chapters SET readProgress = ?, readAnchorItemIndex = 0, readAnchorItemOffset = 0 WHERE id = ?",
                listOf(progress, localId),
            )
            sql.execute("DELETE FROM reading_checkpoints WHERE chapterId = ?", listOf(localId))
            if (isIncognito() && hasIncognitoProgressTable()) {
                sql.execute("DELETE FROM $INCOGNITO_PROGRESS WHERE chapterId = ?", listOf(localId))
            }
        }

        suspend fun show(
            record: SyncRecord.ChapterState,
            progressOnly: Boolean = false,
            removing: Boolean = false,
            respectUncollectedNotes: Boolean = false,
            /** The place in the record that this one replaced. */
            known: StampedPlace? = null,
        ) {
            // Outside the library a novel's chapters are not sync's to write. They are weighed when it enters.
            val novelRow = libraryRow(record.novelId)?.takeIf { it !in entering } ?: return
            val rows = chapterRows.getOrPut(novelRow) {
                sql.query("SELECT url, id FROM chapters WHERE novelId = ?", listOf(novelRow)) { it.text(0)!! to it.long(1)!! }
                    .groupBy({ it.first }, { it.second })
            }[record.chapterUrl] ?: return
            val waiting = waiting(record.ref).filterIsInstance<SyncEdit.PutChapterState>()
            val waitingProgress = waiting.any { it.progress != null }
            val remoteProgress = record.progress?.fraction?.asProgress()
            for (localId in rows) {
                val row = sql.query("SELECT $CHAPTER_COLUMNS FROM chapters c WHERE c.id = ?", listOf(localId), ::chapterRow)
                    .firstOrNull() ?: continue
                // A mark made in incognito stays as it is, until sync says the same.
                val onlyHere = !progressOnly && isOnlyHere(localId)
                val mine = onlyHere && (removing || record.read != row.read)
                if (onlyHere && !mine) endOnlyHere(localId)
                val opposed = !mine && !progressOnly && !removing && waiting.none { it.read != null } && opposes(row, record)
                val read = if (progressOnly || mine || opposed || waiting.any { it.read != null }) row.read else record.read
                // As the service has it, also when that is later or not at all: a restore can clear a first read.
                val firstReadAt = if (progressOnly || mine || waiting.any { it.firstReadAt != null }) row.firstReadAt else record.firstReadAt
                val wantsProgress = remoteProgress != null && !waitingProgress && remoteProgress != row.progress &&
                    !(isIncognito() && isIncognitoProgress(localId)) &&
                    !(respectUncollectedNotes && hasUncollectedNote(CHAPTER, localId, PROGRESS))
                val kept = kept(localId)
                val offer = if (removing) null else PlaceRule.arrived(
                    kept,
                    PlaceArrival(
                        local = row.progress,
                        localWaits = waitingProgress || (respectUncollectedNotes && hasUncollectedNote(CHAPTER, localId, PROGRESS)),
                        readBefore = row.read, readAfter = read, known = known, arriving = record.place(),
                        device = sync.state()?.deviceId.orEmpty(), open = isChapterOpen(localId),
                        incognito = isIncognitoProgress(localId),
                    ),
                    clock.wallMillis(),
                )
                val active = wantsProgress && deferIfChapterActive(localId, removing)
                if (active && localId !in beforeReader) beforeReader[localId] = known
                val applyProgress = wantsProgress && !active
                val readChanged = !progressOnly && (read != row.read || firstReadAt != row.firstReadAt)
                when {
                    applyProgress && readChanged -> writeChapterState(localId, read, firstReadAt, remoteProgress)
                    applyProgress -> writeSyncedProgress(localId, remoteProgress)
                    readChanged -> sql.execute(
                        "UPDATE chapters SET read = ?, firstReadAt = ? WHERE id = ?",
                        listOf(if (read) 1L else 0L, firstReadAt, localId),
                    )
                }
                if (readChanged) wroteRead(localId)
                // After the row: writing that forgets the places it reaches.
                if (offer != null || kept != null) keep(localId, offer)
                // The service has to hear it. The edit carries the time the user asked, so a later mark still wins.
                if (opposed) sql.execute("$NOTE VALUES ('$CHAPTER', ?, '$ASKED', ?, NULL, NULL)", listOf(localId, askedAt(row)))
            }
        }

        suspend fun show(record: SyncRecord.Resume, respectUncollectedNotes: Boolean = false) {
            val novelRow = libraryRow(record.novelId)?.takeIf { it !in entering } ?: return
            val chapter = chapterForResume(record.novelId, novelRow, record.chapterId) ?: return
            applyResume(record, novelRow, chapter, respectUncollectedNotes)
        }

        suspend fun remove(record: SyncRecord.Resume) {
            val novelRow = mirroredResumeNovelRow(record.novelId)?.takeIf { it !in entering } ?: return
            if (waiting(record.ref).any { it is SyncEdit.PutResume }) return
            revertMirroredResume(novelRow, revertLastReadAt = true)
        }

        private fun chapterForResume(novelId: String, novelRow: Long, chapterId: String): ChapterRow? {
            val hintUrl = sql.query("SELECT chapterUrl FROM sync_chapter_states WHERE id = ?", listOf(chapterId)) {
                it.text(0)!!
            }.firstOrNull()
            if (hintUrl != null) {
                val hinted = sql.query(
                    "SELECT $CHAPTER_COLUMNS FROM chapters c WHERE c.novelId = ? AND c.url = ? LIMIT 1",
                    listOf(novelRow, hintUrl), ::chapterRow,
                ).firstOrNull()
                if (hinted != null && SyncLimits.url(hinted.url) != null && SyncIds.chapterId(novelId, hinted.url) == chapterId) {
                    return hinted
                }
            }
            val rows = chapterRows.getOrPut(novelRow) {
                sql.query("SELECT url, id FROM chapters WHERE novelId = ?", listOf(novelRow)) { it.text(0)!! to it.long(1)!! }
                    .groupBy({ it.first }, { it.second })
            }
            val localId = rows.entries.firstOrNull { (url, _) ->
                SyncLimits.url(url) != null && SyncIds.chapterId(novelId, url) == chapterId
            }?.value?.firstOrNull() ?: return null
            return sql.query("SELECT $CHAPTER_COLUMNS FROM chapters c WHERE c.id = ?", listOf(localId), ::chapterRow).firstOrNull()
        }

        private suspend fun applyResume(
            record: SyncRecord.Resume,
            novelRow: Long,
            chapter: ChapterRow,
            respectUncollectedNotes: Boolean = false,
        ) {
            if (isIncognito()) return
            if (waiting(record.ref).any { it is SyncEdit.PutResume }) return
            if (respectUncollectedNotes && hasUncollectedNote(RESUME, novelRow, OPENED)) return
            val novel = sql.query(
                "SELECT sourceId, url, title, thumbnailUrl, lastReadAt FROM novels WHERE id = ?",
                listOf(novelRow),
            ) {
                ResumeNovel(it.long(0)!!, it.text(1)!!, it.text(2)!!, it.text(3), it.long(4)!!)
            }.firstOrNull() ?: return
            val resumeAt = record.hlc.wallMillis
            val latest = sql.query(
                "SELECT chapterUrl, openedAt FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1",
                listOf(novelRow),
            ) { it.text(0)!! to it.long(1)!! }.firstOrNull()
            val priorMirror = if (hasMirroredResumesTable()) readMirroredResume(novelRow) else null
            // Never let an older remote resume regress a newer local read, unless a remote resume was
            // explicitly adopted over local history (Case 1 of ResumeRule), in which case follow newer remote resumes without touching history.
            if (latest != null && latest.second > resumeAt) {
                if (priorMirror != null && priorMirror.historyRowId == ADOPTED_HISTORY_ROW_ID &&
                    record.hlc.deviceId != sync.state()?.deviceId && resumeAt >= priorMirror.openedAt
                ) {
                    adoptResumeOverLocalHistory(novelRow, chapter.url, resumeAt)
                }
                return
            }
            // The answer to this device's own resume is no news here. One sent again for a chapter that
            // moved is dated later than the chapter was opened (see [resumesFollow]).
            if (latest?.first == chapter.url && record.hlc.deviceId == sync.state()?.deviceId) return
            if (priorMirror != null && priorMirror.chapterUrl != chapter.url) {
                revertMirroredHistoryRow(priorMirror)
            }
            val sourcePackage = resolveSourcePackage(novel.sourceId, novelRow)
            var trackedHistoryId: Long? = priorMirror?.historyRowId?.takeIf { it > 0L && priorMirror.chapterUrl == chapter.url }
            var trackedPreviousOpenedAt: Long? = priorMirror?.previousOpenedAt?.takeIf { priorMirror.chapterUrl == chapter.url }
            if (sourcePackage != null && (latest == null || latest.first != chapter.url || latest.second != resumeAt)) {
                val chapterName = chapter.rawName.trim().ifEmpty {
                    record.chapterTitle?.trim()?.ifEmpty { null }
                        ?: fallbackChapterName(
                            chapter.rawChapterNumber.takeIf { it >= 0.0 && it.isFinite() }
                                ?: record.chapterNumber?.takeIf { it >= 0.0 && it.isFinite() },
                        )
                }
                val existing = sql.query(
                    "SELECT id, openedAt FROM reading_history WHERE sourcePackage = ? AND novelUrl = ? AND chapterUrl = ?",
                    listOf(sourcePackage, novel.url, chapter.url),
                ) { it.long(0)!! to it.long(1)!! }.firstOrNull()
                trackedPreviousOpenedAt = when {
                    existing == null -> null
                    priorMirror != null && priorMirror.historyRowId == existing.first -> priorMirror.previousOpenedAt
                    else -> existing.second
                }
                if (existing != null && latest != null && latest.second == resumeAt && latest.first != chapter.url) {
                    // Break same-millisecond ties by inserting a fresh row with a higher id.
                    sql.execute("DELETE FROM reading_history WHERE id = ?", listOf(existing.first))
                    trackedHistoryId = insertReadingHistory(sourcePackage, novelRow, novel, chapter, chapterName, resumeAt)
                } else if (existing != null) {
                    sql.execute(
                        "UPDATE reading_history SET novelId = ?, novelTitle = ?, novelThumbnailUrl = ?, " +
                            "chapterName = ?, chapterNumber = ?, openedAt = ? WHERE id = ?",
                        listOf(novelRow, novel.title, novel.thumbnailUrl, chapterName, chapter.rawChapterNumber, resumeAt, existing.first),
                    )
                    trackedHistoryId = existing.first
                } else {
                    trackedHistoryId = insertReadingHistory(sourcePackage, novelRow, novel, chapter, chapterName, resumeAt)
                }
            }
            val appliedLastReadAt: Long?
            val previousLastReadAt: Long?
            if (resumeAt > novel.lastReadAt) {
                previousLastReadAt = if (priorMirror != null && priorMirror.appliedLastReadAt == novel.lastReadAt) {
                    priorMirror.previousLastReadAt
                } else {
                    novel.lastReadAt
                }
                appliedLastReadAt = resumeAt
                sql.execute("UPDATE novels SET lastReadAt = ? WHERE id = ?", listOf(resumeAt, novelRow))
            } else if (priorMirror != null && priorMirror.appliedLastReadAt == novel.lastReadAt) {
                appliedLastReadAt = priorMirror.appliedLastReadAt
                previousLastReadAt = priorMirror.previousLastReadAt
            } else {
                appliedLastReadAt = null
                previousLastReadAt = null
            }
            if (hasMirroredResumesTable() && (trackedHistoryId != null || appliedLastReadAt != null)) {
                sql.execute(
                    "INSERT OR REPLACE INTO $MIRRORED_RESUMES " +
                        "(novelId, historyRowId, chapterUrl, openedAt, previousOpenedAt, appliedLastReadAt, previousLastReadAt) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?)",
                    listOf(
                        novelRow, trackedHistoryId, chapter.url, resumeAt,
                        trackedPreviousOpenedAt, appliedLastReadAt, previousLastReadAt,
                    ),
                )
            }
        }

        private fun readMirroredResume(novelRow: Long): MirroredResume? = sql.query(
            "SELECT historyRowId, chapterUrl, openedAt, previousOpenedAt, appliedLastReadAt, previousLastReadAt " +
                "FROM $MIRRORED_RESUMES WHERE novelId = ?",
            listOf(novelRow),
        ) {
            MirroredResume(it.long(0), it.text(1)!!, it.long(2)!!, it.long(3), it.long(4), it.long(5))
        }.firstOrNull()

        private fun revertMirroredHistoryRow(mirrored: MirroredResume) {
            val rowId = mirrored.historyRowId?.takeIf { it > 0L } ?: return
            val current = sql.query(
                "SELECT chapterUrl, openedAt FROM reading_history WHERE id = ?",
                listOf(rowId),
            ) { it.text(0)!! to it.long(1)!! }.firstOrNull() ?: return
            if (current.first != mirrored.chapterUrl || current.second != mirrored.openedAt) return
            if (mirrored.previousOpenedAt == null) {
                sql.execute("DELETE FROM reading_history WHERE id = ?", listOf(rowId))
            } else {
                sql.execute("UPDATE reading_history SET openedAt = ? WHERE id = ?", listOf(mirrored.previousOpenedAt, rowId))
            }
        }

        private fun revertMirroredResume(novelRow: Long, revertLastReadAt: Boolean) {
            if (!hasMirroredResumesTable()) return
            val mirrored = readMirroredResume(novelRow) ?: return
            revertMirroredHistoryRow(mirrored)
            if (revertLastReadAt && mirrored.appliedLastReadAt != null && mirrored.previousLastReadAt != null) {
                val currentLastReadAt = sql.query("SELECT lastReadAt FROM novels WHERE id = ?", listOf(novelRow)) {
                    it.long(0)!!
                }.firstOrNull()
                if (currentLastReadAt == mirrored.appliedLastReadAt) {
                    val remainingLatest = sql.query(
                        "SELECT MAX(openedAt) FROM reading_history WHERE novelId = ?",
                        listOf(novelRow),
                    ) { it.long(0) }.firstOrNull() ?: 0L
                    val restored = maxOf(mirrored.previousLastReadAt, remainingLatest)
                    sql.execute("UPDATE novels SET lastReadAt = ? WHERE id = ?", listOf(restored, novelRow))
                }
            }
            sql.execute("DELETE FROM $MIRRORED_RESUMES WHERE novelId = ?", listOf(novelRow))
        }

        private fun insertReadingHistory(
            sourcePackage: String,
            novelRow: Long,
            novel: ResumeNovel,
            chapter: ChapterRow,
            chapterName: String,
            openedAt: Long,
        ): Long {
            sql.execute(
                "INSERT INTO reading_history (sourcePackage, novelId, novelUrl, novelTitle, novelThumbnailUrl, " +
                    "chapterUrl, chapterName, chapterNumber, openedAt) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                listOf(
                    sourcePackage, novelRow, novel.url, novel.title, novel.thumbnailUrl,
                    chapter.url, chapterName, chapter.rawChapterNumber, openedAt,
                ),
            )
            return sql.query("SELECT last_insert_rowid()") { it.long(0)!! }.single()
        }

        private fun resolveSourcePackage(sourceId: Long, novelRow: Long): String? {
            if (sourceId == LOCAL_SOURCE_ID) return LOCAL_PKG
            sourcePackageFor(sourceId)?.takeIf { it.isNotBlank() }?.let { return it }
            sql.query(
                "SELECT sourcePackage FROM reading_history WHERE novelId = ? AND sourcePackage != '' ORDER BY openedAt DESC, id DESC LIMIT 1",
                listOf(novelRow),
            ) { it.text(0)!! }.firstOrNull()?.let { return it }
            return sql.query(
                "SELECT sourcePackage FROM browsing_history WHERE novelId = ? AND sourcePackage != '' ORDER BY openedAt DESC, id DESC LIMIT 1",
                listOf(novelRow),
            ) { it.text(0)!! }.firstOrNull()
        }
    }

    private class ResumeNovel(
        val sourceId: Long,
        val url: String,
        val title: String,
        val thumbnailUrl: String?,
        val lastReadAt: Long,
    )

    private class MirroredResume(
        val historyRowId: Long?,
        val chapterUrl: String,
        val openedAt: Long,
        val previousOpenedAt: Long?,
        val appliedLastReadAt: Long?,
        val previousLastReadAt: Long?,
    )

    internal companion object {
        const val PREFIX = "sync_capture_"

        private const val NOVEL = "novel"
        private const val CATEGORY = "category"
        private const val CHAPTER = "chapter"

        /** The novel of the row has a chapter to resume it at. */
        const val RESUME = "resume"

        /** One-shot upgrade note to apply previously stored progress and resumes on upgraded installs. */
        private const val UPGRADE = "upgrade"
        private const val RECONCILE = "reconcile"

        // What a note says of a novel's row.
        private const val MEMBERSHIP = "membership"
        private const val IN_CATEGORY = "category"
        private const val RATING = "rating"
        private const val OVERRIDES = "overrides"

        /** The novel is in the library and sync has not weighed its row yet. */
        private const val ENTERED = "entered"

        /** A novel in the library is gone from this row: the note names it. */
        private const val LEFT = "left"

        // Of a category's row: made, changed or deleted.
        private const val CHANGED = "changed"

        // Of a chapter's row: its read state changed, or it is a row sync has not seen.
        private const val READ = "read"
        private const val NEW = "new"
        private const val LABEL = "label"

        /** The user asked for the read state the row has, and sync holds an older mark that says otherwise. */
        const val ASKED = "asked"

        /** Places the reader is offered, and read marks the user asked for: Room's tables, of this device only. */
        const val KEPT_PLACES = "kept_places"
        const val READ_REQUESTS = "read_requests"

        /** The reader moved in the chapter. It does so all the time, so the runner spaces the syncs for it. */
        const val PROGRESS = "progress"

        // Of a resume: the reader opened a chapter.
        const val OPENED = "opened"

        /**
         * Of a chapter or a resume: sync may lack its label, progress or resume, as an older
         * version or a novel that entered left it. Weighed only once sync holds all the account has.
         */
        const val BACKFILL = "backfill"

        /** A row while incognito is on: what is read then stays on the device. See [SyncIncognito]. */
        const val INCOGNITO = "sync_incognito"
        const val INCOGNITO_TABLE = "CREATE TABLE IF NOT EXISTS $INCOGNITO (id INTEGER PRIMARY KEY NOT NULL CHECK (id = 1))"

        /** Chapters whose progress was last saved in incognito: it never fills a gap in sync. */
        const val INCOGNITO_PROGRESS = "sync_incognito_progress"
        internal const val INCOGNITO_PROGRESS_TABLE = "CREATE TABLE IF NOT EXISTS $INCOGNITO_PROGRESS (chapterId INTEGER PRIMARY KEY NOT NULL)"

        /** Provenance of remote resumes projected into `reading_history` and `novels.lastReadAt`. */
        const val MIRRORED_RESUMES = "sync_mirrored_resumes"

        /**
         * Sentinel `historyRowId` stored in [MIRRORED_RESUMES] when Case 1 of [ResumeRule]
         * adopted a remote resume over newer local reading history without touching that history.
         * Distinct from `NULL` (used for missing-extension novels that only updated `lastReadAt`)
         * and from positive `reading_history.id` row ids.
         */
        const val ADOPTED_HISTORY_ROW_ID = -1L
        private const val MIRRORED_RESUMES_TABLE =
            "CREATE TABLE IF NOT EXISTS $MIRRORED_RESUMES (" +
                "novelId INTEGER PRIMARY KEY NOT NULL, " +
                "historyRowId INTEGER, " +
                "chapterUrl TEXT NOT NULL, " +
                "openedAt INTEGER NOT NULL, " +
                "previousOpenedAt INTEGER, " +
                "appliedLastReadAt INTEGER, " +
                "previousLastReadAt INTEGER)"

        /** What [Pass.chapterRow] reads, of `chapters c`. */
        private const val CHAPTER_COLUMNS = "c.id, c.url, c.read, c.firstReadAt, c.name, c.chapterNumber, c.readProgress, c.novelId"

        internal fun defaultSourcePackageFor(sourceId: Long): String? =
            if (sourceId == LOCAL_SOURCE_ID) LOCAL_PKG else null

        internal fun formatChapterNumber(number: Double): String {
            val floatValue = number.toFloat()
            return if (floatValue % 1f == 0f) floatValue.toLong().toString() else floatValue.toString()
        }

        internal fun defaultFallbackChapterName(number: Double?): String =
            if (number != null && number >= 0.0 && number.isFinite()) "Chapter ${formatChapterNumber(number)}"
            else "Untitled chapter"

        private fun SyncRecord.ChapterState?.place(): StampedPlace? =
            this?.progress?.fraction?.asProgress()?.let { StampedPlace(it, hlc) }

        /** Normalizes a progress fraction to the Float precision stored in `chapters.readProgress`. */
        private fun Double.asProgress(): Double? = takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)?.toFloat()?.toString()?.toDouble()

        /** What an empty category name is read as. */
        private const val NO_NAME = " "

        /** The highest order the service takes for a category. */
        private const val MAX_ORDER = 10_000L

        /** Epoch milliseconds, in SQL that SQLite 3.18 runs. */
        private const val NOW = "CAST((julianday('now') - 2440587.5) * 86400000.0 + 0.5 AS INTEGER)"

        /** A first read is dated in the moment its row changes; more than this apart, they are two events. */
        private const val SAME_MOMENT = 60_000L

        /** SQLite takes at most 999 arguments in one statement before version 3.32. */
        private const val MAX_ARGUMENTS = 500

        private const val CHANGES_INDEX = "CREATE INDEX IF NOT EXISTS index_sync_changes_row ON sync_changes (kind, localId, field)"
        /** A version with these triggers noted all of what was read. */
        private val SENDS_WHAT_WAS_READ = listOf("chapter_label", "chapter_progress", "chapter_opened").map { PREFIX + it }
        private const val NOTE = "INSERT INTO sync_changes (kind, localId, field, at, sourceId, url)"

        private fun note(kind: String, row: String, field: String, identity: String = "NULL, NULL", where: String = "") =
            "$NOTE SELECT '$kind', $row, '$field', $NOW, $identity$where;"

        /**
         * A novel row that syncs, in SQL: of a source, or an imported book keyed by its file.
         * [wireSource] checks the URL in full; this only has to let no synced row through.
         */
        private fun synced(row: String = "") =
            "(${row}sourceId != $LOCAL_SOURCE_ID OR ${row}url GLOB 'epub:sha256:*' OR ${row}url GLOB 'txt:sha256:*')"

        /** The novel's source on the service, or null for a row that does not sync: an imported book from before keys. */
        internal fun wireSource(sourceId: Long, url: String): Long? = when {
            sourceId != LOCAL_SOURCE_ID -> sourceId
            LocalBooks.parse(url) != null -> LocalBooks.SOURCE_ID
            else -> null
        }

        /** The source of a record's novel here: the local one for an imported book. Null for one that is not kept here. */
        internal fun localSource(sourceId: Long, url: String): Long? = when {
            sourceId == LocalBooks.SOURCE_ID -> LOCAL_SOURCE_ID.takeIf { LocalBooks.parse(url) != null }
            sourceId == LOCAL_SOURCE_ID -> null
            else -> sourceId
        }

        /**
         * Makes the tables and triggers that keep what is read in incognito on this device: its
         * places, and its marks as `onlyHere` in `read_requests`. They work with nobody signed in
         * too, and outlast a sign-out, or the next first sync would send it all.
         */
        fun watchPrivately(sql: SyncSql) {
            sql.execute(INCOGNITO_TABLE)
            sql.execute(INCOGNITO_PROGRESS_TABLE)
            replaceTriggers(sql, PRIVATE_PREFIX, PRIVATE_TRIGGERS)
        }

        private fun triggers(sql: SyncSql, prefix: String = PREFIX): Map<String, String?> = sql.query(
            "SELECT name, sql FROM sqlite_master WHERE type = 'trigger' AND substr(name, 1, ${prefix.length}) = '$prefix'",
        ) { it.text(0)!! to it.text(1) }.toMap()

        /** Puts the [bodies] by name in place of every trigger under [prefix]. False when they were there. */
        private fun replaceTriggers(sql: SyncSql, prefix: String, bodies: Map<String, String>): Boolean {
            val present = triggers(sql, prefix)
            val wanted = bodies.mapValues { (name, body) -> "CREATE TRIGGER $name $body" }
            if (present == wanted) return false
            present.keys.forEach { sql.execute("DROP TRIGGER $it") }
            wanted.values.forEach { sql.execute(it) }
            return true
        }

        private const val NOT_INCOGNITO = "NOT EXISTS (SELECT 1 FROM $INCOGNITO)"
        private val OF_LIBRARY_NOVEL =
            "EXISTS (SELECT 1 FROM novels WHERE id = NEW.novelId AND favorite = 1 AND ${synced()})"

        /**
         * Each trigger appends a note and does nothing else, but for progress: the reader
         * saves it at every stop, so its note takes the place of the one before. The last one
         * appends none: it forgets what a chapter's new place or read state answers, whoever writes it. A trigger fires on a
         * statement that names its column even when the value stays, so each one
         * checks that something changed.
         */
        val TRIGGERS: Map<String, String> = mapOf(
            "novel_added" to "AFTER INSERT ON novels WHEN NEW.favorite = 1 AND ${synced("NEW.")} " +
                "BEGIN ${note(NOVEL, "NEW.id", MEMBERSHIP)} END",
            "novel_membership" to "AFTER UPDATE OF favorite ON novels WHEN OLD.favorite != NEW.favorite AND ${synced("NEW.")} " +
                "BEGIN ${note(NOVEL, "NEW.id", MEMBERSHIP)} END",
            "novel_category" to "AFTER UPDATE OF categoryId ON novels " +
                "WHEN OLD.categoryId IS NOT NEW.categoryId AND NEW.favorite = 1 AND ${synced("NEW.")} " +
                "BEGIN ${note(NOVEL, "NEW.id", IN_CATEGORY)} END",
            "novel_rating" to "AFTER UPDATE OF userRating ON novels " +
                "WHEN OLD.userRating IS NOT NEW.userRating AND NEW.favorite = 1 AND ${synced("NEW.")} " +
                "BEGIN ${note(NOVEL, "NEW.id", RATING)} END",
            "novel_overrides" to "AFTER UPDATE OF overrideTitle, overrideAuthor ON novels " +
                "WHEN (OLD.overrideTitle IS NOT NEW.overrideTitle OR OLD.overrideAuthor IS NOT NEW.overrideAuthor) " +
                "AND NEW.favorite = 1 AND ${synced("NEW.")} " +
                "BEGIN ${note(NOVEL, "NEW.id", OVERRIDES)} END",
            // The row names another novel now: the one it was leaves, the one it is enters.
            "novel_moved" to "AFTER UPDATE OF sourceId, url ON novels WHEN OLD.sourceId != NEW.sourceId OR OLD.url != NEW.url BEGIN " +
                note(NOVEL, "OLD.id", LEFT, "OLD.sourceId, OLD.url", " WHERE OLD.favorite = 1 AND ${synced("OLD.")}") + " " +
                note(NOVEL, "NEW.id", MEMBERSHIP, where = " WHERE NEW.favorite = 1 AND ${synced("NEW.")}") + " END",
            "novel_removed" to "AFTER DELETE ON novels WHEN OLD.favorite = 1 AND ${synced("OLD.")} " +
                "BEGIN ${note(NOVEL, "OLD.id", LEFT, "OLD.sourceId, OLD.url")} END",
            "category_added" to "AFTER INSERT ON categories WHEN NEW.isDefault = 0 " +
                "BEGIN ${note(CATEGORY, "NEW.id", CHANGED)} END",
            "category_changed" to "AFTER UPDATE OF name, `order`, isHidden, isDefault ON categories " +
                "WHEN (OLD.isDefault = 0 OR NEW.isDefault = 0) AND (OLD.name != NEW.name OR OLD.`order` != NEW.`order` " +
                "OR OLD.isHidden != NEW.isHidden OR OLD.isDefault != NEW.isDefault) " +
                "BEGIN ${note(CATEGORY, "NEW.id", CHANGED)} END",
            "category_removed" to "AFTER DELETE ON categories WHEN OLD.isDefault = 0 " +
                "BEGIN ${note(CATEGORY, "OLD.id", CHANGED)} END",
            "chapter_added" to "AFTER INSERT ON chapters WHEN $OF_LIBRARY_NOVEL " +
                "BEGIN ${note(CHAPTER, "NEW.id", NEW)} END",
            "chapter_read" to "AFTER UPDATE OF read, firstReadAt ON chapters " +
                "WHEN (OLD.read != NEW.read OR OLD.firstReadAt IS NOT NEW.firstReadAt) AND $OF_LIBRARY_NOVEL AND $NOT_INCOGNITO " +
                "BEGIN ${note(CHAPTER, "NEW.id", READ)} END",
            // Marked again where everybody may know, also when that changed nothing in the row.
            "chapter_released" to "AFTER UPDATE OF onlyHere ON $READ_REQUESTS WHEN OLD.onlyHere > 0 AND NEW.onlyHere = 0 " +
                "BEGIN ${note(CHAPTER, "NEW.chapterId", READ)} END",
            // Reading in incognito saves the place on the device only.
            "chapter_progress" to "AFTER UPDATE OF readProgress ON chapters " +
                "WHEN OLD.readProgress != NEW.readProgress AND $OF_LIBRARY_NOVEL AND $NOT_INCOGNITO " +
                "BEGIN DELETE FROM sync_changes WHERE kind = '$CHAPTER' AND localId = NEW.id AND field = '$PROGRESS'; " +
                "${note(CHAPTER, "NEW.id", PROGRESS)} END",
            // Sync holds only the chapters somebody read.
            "chapter_label" to "AFTER UPDATE OF name, chapterNumber ON chapters " +
                "WHEN (OLD.name != NEW.name OR OLD.chapterNumber != NEW.chapterNumber) " +
                "AND (NEW.read = 1 OR NEW.firstReadAt IS NOT NULL OR NEW.readProgress > 0) AND $OF_LIBRARY_NOVEL " +
                "BEGIN ${note(CHAPTER, "NEW.id", LABEL)} END",
            // The app writes a row here for each chapter it opens, and none while incognito.
            "chapter_opened" to "AFTER INSERT ON reading_history WHEN $OF_LIBRARY_NOVEL AND $NOT_INCOGNITO " +
                "BEGIN ${note(RESUME, "NEW.novelId", OPENED, "NULL, NEW.chapterUrl")} END",
            // Under another URL or novel it is another chapter to sync. The note names the address it
            // had, for what else knows the chapter by it.
            "chapter_moved" to "AFTER UPDATE OF url, novelId ON chapters " +
                "WHEN (OLD.url != NEW.url OR OLD.novelId != NEW.novelId) AND $OF_LIBRARY_NOVEL " +
                "BEGIN UPDATE $MIRRORED_RESUMES SET chapterUrl = NEW.url WHERE novelId = NEW.novelId AND chapterUrl = OLD.url; " +
                "${note(CHAPTER, "NEW.id", NEW, "NULL, CASE WHEN OLD.novelId = NEW.novelId THEN OLD.url END")} END",
            // As [PlaceRule.moved] has it.
            "place_reached" to "AFTER UPDATE OF readProgress, read ON chapters " +
                "WHEN (OLD.readProgress != NEW.readProgress OR OLD.read != NEW.read) AND $NOT_INCOGNITO " +
                "BEGIN DELETE FROM $KEPT_PLACES WHERE chapterId = NEW.id AND CASE WHEN fraction IS NULL " +
                "THEN NEW.read = 0 OR NEW.readProgress >= 1 " +
                "ELSE NEW.read = 1 OR fraction >= 1 OR fraction - (CASE WHEN NEW.read = 0 AND NEW.readProgress >= 1 THEN 0.0 ELSE NEW.readProgress END) < ${PlaceRule.FURTHER - PlaceRule.ROUNDING} END; END",
        ).mapKeys { PREFIX + it.key }

        /** `onlyHere` of a mark that gave the chapter its first read: the time of that stays here with it. */
        const val ONLY_HERE_DATED = 2

        private const val PRIVATE_PREFIX = "sync_private_"

        /** See [watchPrivately]. Of any novel: one that enters the library later must not send it either. */
        val PRIVATE_TRIGGERS: Map<String, String> = linkedMapOf(
            "place" to "AFTER UPDATE OF readProgress ON chapters WHEN OLD.readProgress != NEW.readProgress AND NOT $NOT_INCOGNITO " +
                "BEGIN INSERT OR IGNORE INTO $INCOGNITO_PROGRESS (chapterId) VALUES (NEW.id); END",
            "place_over" to "AFTER UPDATE OF readProgress ON chapters WHEN OLD.readProgress != NEW.readProgress AND $NOT_INCOGNITO " +
                "BEGIN DELETE FROM $INCOGNITO_PROGRESS WHERE chapterId = NEW.id; END",
            // Marked back to what it was before, there is nothing to keep, unless it now has a first read.
            // A first read that a chapter gets while it stays read is a mark too.
            "mark" to "AFTER UPDATE OF read, firstReadAt ON chapters WHEN (OLD.read != NEW.read OR " +
                "(NEW.read = 1 AND OLD.firstReadAt IS NULL AND NEW.firstReadAt IS NOT NULL)) AND NOT $NOT_INCOGNITO BEGIN " +
                "INSERT OR REPLACE INTO $READ_REQUESTS (chapterId, read, at, onlyHere) SELECT NEW.id, NEW.read, 0, " +
                "CASE WHEN OLD.firstReadAt IS NULL AND NEW.firstReadAt IS NOT NULL THEN $ONLY_HERE_DATED ELSE 1 END " +
                "WHERE NOT EXISTS (SELECT 1 FROM $READ_REQUESTS WHERE chapterId = NEW.id AND onlyHere > 0); " +
                "UPDATE $READ_REQUESTS SET read = NEW.read WHERE chapterId = NEW.id AND onlyHere = $ONLY_HERE_DATED; " +
                "UPDATE $READ_REQUESTS SET onlyHere = $ONLY_HERE_DATED WHERE chapterId = NEW.id AND onlyHere = 1 AND read = NEW.read " +
                "AND OLD.firstReadAt IS NULL AND NEW.firstReadAt IS NOT NULL; " +
                "DELETE FROM $READ_REQUESTS WHERE chapterId = NEW.id AND read != NEW.read; END",
            // Any other mark takes the place of the one before, private or asked for. The time of a first
            // read that only this device knew goes with it.
            "mark_over" to "AFTER UPDATE OF read ON chapters WHEN OLD.read != NEW.read AND $NOT_INCOGNITO " +
                "BEGIN UPDATE chapters SET firstReadAt = CASE WHEN NEW.read = 1 THEN $NOW END WHERE id = NEW.id " +
                "AND NEW.firstReadAt IS OLD.firstReadAt AND EXISTS " +
                "(SELECT 1 FROM $READ_REQUESTS WHERE chapterId = NEW.id AND onlyHere = $ONLY_HERE_DATED); " +
                "DELETE FROM $READ_REQUESTS WHERE chapterId = NEW.id AND read != NEW.read; END",
        ).mapKeys { PRIVATE_PREFIX + it.key }

        private fun earliest(a: Long?, b: Long?): Long? = if (a == null || (b != null && b < a)) b else a
    }
}
