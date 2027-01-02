package io.grimoire.app.data.sync

import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.book.PASSED
import io.grimoire.app.data.book.hasLastingAddress
import io.grimoire.app.data.book.syncedChapterUrl
import io.grimoire.app.data.local.dao.HISTORY_LISTED
import io.grimoire.app.data.local.dao.OLD_READING_PLACE
import io.grimoire.reading.Reason
import io.grimoire.reading.epub.NumberingApp
import io.grimoire.reading.place.PlaceArrival
import io.grimoire.reading.place.PlaceOffer
import io.grimoire.reading.place.PlaceRule
import io.grimoire.reading.place.ResumeConflict
import io.grimoire.reading.place.ResumeDecision
import io.grimoire.reading.place.ContinueChapter
import io.grimoire.reading.place.ContinueRule
import io.grimoire.reading.place.ResumeRule
import io.grimoire.reading.place.StampedPlace
import io.grimoire.reading.sync.ALL_UNCHANGED_MASK
import io.grimoire.reading.sync.BookFileRefusal
import io.grimoire.reading.sync.ChapterMark
import io.grimoire.reading.sync.ChapterMarks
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
import io.grimoire.reading.sync.SyncFeatures
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncLimits
import io.grimoire.reading.sync.SyncCollection
import io.grimoire.reading.sync.SyncMirror
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlRow
import io.grimoire.reading.sync.SyncState
import io.grimoire.reading.sync.SyncTransaction
import io.grimoire.reading.sync.decodeHlc
import io.grimoire.reading.sync.queue
import io.grimoire.reading.sync.queueAt
import io.grimoire.reading.sync.queueChapterMarks
import io.grimoire.reading.sync.queueWithRequestOrigin
import io.grimoire.reading.sync.syncState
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
 * when, in `sync_changes`. [collection] compares each noted row with what sync knows of
 * it (the stored record with the queued edits applied) and queues an edit for what
 * differs, stamped with the time of the change. A change made and undone queues nothing.
 * [seed] runs the same steps before the initial sync.
 *
 * **From sync to the app.** [stored] writes a record over its row, except a value
 * that an edit still queued sets. A novel the service holds in the library gets a row
 * here if it has none. [removed] takes back a record the service has no longer.
 * Only chapters of a novel in the library here are written.
 *
 * **An edit the service refused** is not counted as known. A move into hiding still
 * protects the local category, so a private book stays private until retry.
 * When its row is next compared with sync, the edit is dropped and what the row
 * says then is queued in its place.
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

    /** Active transaction owning the per-transaction caches below. */
    private var txSync: SyncTransaction? = null

    /** The chapter rows of a novel by URL, read once in a transaction: `chapters` has no index on the URL. */
    private val chapterRows = HashMap<Long, HashMap<String, MutableList<ChapterRow>>>()

    /** The chapters of source EPUBs, with what records are theirs. */
    private var sourceChapters: SourceChapters? = null

    /** The rows of the novels in the library by sync id, worked out once in a transaction. */
    private var libraryRows: Map<String, Long>? = null

    /** Novel rows sync put in the library in this transaction. The next [collection] weighs them; until then they are not written. */
    private val entering = HashSet<Long>()

    /** The source EPUBs of which this pull brought chapter records. */
    private val pulledEditions = HashSet<String>()

    /** Waiting whole-list chapter marks per novel, cached across calls in one transaction. */
    private val marksCache = HashMap<String, List<Pair<QueuedEdit, Map<String, ChapterMark>>>>()

    /** Chapter sync ids with waiting or refused single CHAPTER_STATE edits, loaded once per transaction. */
    private var waitingSingleChapterIds: HashSet<String>? = null
    private var refusedSingleChapterIds: HashSet<String>? = null

    /** Chapter row ids with private Incognito marks (`onlyHere > 0`) or progress, loaded once per transaction. */
    private var onlyHereIds: HashSet<Long>? = null
    private var incognitoProgressIds: HashSet<Long>? = null

    /** Active `kept_places` offers by chapter row id, loaded once per transaction when needed. */
    private var keptPlaces: HashMap<Long, PlaceOffer>? = null

    /** Transaction-scoped flags cached across multiple [stored]/[removed]/[chapterAbsent] calls. */
    private var settledState: Boolean? = null
    private var incognitoState: Boolean? = null
    private var incognitoProgressTablePresent: Boolean? = null
    private var mirroredResumesTablePresent: Boolean? = null

    /**
     * The place sync held for a chapter when the first record arrived that the open reader
     * put off. By the time the reader closes, that record has replaced it.
     */
    private val beforeReader = HashMap<Long, StampedPlace?>()

    private var chapterExchange: ChapterOutbox? = null

    private fun forget() {
        chapterExchange = null
        txSync = null
        chapterRows.clear()
        sourceChapters = null
        libraryRows = null
        entering.clear()
        forgetOutboxCaches()
        onlyHereIds = null
        incognitoProgressIds = null
        keptPlaces = null
        settledState = null
        incognitoState = null
        incognitoProgressTablePresent = null
        mirroredResumesTablePresent = null
    }

    private fun forgetOutboxCaches() {
        marksCache.clear()
        waitingSingleChapterIds = null
        refusedSingleChapterIds = null
    }

    private fun passFor(sql: SyncSql, sync: SyncTransaction): Pass {
        if (txSync !== sync) {
            forget()
            txSync = sync
        }
        return Pass(sql, sync)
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
        sql.execute(OPENINGS_TABLE)
        sql.execute(SIGNED_OUT_TABLE)
        sql.execute(OPEN_MOVES_TABLE)
        sql.execute(KNOWN_READ_TABLE)
        sql.execute(PLACES_OUTSIDE_TABLE)
        sql.execute(UNREAD_HERE_TABLE)
        sql.execute("DELETE FROM $UNREAD_HERE WHERE chapterId NOT IN (SELECT id FROM chapters)")
        sql.execute(SourceChapters.TAKEN_BACK_TABLE)
        sql.execute(NumberWriters.CREATE)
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
        replaceTriggers(sql, KNOWN_READ, KNOWN_TRIGGERS)
        upgradePrivateTriggersIfPresent(sql)
        // Not at a sign-in: there the library is weighed against what sync held, and says what was read since.
        if (installed && !hadMirroredResumes && hasStoredProgressOrResumes(sql)) {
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
        // What was opened while signed out ends here; on a device that never was signed in, all of it.
        sql.execute("INSERT OR IGNORE INTO $SIGNED_OUT (id, since, until) VALUES (1, 0, NULL)")
        sql.execute("UPDATE $SIGNED_OUT SET until = $NOW")
        sql.execute("DELETE FROM sync_category_rows WHERE localId NOT IN (SELECT id FROM categories WHERE isDefault = 0)")
        sql.execute("$NOTE SELECT '$CATEGORY', id, '$CHANGED', $NOW, NULL, NULL FROM categories WHERE isDefault = 0 ORDER BY id")
        sql.execute(
            "$NOTE SELECT '$NOVEL', id, '$ENTERED', $NOW, sourceId, NULL FROM novels " +
                "WHERE favorite = 1 AND ${synced()} ORDER BY id",
        )
        // A book removed while signed out may return on the first pull. Keep a local move into hiding.
        if (hasRemovedNovelsTable(sql)) sql.execute(
            "$NOTE SELECT '$NOVEL', n.id, '$ENTERED', $NOW, n.sourceId, NULL FROM $REMOVED_NOVELS r " +
                "JOIN novels n ON n.id = r.novelId JOIN sync_novels s ON s.id = r.syncId " +
                "WHERE n.favorite = 0 AND (s.inLibrary = 1 OR n.categoryId IN (SELECT id FROM categories WHERE isHidden = 1))",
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
     * From now on openings are made while signed out. Not moved while what was opened before the last
     * sign-in still waits to be weighed: that sign-in has not finished.
     */
    private fun markSignOut(sql: SyncSql) {
        sql.execute(OPENINGS_TABLE)
        sql.execute(SIGNED_OUT_TABLE)
        // What was opened here and not sent yet is weighed at the next sign-in, however long ago that was.
        val unsent = sql.query("SELECT novelId FROM $OPENINGS WHERE reopenedAt IS NOT NULL OR settled = 0") { it.text(0)!! } +
            sql.query("SELECT record FROM sync_outbox WHERE kind = '${RecordKind.RESUME.name}'") { it.text(0)!! } +
            sql.query(
                "SELECT n.sourceId, n.url FROM sync_changes c JOIN novels n ON n.id = c.localId " +
                    "WHERE c.kind = '$RESUME' AND c.field = '$OPENED'",
            ) { row -> wireSource(row.long(0)!!, row.text(1)!!)?.let { SyncIds.novelId(it, row.text(1)!!) } }.filterNotNull() +
            openedOutsideLibrary(sql)
        sql.execute("DELETE FROM $OPENINGS")
        for (id in unsent.distinct()) {
            sql.execute("INSERT INTO $OPENINGS (novelId, settled, knownRead) VALUES (?, 0, 0)", listOf(id))
        }
        if (triggers(sql).isEmpty()) return
        val pulled = sql.query("SELECT fullResync FROM sync_state LIMIT 1") { it.long(0) }.firstOrNull() == 0L
        val waits = sql.query("SELECT 1 FROM sync_changes WHERE kind = '$RESUME' AND field = '$BACKFILL' LIMIT 1") { it }.isNotEmpty()
        if (pulled && !waits) {
            sql.execute(
                "INSERT OR REPLACE INTO $SIGNED_OUT (id, since, until, seen) " +
                    "VALUES (1, $NOW, NULL, (SELECT COALESCE(MAX(seq), 0) FROM sync_chapter_states))",
            )
        }
    }

    /** Books outside the library with an opening that has not had its say: it has one when the book comes in. */
    private fun openedOutsideLibrary(sql: SyncSql): List<String> = sql.query(
        "SELECT n.sourceId, n.url, MAX(h.openedAt) FROM novels n JOIN reading_history h ON h.novelId = n.id " +
            "WHERE n.favorite = 0 AND ${synced("n.")} AND h.$HISTORY_LISTED " +
            "AND h.openedAt > COALESCE((SELECT since FROM $SIGNED_OUT), 0) GROUP BY n.id",
    ) { row ->
        wireSource(row.long(0)!!, row.text(1)!!)?.let { SyncIds.novelId(it, row.text(1)!!) to row.long(2)!! }
    }.filterNotNull().filter { (id, openedAt) ->
        sql.query("SELECT 1 FROM $OPENINGS WHERE novelId = ? AND settled >= ?", listOf(id, openedAt)) { it }.isEmpty()
    }.map { it.first }

    /**
     * Stops noting changes and forgets the notes. Keep category IDs with the library
     * so signing back into the same account does not create duplicate categories.
     */
    fun uninstall(sql: SyncSql) {
        markSignOut(sql)
        if (sql.hasChapterProtection()) sql.execute("DELETE FROM chapter_holds WHERE account IS NOT NULL")
        triggers(sql).keys.forEach { sql.execute("DROP TRIGGER $it") }
        sql.execute("DELETE FROM sync_changes")
        if (hasMarkActionsTable(sql)) {
            sql.execute("DELETE FROM $MARK_ACTION_CHAPTERS")
            sql.execute("DELETE FROM $MARK_ACTIONS")
        }
        if (hasRemovedNovelsTable(sql)) {
            sql.execute("DELETE FROM $REMOVED_NOVELS")
        }
        sql.execute("DROP TABLE IF EXISTS $OPEN_MOVES")
        sql.execute("DROP INDEX IF EXISTS index_sync_changes_row")
        NumberWriters.forget(sql)
    }

    override fun collection(): SyncCollection = CollectionPass()

    /** Explicit startup and work arriving during sync use the same transaction step. */
    suspend fun seed(store: SqlSyncStore, chunkSize: Int = DEFAULT_SEED_CHUNK_SIZE) {
        val pending = collection()
        store.seedInChunks(chunkSize) { sql, sync, limit ->
            pending.step(sql, sync, limit).also { settle(sql) }
        }
    }

    /**
     * Only page positions survive a commit. The note stays until its final page, so
     * a restarted process can start at zero and weigh again against the outbox.
     * A new note for the same row invalidates its page position too.
     */
    private inner class CollectionPass : SyncCollection {
        private var novelNote = 0L
        private var after = 0L
        private var reconcileNote = 0L
        private var reconcile = ReconcileProgress()

        /** The notes whose books were asked for what was read again outside the library: once, before their first page. */
        private val asked = HashSet<Long>()

        /** See [Pass.openings]: kept while the pages of one book go on. */
        private val openedAt = HashMap<Long, Map<String, Long>>()

        override suspend fun step(sql: SyncSql, sync: SyncTransaction, limit: Int): Boolean {
            forget()
            txSync = sync
            before = sql.query("SELECT COALESCE(MAX(id), 0) FROM sync_changes") { it.long(0)!! }.single()
            val lastAction = if (hasMarkActionsTable(sql)) {
                sql.query("SELECT COALESCE(MAX(id), 0) FROM $MARK_ACTIONS") { it.long(0)!! }.single()
            } else 0L
            val incoming = passFor(sql, sync)
            incoming.exchange.release { record ->
                when (record) {
                    is SyncRecord.ChapterState -> incoming.show(record, respectUncollectedNotes = true, preservePrivate = true)
                    is SyncRecord.Resume -> incoming.show(record, respectUncollectedNotes = true)
                    else -> Unit
                }
            }
            if (before == 0L && lastAction == 0L) return false
            val state = sync.state() ?: return false
            if (lastAction > 0L && !state.features.chapterMarks) {
                // The original chapter notes and requests are the single-edit fallback.
                sql.execute("DELETE FROM $MARK_ACTION_CHAPTERS")
                sql.execute("DELETE FROM $MARK_ACTIONS")
            }
            val through = if (state.features.chapterMarks) lastAction else 0L
            val actions = ArrayDeque(loadMarkActions(sql, through))
            val covered = loadCoveredReadIds(sql, through)
            val notes = ArrayDeque(notes(sql, covered))
            val pendingReads = covered.keys.toMutableSet()
            val chapterNotes = notes.filter { it.kind == CHAPTER }.associateBy { it.localId }
            val pendingProgress = chapterNotes.filterValues { PROGRESS in it.fields }.keys
            // A chapter that got another address since has its History there.
            if (after == 0L || chapterNotes.values.any { NEW in it.fields }) openedAt.clear()
            val pass = Pass(sql, sync, chapterNotes, pendingReads, openedAt)
            val settled = pass.settled()
            pass.resumesFollow(notes)
            if (settled) for (note in notes) {
                if (note.kind != NOVEL || ENTERED !in note.fields && MEMBERSHIP !in note.fields || note.ids.last() in asked) continue
                if (note.localId !in pass.readOutside) continue
                val entered = pass.entered(note)?.takeUnless { state.scanDirty && it.returning } ?: continue
                pass.keepMoved(entered.novelId, entered.localId)
                asked += note.ids.last()
            }
            val done = ArrayList<Long>()
            var room = limit
            while (room > 0) {
                if (nextIsAction(actions, notes)) {
                    val step = pass.takeMarkActionChunk(actions.first(), room, pendingProgress)
                    pendingReads.removeAll(step.handledChapterIds.toSet())
                    room -= step.cost
                    if (step.finished) actions.removeFirst()
                    continue
                }
                val note = notes.firstOrNull() ?: break
                // Leave the note on disk. A later page may hold the chapter that
                // would otherwise look like a local-only read to import.
                val waitForChapters = state.scanDirty && note.kind == NOVEL &&
                    (ENTERED in note.fields || MEMBERSHIP in note.fields) && pass.entered(note)?.returning == true
                if ((!settled && note.waits) || waitForChapters) {
                    notes.removeFirst()
                    continue
                }
                val version = note.ids.last()
                if (note.kind == UPGRADE && RECONCILE in note.fields) {
                    if (reconcileNote != version) {
                        reconcileNote = version
                        reconcile = ReconcileProgress()
                    }
                    val page = pass.reconcileStoredPage(reconcile, room)
                    room -= page.processed
                    if (!page.finished) break
                } else {
                    val continuing = version == novelNote
                    val deferRead = note.kind == CHAPTER && note.localId in pendingReads && READ !in note.fields
                    val entered = if (continuing) pass.entered(note) else {
                        room--
                        pass.take(note, deferReadToPendingAction = deferRead)
                    }
                    if (entered != null) {
                        if (!continuing) {
                            novelNote = version
                            after = 0L
                        }
                        if (room == 0) break
                        val page = pass.chaptersOf(entered, note.at, after, room)
                        room -= page.count
                        if (page.last != null) {
                            after = page.last
                            continue
                        }
                        after = 0L
                        // What the account has of it under old numbers was no reading of a book in the library until now.
                        if (pass.hasMoved(entered.localId)) numbersToRead(sql, entered.localId)
                        if (settled && entered.localId in pass.readOutside) {
                            sql.execute("DELETE FROM $PLACES_OUTSIDE WHERE chapterId IN (SELECT id FROM chapters WHERE novelId = ?)", listOf(entered.localId))
                        }
                    }
                    if (version == novelNote) novelNote = 0L
                }
                notes.removeFirst()
                done += if (settled) note.ids else note.ids - note.waiting.toSet()
            }
            for (some in done.chunked(MAX_ARGUMENTS)) {
                sql.execute("DELETE FROM sync_changes WHERE id IN (${some.joinToString { "?" }})", some)
            }
            // The caller may dequeue the edits just made before projecting a record.
            forget()
            return notes.isNotEmpty() || actions.isNotEmpty()
        }
    }

    private fun nextIsAction(actions: ArrayDeque<MarkAction>, notes: ArrayDeque<Note>): Boolean {
        val action = actions.firstOrNull() ?: return false
        val note = notes.firstOrNull() ?: return true
        return action.at < note.at || (action.at == note.at && action.changeStartId <= note.firstId)
    }

    private fun loadMarkActions(sql: SyncSql, beforeActions: Long): List<MarkAction> {
        if (beforeActions <= 0L) return emptyList()
        return sql.query(
            "SELECT id, novelLocalId, read, at, epoch, changeStartId, changeEndId FROM $MARK_ACTIONS " +
                "WHERE id <= ? ORDER BY at, id",
            listOf(beforeActions),
        ) {
            MarkAction(
                id = it.long(0)!!,
                novelLocalId = it.long(1)!!,
                read = it.long(2) != 0L,
                at = it.long(3)!!,
                epoch = it.text(4),
                changeStartId = it.long(5)!!,
                changeEndId = it.long(6)!!,
            )
        }
    }

    private fun loadCoveredReadIds(sql: SyncSql, beforeActions: Long): Map<Long, Long> {
        if (beforeActions <= 0L) return emptyMap()
        val map = HashMap<Long, Long>()
        sql.query(
            "SELECT c.chapterId, MAX(a.changeEndId) FROM $MARK_ACTION_CHAPTERS c " +
                "JOIN $MARK_ACTIONS a ON a.id = c.actionId WHERE a.id <= ? GROUP BY c.chapterId",
            listOf(beforeActions),
        ) {
            map[it.long(0)!!] = it.long(1)!!
        }
        return map
    }

    /** One durably captured bulk mark action from `sync_mark_actions`. */
    private class MarkAction(
        val id: Long,
        val novelLocalId: Long,
        val read: Boolean,
        val at: Long,
        val epoch: String?,
        val changeStartId: Long,
        val changeEndId: Long,
    )

    /** Result of processing one bounded chunk of a [MarkAction]. */
    private class MarkActionStep(
        val cost: Int,
        val finished: Boolean,
        val handledChapterIds: Collection<Long>,
    )

    /** Cursor through stored chapter progress (phase 0) and resumes (phase 1) during upgrade reconciliation. */
    private class ReconcileProgress(var phase: Int = 0, var afterId: String = "")

    /** One bounded page of upgrade reconciliation. */
    private class ReconcileStep(val processed: Int, val finished: Boolean)

    /** A novel that came into sync: its chapters are to be weighed too. */
    private class Entered(
        val novelId: String,
        val localId: Long,
        /** True when this row was previously mirrored and removed, rather than a first-time import. */
        val returning: Boolean = false,
    )

    /** Chapters weighed in one go. [last] is the row to go on after, or null when there are no more. */
    private class Weighed(val count: Int, val last: Long?)

    override suspend fun stored(sql: SyncSql, sync: SyncTransaction, record: SyncRecord) = stored(sql, sync, record, null)

    override suspend fun stored(sql: SyncSql, sync: SyncTransaction, record: SyncRecord, previous: SyncRecord.ChapterState?) {
        val pass = passFor(sql, sync)
        when (record) {
            is SyncRecord.Novel -> pass.show(record)
            is SyncRecord.Category -> pass.show(record)
            is SyncRecord.ChapterState -> {
                if (!pass.accepts(record, pulling = true)) return
                val prior = previous?.takeIf { pass.accepts(it) }
                if (prior != null) pass.replaced(prior, record)
                if (pass.isSourceBook(record.novelId)) pass.sources.heard(record, prior)
                pass.show(record, known = prior.place())
                pass.arrived(record)
            }
            is SyncRecord.Resume -> pass.show(record)
            is SyncRecord.Repo, is SyncRecord.Source, is SyncRecord.Deleted, is SyncRecord.Other -> Unit
        }
    }

    /**
     * The service has the record no longer: a category was deleted, or a restore took
     * the account back to before the record was made. A category goes here too. A
     * novel leaves the library and a chapter is unread, and both keep their rows.
     */
    override suspend fun removed(sql: SyncSql, sync: SyncTransaction, record: SyncRecord) {
        val pass = passFor(sql, sync)
        when (record) {
            is SyncRecord.Novel -> pass.show(record.copy(inLibrary = false))
            is SyncRecord.Category -> pass.remove(record)
            is SyncRecord.ChapterState -> {
                pass.sources.forgetHeard(record.chapterId)
                if (!pass.accepts(record)) return
                // The old chapter is about to disappear from the cache. An
                // unfavorited book cannot be written until it returns.
                record.progress?.fraction?.takeIf { it > 0.0 }?.let { fraction ->
                    sql.execute(
                        "INSERT OR REPLACE INTO sync_removed_places (novelId, chapterUrl, fraction) " +
                            "SELECT novelId, ?, ? FROM $REMOVED_NOVELS WHERE syncId = ?",
                        listOf(record.chapterUrl, fraction, record.novelId),
                    )
                }
                pass.show(
                    record.copy(read = false, firstReadAt = null, progress = ChapterProgress(0.0)),
                    removing = true,
                )
                pass.takenBack(record)
            }
            is SyncRecord.Resume -> pass.remove(record)
            is SyncRecord.Repo, is SyncRecord.Source, is SyncRecord.Deleted, is SyncRecord.Other -> Unit
        }
    }

    override suspend fun chapterAbsent(
        sql: SyncSql,
        sync: SyncTransaction,
        novelId: String,
        chapterId: String,
        chapterUrl: String,
    ) {
        val pass = passFor(sql, sync)
        pass.show(
            SyncRecord.ChapterState(
                chapterId = chapterId,
                novelId = novelId,
                chapterUrl = chapterUrl,
                read = false,
                firstReadAt = null,
                progress = ChapterProgress(0.0),
                seq = 0,
                hlc = Hlc(0, 0, ""),
            ),
            removing = true,
        )
    }

    override suspend fun reconcileChapter(sql: SyncSql, sync: SyncTransaction, record: SyncRecord.ChapterState) {
        passFor(sql, sync).show(record, known = record.place(), preservePrivate = true)
    }

    override suspend fun fileRefused(sql: SyncSql, sync: SyncTransaction, refusal: BookFileRefusal, features: SyncFeatures) {
        BookLockerSync.remember(sql, sync.state()?.account ?: return, refusal, features)
    }

    /** What comes now is older than some requests, and still wins: the account was put back on purpose. */
    override suspend fun accountReset(sql: SyncSql, sync: SyncTransaction) {
        sql.execute("DELETE FROM $READ_REQUESTS WHERE onlyHere = 0")
        if (hasMarkActionsTable(sql)) {
            val newEpoch = sync.state()?.currentEpoch()
            if (newEpoch != null) {
                sql.execute(
                    "DELETE FROM $MARK_ACTION_CHAPTERS WHERE changed = 0 AND actionId IN " +
                        "(SELECT id FROM $MARK_ACTIONS WHERE (epoch IS NULL OR epoch != ?))",
                    listOf(newEpoch),
                )
            } else {
                sql.execute(
                    "DELETE FROM $MARK_ACTION_CHAPTERS WHERE changed = 0",
                )
            }
            sql.execute(
                "DELETE FROM $MARK_ACTIONS WHERE NOT EXISTS " +
                    "(SELECT 1 FROM $MARK_ACTION_CHAPTERS c WHERE c.actionId = $MARK_ACTIONS.id)",
            )
        }
        onlyHereIds = null
    }

    /** Reconciles pending changes against the complete pull before pushing. */
    override suspend fun pulled(sql: SyncSql, sync: SyncTransaction) {
        val pass = passFor(sql, sync)
        pass.checkOpenMoves()
        pass.finishMissingCategories()
        pass.readNumbers()
        pass.reconcileResumes()
        pass.completeEdits()
        pass.sendOvertaken(pulledEditions)
        pulledEditions.clear()
    }

    override suspend fun recheckChapters(sql: SyncSql, sync: SyncTransaction, entries: List<QueuedEdit>): Boolean =
        passFor(sql, sync).exchange.check(entries).also { if (it) forgetOutboxCaches() }

    override suspend fun looksFirst(sql: SyncSql, sync: SyncTransaction, edit: SyncEdit): Boolean {
        val novelId = when (edit) {
            is SyncEdit.PutChapterState -> edit.novelId
            is SyncEdit.PutChapterMarks -> edit.novelId
            else -> return false
        }
        return passFor(sql, sync).isSourceBook(novelId)
    }

    /**
     * Reconciles stored remote progress for [localId] after the active reader closes without
     * writing newer local progress. When [reset] is true and no newer stored progress exists,
     * clears local progress, legacy offsets, and portable checkpoint. Runs in one sync
     * transaction, collecting pending notes first and settling mirror writes so no compensating
     * edit is queued.
     */
    suspend fun reconcileDeferredChapter(store: SqlSyncStore, localId: Long, reset: Boolean = false) {
        store.transactionWithSql { sql, sync ->
            passFor(sql, sync).reconcileChapterProgress(localId, reset)
        }
    }

    override suspend fun settle(sql: SyncSql) {
        forget()
        sql.execute("DELETE FROM sync_changes WHERE id > ? AND field NOT IN ('$ENTERED', '$BACKFILL', '$ASKED', '$NUMBERS')", listOf(before))
    }

    private class Reopening(val novelId: String, val url: String, val at: Long, val knownRead: Boolean)

    /** What the account says of a chapter under its old numbers: its last mark, its earliest date, and its last place with the time it was made. */
    private class ByNumber(val read: Boolean?, val markedAt: Hlc?, val firstReadAt: Long?, val placedAt: Long?, val fraction: Double?)

    /** What sync holds of a chapter that comes in: whether it is read, and the place in it. */
    private class Told(val read: Boolean, val fraction: Double?)

    /** A chapter with a place from outside the library: when it was last opened and moved in, and whether it was [known] as finished then. */
    private class MovedOutside(val chapter: ChapterRow, val openedAt: Long?, val movedAt: Long, val known: Boolean)

    private class ResumeWeighed(
        val decision: ResumeDecision,
        val chapters: List<ChapterRow>,
        val waitingIndex: Int?,
        val arriving: SyncRecord.Resume?,
        val arrivingIndex: Int?,
        val edit: SyncEdit.PutResume,
        val waitingFirstReadAt: Long?,
    )

    /** One row that changed: what changed in it, and when it last did. */
    private class Note(val kind: String, val localId: Long, val left: Pair<Long, String>?) {
        val ids = ArrayList<Long>()

        /** Those of [ids] that are [BACKFILL] notes: before a full pull ends they stay. */
        val waiting = ArrayList<Long>()
        val fields = HashSet<String>()
        var at = 0L
        var signingIn = false
        val choiceTimes = if (kind == NOVEL) mutableMapOf<String, Long>() else null

        /** Earliest `sync_changes.id` included in this note, used for causal tie-breaking with mark actions. */
        var firstId = Long.MAX_VALUE

        /** The address of the chapter opened last, of a [RESUME] note that names one. */
        var opened: String? = null
        /** Latest `sync_changes.id` for an [OPENED] note on this novel. */
        var openedId = 0L

        /** Whether another chapter than [opened] was opened since the last collection. */
        var openedElsewhere = false

        /** The addresses the chapter had before, of a [CHAPTER] note that names them. */
        val moved = LinkedHashSet<String>()

        /** When the reader last marked the chapter, and was last at a place in it. A new address is none of that. */
        var markedAt: Long? = null
        var placedAt: Long? = null

        /** Only asks what sync lacks: it is weighed once sync holds what the account has. */
        val waits get() = fields == setOf(BACKFILL)
    }

    /**
     * The notes up to [before], one for each row, in the order of each row's last change.
     * Excludes `chapter`/`read` rows whose `id <= coveredReadIds[localId]` because those reads
     * are owned by a durable [MarkAction] with its own timestamp.
     */
    private fun notes(sql: SyncSql, coveredReadIds: Map<Long, Long> = emptyMap()): Collection<Note> {
        if (before <= 0L) return emptyList()
        val notes = LinkedHashMap<Any, Note>()
        sql.query(
            "SELECT kind, localId, field, at, sourceId, url, id FROM sync_changes WHERE id <= ? ORDER BY id", listOf(before),
        ) { row ->
            val kind = row.text(0)!!
            val localId = row.long(1)!!
            val field = row.text(2)!!
            val rowId = row.long(6)!!
            if (kind == CHAPTER && field == READ) {
                val coveredEnd = coveredReadIds[localId]
                if (coveredEnd != null && rowId <= coveredEnd) return@query
            }
            // A novel that left is known by what it was, not by its row.
            val left = if (field == LEFT) row.long(4)!! to row.text(5)!! else null
            val key: Any = left ?: (kind to localId)
            val note = notes.remove(key) ?: Note(kind, localId, left)
            note.ids += rowId
            note.firstId = minOf(note.firstId, rowId)
            if (field == BACKFILL) note.waiting += rowId
            note.fields += field
            // Only the sign-in inventory names the source on an ENTERED note.
            if (field == ENTERED && row.long(4) != null) note.signingIn = true
            if (field == IN_CATEGORY || field == RATING || field == OVERRIDES) note.choiceTimes?.set(field, row.long(3)!!)
            if (field == OPENED) {
                if (note.opened != null && row.text(5) != null && note.opened != row.text(5)) note.openedElsewhere = true
                note.opened = row.text(5) ?: note.opened
                note.openedId = maxOf(note.openedId, rowId)
            }
            if (field == NEW) row.text(5)?.let { note.moved += it }
            if (field == READ || field == ASKED) note.markedAt = maxOf(note.markedAt ?: 0L, row.long(3)!!)
            if (field == PROGRESS) note.placedAt = row.long(3)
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
        val sentCover get() = cover.takeUnless { sourceId == LOCAL_SOURCE_ID || it?.startsWith("file:", ignoreCase = true) == true }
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
        val oldPlace: Boolean,
    )

    /** What a chapter is called. The source may give no title, no number, or neither. */
    private data class Label(val title: String?, val number: Double?) {
        val isEmpty get() = title == null && number == null
    }

    /** What sync knows of a novel: its record with the queued edits applied. */
    private class KnownNovel(record: SyncRecord.Novel?) {
        val recorded = record != null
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

    /** The edits queued for a chapter. [ofAnother] when some at its address are about another one: they are left out. */
    private data class ChapterEdits(
        val waiting: List<SyncEdit.PutChapterState>, val refused: List<SyncEdit.PutChapterState>,
        /** The last stamp of these. */
        val ofAnother: Hlc?,
        /** The stamp of the last one that says all there is to say. */
        val whole: Hlc?,
        val last: Hlc?,
        /** The stamp of the last one that is a mark and nothing else, as the reader made it at this address. */
        val marked: Hlc?,
    )

    private class KnownCategory(val name: String?, val order: Int?, val hidden: Boolean?)

    private class MarkActionChapterItem(
        val chapterId: Long,
        val changed: Boolean,
        val row: ChapterRow,
        val storedRecord: SyncRecord.ChapterState?,
    )

    private class BatchFirstReadCandidate<T>(
        val payload: T,
        val earliest: Long?,
        val shown: Long?,
        val desired: Long?,
        val needsFirstRead: Long?,
        val refusedPositions: List<Long>,
    )

    /** Chapter notes and action owners belong to this transaction alone. */
    private inner class Pass(
        private val sql: SyncSql,
        private val sync: SyncTransaction,
        private val chapterNotes: Map<Long, Note> = emptyMap(),
        private val actionChapters: Set<Long> = emptySet(),
        private val openedAt: HashMap<Long, Map<String, Long>> = HashMap(),
    ) {
        val exchange: ChapterOutbox get() = chapterExchange ?: ChapterOutbox(sql, sync).also { chapterExchange = it }

        private fun blocked(row: ChapterRow) = exchange.book(row.novelLocalId)?.blocked(row.url, expected = row.localId)

        fun accepts(record: SyncRecord.ChapterState, local: Long? = libraryRow(record.novelId), pulling: Boolean = false): Boolean {
            local ?: return true
            val book = (if (pulling) exchange.pullBook(local) else exchange.book(local)) ?: return true
            if (book.accepts(record)) return true
            if (record.seq > 0 && !book.detached(record.chapterUrl, record.hlc)) {
                exchange.remember(book, record.chapterUrl, resume = false)
            }
            return false
        }

        private fun accepts(record: SyncRecord.Resume, local: Long): Boolean {
            val book = exchange.book(local) ?: return true
            if (book.accepts(record)) return true
            val address = book.address(record.chapterId)
            if (address != null && !book.detached(address, record.hlc)) exchange.remember(book, address, resume = true)
            return false
        }

        private val noted = chapterNotes.keys + actionChapters
        private val records = SyncRecords(sql)
        val sources: SourceChapters get() = sourceChapters ?: SourceChapters(sql).also { sourceChapters = it }
        private var clockStateLoaded = false
        private var cachedClockState: SyncState? = null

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

        private fun loadOnlyHereIds(): HashSet<Long> = onlyHereIds ?: sql.query(
            "SELECT chapterId FROM $READ_REQUESTS WHERE onlyHere > 0",
        ) { it.long(0)!! }.toCollection(HashSet()).also { onlyHereIds = it }

        private fun loadIncognitoProgressIds(): HashSet<Long> = incognitoProgressIds ?: (
            if (!hasIncognitoProgressTable()) HashSet()
            else sql.query("SELECT chapterId FROM $INCOGNITO_PROGRESS") { it.long(0)!! }.toCollection(HashSet())
            ).also { incognitoProgressIds = it }

        private fun loadWaitingSingleChapterIds(): HashSet<String> = waitingSingleChapterIds ?: sql.query(
            "SELECT DISTINCT record FROM sync_outbox WHERE kind = 'CHAPTER_STATE' AND rejection IS NULL",
        ) { it.text(0)!! }.toCollection(HashSet()).also { waitingSingleChapterIds = it }

        private fun loadRefusedSingleChapterIds(): HashSet<String> = refusedSingleChapterIds ?: sql.query(
            "SELECT DISTINCT record FROM sync_outbox WHERE kind = 'CHAPTER_STATE' AND rejection IS NOT NULL",
        ) { it.text(0)!! }.toCollection(HashSet()).also { refusedSingleChapterIds = it }

        private fun isIncognitoProgress(chapterId: Long): Boolean = chapterId in loadIncognitoProgressIds()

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
            row.long(8) == 1L,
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
            val entries = sync.queuedFor(ref, 0)
            val checked = if (ref.kind == RecordKind.RESUME && exchange.check(entries)) sync.queuedFor(ref, 0) else entries
            val (refused, waiting) = checked.partition { it.rejection != null }
            if (weighing && refused.isNotEmpty()) sync.dequeue(refused.map { it.position })
            return waiting.map { it.edit } to refused.map { it.edit }
        }

        private suspend fun waiting(ref: RecordRef, weighing: Boolean = false): List<SyncEdit> = queued(ref, weighing).first

        private suspend fun waitingChapterMarks(novelId: String): List<Pair<QueuedEdit, Map<String, ChapterMark>>> {
            val raw = marksCache.getOrPut(novelId) {
                sync.queuedChapterMarks(novelId)
                    .filter { it.rejection == null }
                    .map { entry ->
                        val edit = entry.edit as SyncEdit.PutChapterMarks
                        val book = libraryRow(novelId)?.let(exchange::book)
                        entry to edit.chapters.filterNot { book?.detached(it.chapterUrl, entry.hlc) == true }
                            .associateBy { it.chapterUrl }
                    }
            }
            val settling = sync.settlingOutboxPosition()
            return if (settling == null) raw else raw.filter { it.first.position != settling }
        }

        private suspend fun chapterEdits(
            novelId: String,
            chapterId: String,
            chapterUrl: String,
            weighing: Boolean = false,
            keepRequestFor: Boolean? = null,
            row: ChapterRow? = null,
        ): ChapterEdits {
            val hasSingleWaiting = chapterId in loadWaitingSingleChapterIds()
            val hasSingleRefused = weighing && chapterId in loadRefusedSingleChapterIds()
            val singleWaiting: List<QueuedEdit>
            val refused: List<QueuedEdit>
            if (hasSingleWaiting || hasSingleRefused) {
                val book = row?.let { exchange.book(it.novelLocalId) }
                val partitioned = sync.queuedFor(RecordRef(RecordKind.CHAPTER_STATE, chapterId), 0)
                    .filterNot { book?.detached(chapterUrl, it.hlc) == true }
                    .partition { entry ->
                        // Recollecting a place or label cannot turn a parked
                        // unchanged request into a new mark at the note's time.
                        val keep = keepRequestFor != null && entry.requestEpoch != null &&
                            (entry.edit as? SyncEdit.PutChapterState)?.read?.read == keepRequestFor
                        entry.rejection != null && !keep
                    }
                refused = partitioned.first
                singleWaiting = partitioned.second
                if (weighing && refused.isNotEmpty()) {
                    sync.dequeue(refused.map { it.position })
                    if (singleWaiting.none { it.rejection != null }) refusedSingleChapterIds?.remove(chapterId)
                }
            } else {
                singleWaiting = emptyList()
                refused = emptyList()
            }
            val listMatches = waitingChapterMarks(novelId).mapNotNull { (entry, byUrl) ->
                val mark = byUrl[chapterUrl] ?: return@mapNotNull null
                val edit = entry.edit as SyncEdit.PutChapterMarks
                entry to edit.asSingle(mark)
            }
            val singles = singleWaiting.mapNotNull { e -> (e.edit as? SyncEdit.PutChapterState)?.let { e to it } }
            val all = if (listMatches.isEmpty()) singles else (singles + listMatches).sortedBy { it.first.position }
            val waiting = if (row == null) all else all.filter { (entry, edit) -> !isOfAnother(row, edit.chapterTitle, entry.hlc) }
            return ChapterEdits(
                waiting.map { it.second }, refused.mapNotNull { it.edit as? SyncEdit.PutChapterState },
                ofAnother = if (waiting.size == all.size) null else (all - waiting.toSet()).maxOf { it.first.hlc },
                whole = waiting.lastOrNull { (_, edit) -> edit.read != null && edit.progress != null }?.first?.hlc,
                last = waiting.maxOfOrNull { it.first.hlc },
                marked = waiting.filter { (_, edit) -> edit.read != null && edit.progress == null }.maxOfOrNull { it.first.hlc },
            )
        }

        /**
         * Whether the record or an unsent edit at the address of [row] is about another chapter. What goes out for
         * this one then says all there is to say, so it cannot go in a list.
         */
        private fun besideAnother(
            row: ChapterRow, record: SyncRecord.ChapterState?, singles: List<QueuedEdit>, lists: List<Pair<QueuedEdit, Map<String, ChapterMark>>>,
        ): Boolean = sources.has(row.novelLocalId, row.localId) && (
            isOfAnother(row, record?.chapterTitle, record?.hlc) ||
                singles.any { isOfAnother(row, (it.edit as? SyncEdit.PutChapterState)?.chapterTitle, it.hlc) } ||
                lists.any { (entry, byUrl) -> byUrl[row.url]?.let { isOfAnother(row, it.chapterTitle, entry.hlc) } == true })

        /**
         * What waits here was written before the pull brought another chapter's record to its address. It is said
         * completely then, and after that record: no mark or place of that chapter may stay under the title of this one.
         * And of a chapter that came here from another position, a device with the earlier file can have said something
         * later at that one. That is what goes out then.
         */
        suspend fun completeEdits() {
            val seen = HashSet<Pair<String, String>>()
            var after = 0L
            while (true) {
                val page = sync.queued(after, 200)
                for (entry in page) {
                    if (entry.rejection != null || entry.batch != null) continue
                    when (val edit = entry.edit) {
                        is SyncEdit.PutChapterState -> if (isSourceBook(edit.novelId)) seen += edit.novelId to edit.chapterUrl
                        is SyncEdit.PutChapterMarks -> if (isSourceBook(edit.novelId)) {
                            edit.chapters.forEach { seen += edit.novelId to it.chapterUrl }
                        }
                        else -> Unit
                    }
                }
                if (page.size < 200) break
                after = page.last().position
            }
            for ((novelId, url) in seen) {
                val rows = novelChapterRows(libraryRow(novelId) ?: continue)
                var row = rows[url]?.firstOrNull() ?: continue
                val id = SyncIds.chapterId(novelId, url)
                val held = records.chapterState(id)
                val other = held?.takeIf { isOfAnother(row, it.chapterTitle, it.hlc) }
                val mine = chapterEdits(novelId, id, url, row = row)
                if (mine.waiting.isEmpty()) continue
                val private = isOnlyHere(row.localId)
                val decision = sources.decision(row.novelLocalId, row.localId)
                // Unless the chapter that is there now has this name too. What is under an old number is read by [readNumbers].
                val there = decision?.takeIf { it.url != url && !private && !hasLastingAddress(url) }?.let { records.chapterState(SyncIds.chapterId(novelId, it.url)) }?.takeIf {
                    it.chapterTitle != null && !isOfAnother(row, it.chapterTitle, null) &&
                        rows[decision.url]?.any { now -> !isOfAnother(now, it.chapterTitle, it.hlc) } != true
                }
                // Or a device that has had this edition for longer, at the address where the chapter is now.
                val here = held?.takeIf { decision != null && !private && other == null && it.read != row.read }
                val marked = Hlc.newest(decision?.mark, mine.marked)
                val later = listOfNotNull(there, here)
                    .filter { record -> sources.markOf(record)?.let { marked == null || it > marked } == true }.maxByOrNull { it.hlc }
                if (later == null && (other == null || mine.whole?.let { it > other.hlc } == true)) continue
                if (later != null) {
                    row = takeDecision(row, later, undecided = marked == null)
                    rows[url]!![0] = row
                }
                val device = sync.state()?.deviceId ?: return
                queueAsOf(
                    SyncEdit.PutChapterState(
                        id, novelId, url, chapterTitle = row.label.title, chapterNumber = row.label.number,
                        firstReadAt = row.firstReadAt?.takeIf { !private && it >= EARLIEST_FIRST_READ },
                    ).whole(
                        if (private) row.copy(read = false) else row, row.progress?.takeIf { !isIncognitoProgress(row.localId) },
                        SourceChapters.Decision(later?.hlc ?: marked, decision?.place, url), replaces = other != null,
                    ),
                    checkNotNull(Hlc.newest(later?.hlc ?: mine.last, other?.hlc)).after(device), decision?.place,
                )
            }
        }

        /** Whether the chapters of the novel in this row left the numbers of earlier versions. */
        fun hasMoved(novel: Long): Boolean = sources.hasMoved(novel)

        /** Whether the novel with this sync id is a source EPUB in the library here. */
        fun isSourceBook(novelId: String): Boolean = libraryRow(novelId)?.let(sources::has) == true

        /** Notes what a pulled record asks for after the pull. */
        fun arrived(record: SyncRecord.ChapterState) {
            val novel = libraryRow(record.novelId) ?: return
            if (sources.isEarlier(novel, record.chapterUrl)) numbersToRead(sql, novel)
            else if (sources.has(novel) && !sources.hasMoved(novel)) pulledEditions += record.novelId
        }

        /** The account no longer has [record]. What it still has of the chapter under an old number counts again. */
        fun takenBack(record: SyncRecord.ChapterState) {
            val novel = libraryRow(record.novelId)?.takeIf(sources::hasMoved) ?: return
            for (row in novelChapterRows(novel)[record.chapterUrl].orEmpty()) sources.undecided(novel, row.localId)
            numbersToRead(sql, novel)
        }

        /** Of the books with a note for it: see [readNumbers]. */
        suspend fun readNumbers() {
            val books = sql.query("SELECT DISTINCT localId FROM sync_changes WHERE kind = '$NOVEL' AND field = '$NUMBERS'") { it.long(0)!! }
            for (book in books) if (book !in entering) {
                sql.execute("DELETE FROM sync_changes WHERE kind = '$NOVEL' AND field = '$NUMBERS' AND localId = ?", listOf(book))
                readNumbers(book)
            }
        }

        /**
         * What the account holds of the [novel] under old chapter numbers, from versions before the shared chapter list,
         * goes to the chapters it is about: each mark and place that is later than what is known here, and with the
         * time it was made to their addresses in the account too. What is in doubt changes nothing.
         */
        private suspend fun readNumbers(novel: Long) {
            val book = novelRow("n.id = ?", novel)?.takeIf { it.synced && it.inLibrary } ?: return
            val novelId = book.novelId
            records.resume(novelId)?.let { show(it, respectUncollectedNotes = true, again = true) }
            val numbered = records.chapterStatesOf(novelId).filter { sources.isEarlier(novel, it.chapterUrl) }.ifEmpty { return }
            val rows = novelChapterRows(novel)
            val latest = numbered.mapNotNull { record -> sources.chapterOf(novel, record)?.let { it to record } }
                .groupBy({ it.first }, { it.second })
            val device = sync.state()?.deviceId ?: return
            val known = decisions(
                sql, novel, book.sourceId, book.url, latest.keys.mapNotNull { url -> rows[url]?.firstOrNull()?.let { it.localId to url } }.toMap(), through = before,
            )
            for ((url, records) in latest) {
                val row = rows[url]?.firstOrNull() ?: continue
                // Two old numbers of one document. The later of them is what the reader did last, of marks and of places.
                fun placeIn(record: SyncRecord.ChapterState) = record.progress?.fraction?.asProgress()?.takeIf { sources.hasPlace(record) }
                val (mark, markAt) = records.mapNotNull { record -> sources.markOf(record)?.let { record to it } }.maxByOrNull { it.second } ?: (null to null)
                val placed = records.filter { placeIn(it) != null }.maxByOrNull { it.hlc }
                val doubted = sources.isDoubted(row.localId)
                val before = known[row.localId]?.takeUnless { doubted }
                var private = isOnlyHere(row.localId)
                val marked = before?.mark ?: row.firstReadAt?.takeIf { row.read && !doubted && !private }?.let { stampOf(it) }
                val place = placed?.let(::placeIn)
                // A mark the reader made for this device alone stays, until the account says the same. A place says nothing of it.
                val newerMark = mark != null && markAt != null && (marked == null || markAt > marked) && (!private || mark.read == row.read)
                val newerPlace = place != null && !row.keepItemAndOffer(placed) &&
                    (before?.place?.let { placed.hlc > it } ?: (doubted || row.oldPlace || place > (row.progress ?: 0.0)))
                if (!newerMark && !newerPlace) continue
                if (private && newerMark) {
                    endOnlyHere(row.localId)
                    private = false
                }
                val read = if (mark != null && newerMark) mark.read else row.read
                val first = if (private) row.firstReadAt else records.fold(row.firstReadAt) { first, record -> earliest(first, record.firstReadAt) }
                val progress = place?.takeIf { newerPlace && (it != row.progress || row.oldPlace) && !isIncognitoProgress(row.localId) }
                // An open page does not move. It takes the place when it is closed, if it was not read on by then.
                val open = progress != null && deferIfChapterActive(row.localId, false)
                if (progress != null && !open) writeChapterState(row.localId, read, first, progress)
                else if (read != row.read || first != row.firstReadAt) sql.execute(
                    "UPDATE chapters SET read = ?, firstReadAt = ? WHERE id = ?", listOf(if (read) 1L else 0L, first, row.localId),
                )
                if (read != row.read) wroteRead(row.localId)
                sources.endDoubt(row.localId)
                val now = row.copy(read = read, firstReadAt = first, progress = progress ?: row.progress, oldPlace = progress == null && row.oldPlace)
                rows.getValue(url)[0] = if (open) now.copy(progress = row.progress, oldPlace = row.oldPlace) else now
                val said = SourceChapters.Decision(markAt?.takeIf { newerMark } ?: marked, placed?.hlc?.takeIf { newerPlace }, url)
                sources.decided(novel, row.localId, said)
                // Of a private mark nothing goes out, also not that there is one.
                val decision = (before?.with(said) ?: said).let { if (private) SourceChapters.Decision(null, it.place, url) else it }
                queueAsOf(
                    SyncEdit.PutChapterState(
                        SyncIds.chapterId(novelId, url), novelId, url, chapterTitle = row.label.title, chapterNumber = row.label.number,
                        firstReadAt = first?.takeIf { !private && it >= EARLIEST_FIRST_READ },
                    ).whole(if (private) now.copy(read = false) else now, now.progress?.takeIf { !isIncognitoProgress(row.localId) }, decision, replaces = false),
                    checkNotNull(Hlc.newest(decision.mark ?: decision.place, null)).after(device), decision.place,
                    atStart = newerPlace && place == 0.0 && !isIncognitoProgress(row.localId),
                )
            }
        }

        /**
         * A device with another edition can have put its record in the place of one from here. Once that device has
         * this edition too, its chapter has a newer record at the address it has here. The old one says nothing any
         * more then, and what was read here of the chapter at its address goes out again, once for each edition.
         */
        suspend fun sendOvertaken(novelIds: Set<String>) {
            for (novelId in novelIds) {
                val rows = novelChapterRows(libraryRow(novelId) ?: continue).values.map { it.first() }.filter { syncedChapterUrl(it.url) != null }
                val held = records.chapterStatesByIds(rows.map { SyncIds.chapterId(novelId, it.url) })
                val (own, other) = rows.mapNotNull { row -> held[SyncIds.chapterId(novelId, row.url)]?.let { row to it } }
                    .partition { (row, record) -> !isOfAnother(row, record.chapterTitle, record.hlc) }
                val stamps = own.groupBy({ it.second.chapterTitle }, { it.second.hlc })
                for ((row, record) in other) {
                    if (!row.read && (row.progress ?: 0.0) <= 0.0) continue
                    if (record.chapterTitle == null || stamps[record.chapterTitle]?.singleOrNull()?.let { it > record.hlc } != true) continue
                    if (sources.sendsAgain(row.localId)) chapterChanged(novelId, row, setOf(NEW), clock.wallMillis())
                }
            }
        }

        private suspend fun known(novelId: String, weighing: Boolean = false): KnownNovel {
            val known = KnownNovel(records.novel(novelId))
            val (waiting, refused) = queued(RecordRef(RecordKind.NOVEL, novelId), weighing)
            // A refused move into hiding still protects the row. A refused move out
            // must never keep a later private choice on another device from showing.
            for (edit in refused.filterIsInstance<SyncEdit.PutNovel>()) {
                if (weighing) {
                    if (edit.membership != null) known.refused += MEMBERSHIP
                    if (edit.category != null) known.refused += IN_CATEGORY
                    if (edit.rating != null) known.refused += RATING
                    if (edit.overrides != null) known.refused += OVERRIDES
                } else {
                    // The separate open category may have succeeded after the add
                    // failed. A record with no membership revision is not a removal.
                    if (known.revision == 0L && edit.membership?.inLibrary == true) {
                        known.waiting += MEMBERSHIP
                        if (edit.rating != null) known.waiting += RATING
                        if (edit.overrides != null) known.waiting += OVERRIDES
                    }
                    val category = (edit.category as? Choice.Set)?.value
                    if (categoryRowOf(category)?.let { categoryRow(it)?.hidden } == true) known.waiting += IN_CATEGORY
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
        suspend fun take(note: Note, deferReadToPendingAction: Boolean = false): Entered? {
            if (note.kind == NOVEL && note.left == null && note.fields.remove(NUMBERS)) {
                // At a sign-in they are read after the chapters said what was done signed out: that is noted once more then.
                if (ENTERED !in note.fields || settled()) readNumbers(note.localId)
                if (note.fields.isEmpty()) return null
            }
            when {
                note.left != null -> novelLeft(note.left.first, note.left.second, note.at)
                note.kind == NOVEL -> return novelChanged(note)
                note.kind == CATEGORY -> categoryChanged(note.localId, note.at)
                note.kind == CHAPTER -> chapterChanged(note.localId, note.fields, note.at, deferReadToPendingAction = deferReadToPendingAction)
                note.kind == RESUME -> resumed(note.localId, note.opened, note.at, note.openedId, note.openedElsewhere)
            }
            return null
        }

        /** Refresh membership without replaying the novel edit on every chapter page. */
        fun entered(note: Note): Entered? {
            val row = novelRow("n.id = ?", note.localId)?.takeIf { it.inLibrary && it.synced } ?: return null
            return Entered(
                row.novelId,
                note.localId,
                returning = isReturningNovel(note.localId, row.novelId),
            )
        }

        /** Where the account resumes the novel in row [local], as a chapter here. */
        private fun resumeOf(novelId: String, local: Long): SyncRecord.Resume? = records.resume(novelId)?.let { sources.here(local, it) }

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
                val chapterUrl = syncedChapterUrl(row.text(0))
                val novelUrl = SyncLimits.url(row.text(2))
                val wire = novelUrl?.let { wireSource(row.long(1)!!, it) }
                if (chapterUrl != null && novelUrl != null && wire != null) {
                    val novelId = SyncIds.novelId(wire, novelUrl)
                    Triple(novelId, SyncIds.chapterId(novelId, chapterUrl), chapterUrl)
                } else null
            }.firstOrNull() ?: return
            val (novelId, chapterId, chapterUrl) = found
            val stored = records.chapterState(chapterId)
            if (stored != null && !accepts(stored)) return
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
        private suspend fun queue(
            edit: SyncEdit,
            at: Long,
            requestEpoch: String? = null,
            unchangedIndices: String? = null,
            requestStamp: Hlc? = null,
        ) {
            sync.queueWithRequestOrigin(
                edit, at, clock.monotonicAt(at), clock.generation(), anchor(), requestEpoch, unchangedIndices, requestStamp,
            )
            if (edit is SyncEdit.PutChapterState) waitingSingleChapterIds?.add(edit.chapterId)
        }

        /**
         * Queues all there is to say of a chapter as of [stamp], when the reader marked it, and its place as of [place]
         * when they were there later, or with [ownPlace] also when that was earlier. The start of a chapter is such a place
         * only when they went back there: [atStart]. It takes the place of what waits.
         */
        private suspend fun queueAsOf(
            edit: SyncEdit.PutChapterState, stamp: Hlc, place: Hlc? = null, ownPlace: Boolean = false, atStart: Boolean = false,
        ) {
            sync.dequeue(sync.queuedFor(edit.target, 0).filter { it.batch == null && it.rejection == null }.map { it.position })
            if (ownPlace && place != null && edit.progress != null && place.wallMillis < stamp.wallMillis) {
                sync.queueAt(edit.copy(progress = null), stamp, clock.wallMillis())
                sync.queueAt(edit.copy(read = null, firstReadAt = null), place, clock.wallMillis())
            } else sync.queueAt(edit, stamp, clock.wallMillis())
            if (place != null && place > stamp && ((edit.progress?.fraction ?: 0.0) > 0.0 || atStart && edit.progress != null)) {
                sync.queueAt(edit.copy(read = null, firstReadAt = null), place.after(stamp.deviceId), clock.wallMillis())
            }
            waitingSingleChapterIds?.add(edit.chapterId)
        }

        private suspend fun stampOf(at: Long): Hlc? = sync.state()?.let {
            Hlc(it.time(at, clock.monotonicAt(at), clock.generation(), anchor()).coerceAtLeast(0), 0, it.deviceId)
        }

        /**
         * What was done [at] this time before sync heard of it. Of a time that is not known, or has not come yet, only
         * that it was once: anything with a time stands over it, whichever the service hears of first.
         */
        private suspend fun stampOfDone(at: Long?): Hlc? =
            if (at == null || at > latestOpening()) sync.state()?.let { Hlc(UNDATED, 0, it.deviceId) } else stampOf(minOf(at, clock.wallMillis()))

        /**
         * Queues what the chapter in [row] says as it comes into sync: its mark and its place each with the time they
         * were made, as after a long time offline. What else there is goes [now].
         */
        private suspend fun queueAsDone(edit: SyncEdit.PutChapterState, row: ChapterRow, markedAt: Long?, placedAt: Long?, now: Long) {
            val placed = edit.progress?.let { stampOfDone(placedAt) }
            var marked = if (edit.read != null) stampOfDone(markedAt) else edit.firstReadAt?.let { stampOfDone(it) }
            // The service's clock can be a little behind this one, and takes no first read from after the mark.
            val first = edit.firstReadAt
            if (marked != null && first != null && marked.wallMillis in (UNDATED + 1) until first) marked = Hlc(first, 0, marked.deviceId)
            val dated = first == null || marked != null && first <= marked.wallMillis
            val bare = edit.copy(read = null, firstReadAt = null, progress = null)
            if (!dated || marked == null && placed == null) queue(bare.copy(firstReadAt = edit.firstReadAt.takeUnless { dated }), now)
            val mark = bare.copy(read = edit.read, firstReadAt = edit.firstReadAt.takeIf { dated })
            if (marked != null && (marked == placed || mark != bare)) {
                sync.queueAt(if (marked == placed) mark.copy(progress = edit.progress) else mark, marked, now)
            }
            if (placed != null && marked != placed) sync.queueAt(bare.copy(progress = edit.progress), placed, now)
            waitingSingleChapterIds?.add(edit.chapterId)
            // What arrives of the chapter under another address is weighed against these times.
            if (sources.has(row.novelLocalId, row.localId)) sources.decided(
                row.novelLocalId, row.localId,
                SourceChapters.Decision(
                    marked?.takeIf { edit.read != null && it.wallMillis > UNDATED }, placed?.takeIf { it.wallMillis > UNDATED }, row.url,
                ),
            )
        }

        private suspend fun told(novelId: String, row: ChapterRow, record: SyncRecord.ChapterState?): Told? =
            record?.let { Told(it.read, it.progress?.fraction) }
                ?: saidByNumbers(novelId, row.novelLocalId)[row.url]?.let { Told(it.read == true, it.fraction) }

        /**
         * When the chapter in [row] was last marked as it is, as far as that is known: the tap, or the first read. Until
         * the sign-out before this sign-in it was as sync was [told], so another mark was made after that. Null for a chapter
         * that can be unread only because its row is new: nothing shows that the reader marked it.
         */
        private suspend fun markedAt(row: ChapterRow, told: Told?): Long? {
            val known = askedAt(row) ?: signedOutWith(told)?.takeIf { told?.read != row.read }?.let { since ->
                if (row.read) afterSignOut(since, row.firstReadAt)
                else unreadHere(row.localId)?.let { if (it > latestOpening()) since else it } ?: row.firstReadAt?.let { afterSignOut(since, it) }
            } ?: row.firstReadAt?.takeIf { row.read }
            return listOfNotNull(known, sources.decision(row.novelLocalId, row.localId)?.mark?.let { sync.state().localOpeningTime(it.wallMillis) }).maxOrNull()
        }

        private fun unreadHere(chapter: Long): Long? = if (!hasUnreadHere) null else
            sql.query("SELECT at FROM $UNREAD_HERE WHERE chapterId = ?", listOf(chapter)) { it.long(0)!! }.firstOrNull()

        private val hasUnreadHere by lazy { hasTable(sql, UNREAD_HERE) }

        /** When the place in [row] is from. The app notes when a chapter was opened, and not each move in it. */
        private suspend fun placedAt(row: ChapterRow, told: Told?): Long? {
            val opened = openings(row.novelLocalId)[row.url]
            // While signed out no move is noted: who opened the chapter after the last one noted can have read on.
            movedOutside(row.localId)?.takeUnless { opened != null && opened > it && openedSignedOut(opened) }?.let { return it }
            val moved = sources.decision(row.novelLocalId, row.localId)?.place?.let { sync.state().localOpeningTime(it.wallMillis) }
            val last = listOfNotNull(opened, moved).maxOrNull()
            val since = signedOutWith(told)
            return when {
                // Another place than the one sync was told is from after the sign-out.
                since != null && told?.fraction?.let { it.asProgress() != row.progress } == true -> afterSignOut(since, last)
                // To open a finished chapter is no new finish, also when nobody knows when it was finished.
                row.read && (row.progress ?: 0.0) >= 1.0 -> row.firstReadAt ?: moved
                else -> last
            }
        }

        /**
         * Whether the reader went back to the title of the chapter in [row] while signed out: sync was [told] of a place in
         * it, and it was opened since. Any other chapter at its title may only never have been read here.
         */
        private suspend fun isBackAtTitle(row: ChapterRow, told: Told?): Boolean {
            if (row.oldPlace || row.progress != 0.0 || (told?.fraction ?: 0.0) <= 0.0) return false
            val since = signedOutWith(told) ?: return false
            return openings(row.novelLocalId)[row.url]?.let { it > since } == true
        }

        /** What was done after the sign-out. When nobody knows [at] what time, as by a clock that ran ahead, the sign-out is the time. */
        private fun afterSignOut(since: Long, at: Long?): Long = maxOf(since, at?.takeIf { it <= latestOpening() } ?: 0L)

        /** When this device signed out, if what sync was [told] is from before that: the account was not asked since. */
        private suspend fun signedOutWith(told: Told?): Long? = if (told == null || !hasOpenings || settled()) null else
            sql.query("SELECT since FROM $SIGNED_OUT WHERE since > 0") { it.long(0)!! }.firstOrNull()

        // A pre-sync place has no fraction to send. Give its opening the same clock as queueAsDone.
        private suspend fun ChapterRow.keepsItemOver(record: SyncRecord.ChapterState?): Boolean {
            if (!oldPlace || record == null) return false
            val fraction = record.progress?.fraction ?: return false
            val opened = openings(novelLocalId)[url] ?: return false
            // A remote resume can have arrived first and replaced the time in History.
            val mirrored = if (hasMirroredResumesTable()) readMirroredResume(novelLocalId) else null
            val local = if (mirrored != null && mirrored.chapterUrl == url && mirrored.openedAt == opened && (mirrored.historyRowId ?: 0L) > 0) {
                mirrored.previousOpenedAt ?: return false
            } else opened
            // A mark or a label can advance the chapter stamp without moving the reader.
            // Use the same comparison on arrival and on replay of a cached chapter.
            val placed = sql.query(
                "SELECT progressHlc FROM sync_chapter_states WHERE id=? AND progress=?",
                listOf(record.chapterId, fraction),
            ) { it.text(0)?.let(::decodeHlc) }.firstOrNull() ?: record.hlc
            return stampOfDone(local)?.let { it > placed } == true
        }

        // Adoption and edition matching may run without show(). Treat the item as a local
        // place that is staying, so an older but further account place can still be chosen.
        private suspend fun ChapterRow.keepItemAndOffer(record: SyncRecord.ChapterState?): Boolean {
            if (record == null || !keepsItemOver(record)) return false
            val before = kept(localId)
            val offer = PlaceRule.arrived(
                before,
                PlaceArrival(
                    local = progress, localWaits = true, readBefore = read, readAfter = record.read,
                    known = null, arriving = record.place(), device = sync.state()?.deviceId.orEmpty(),
                    open = isChapterOpen(localId), incognito = isIncognitoProgress(localId),
                ),
                clock.wallMillis(),
            )
            if (before != offer) keep(localId, offer)
            return true
        }

        /** When each chapter of the novel was last opened, by its address. Read once for a book: there can be thousands. */
        private fun openings(novel: Long): Map<String, Long> = openedAt.getOrPut(novel) {
            sql.query("SELECT chapterUrl, MAX(openedAt) FROM reading_history WHERE novelId = ? GROUP BY chapterUrl", listOf(novel)) {
                it.text(0)!! to it.long(1)!!
            }.toMap()
        }

        /**
         * The chapter was marked on a device with another edition, later than here: its row says so now. What nobody
         * decided here takes nothing from the place, and neither does the same mark: the further one counts then.
         */
        private suspend fun takeDecision(row: ChapterRow, record: SyncRecord.ChapterState, undecided: Boolean): ChapterRow {
            // A record without a place says nothing of the one here, and neither does one from before that.
            val moved = sources.decision(row.novelLocalId, row.localId)?.place
            val arriving = record.progress?.fraction?.asProgress()?.takeUnless {
                moved != null && moved > record.hlc || row.keepItemAndOffer(record)
            }
            val here = row.progress ?: 0.0
            val there = arriving ?: here
            val place = (if (undecided || record.read == row.read) maxOf(there, here) else there)
                .takeIf { (it != here || row.oldPlace && arriving != null) &&
                    !isIncognitoProgress(row.localId) && !deferIfChapterActive(row.localId, false) }
            val first = earliest(row.firstReadAt, record.firstReadAt)
            if (place != null) writeChapterState(row.localId, record.read, first, place) else sql.execute(
                "UPDATE chapters SET read = ?, firstReadAt = ? WHERE id = ?", listOf(if (record.read) 1L else 0L, first, row.localId),
            )
            wroteRead(row.localId)
            sources.decided(row.novelLocalId, row.localId, sources.decisionOf(record))
            return row.copy(read = record.read, firstReadAt = first, progress = place ?: row.progress, oldPlace = place == null && row.oldPlace)
        }

        /**
         * A first read made now, by the service's time. The app dates it by the wall clock,
         * which can be years off. One dated at another time than the change of its row is
         * older than this change, and nothing is known of the clock it was dated by.
         */
        private suspend fun firstRead(shown: Long, changed: Boolean, at: Long): Long {
            if (!changed || abs(at - shown) > SAME_MOMENT) return shown
            val state = (if (clockStateLoaded) cachedClockState else sync.state().also {
                cachedClockState = it
                clockStateLoaded = true
            })?.takeIf { it.serverTime != null } ?: return shown
            val off = state.time(at, clock.monotonicAt(at), clock.generation(), anchor()) - at
            return if (abs(off) > Hlc.MAX_AHEAD_MILLIS) shown + off else shown
        }

        private fun installedSourceName(sourceId: Long): String? =
            if (sourceId == LOCAL_SOURCE_ID) null
            else SyncLimits.text(sourceNameFor(sourceId)?.trim())?.trimEnd()?.takeIf { it.isNotEmpty() }

        /** Returns the novel when it came into sync, so that its chapters are weighed too. */
        private suspend fun novelChanged(note: Note): Entered? {
            val localId = note.localId
            val fields = note.fields
            val at = note.at
            // A row that is gone has said so in a note of its own.
            val row = novelRow("n.id = ?", localId) ?: return null
            if (!row.synced) return null
            val id = row.novelId
            val known = known(id, weighing = true)
            val nothing = SyncEdit.PutNovel(id, checkNotNull(row.wireSource), row.url)
            // What the user changed here, and what the service refused: both are asked about.
            val asked = fields + known.refused
            // A book the account has never seen stays local. A previous removal,
            // however, does not cancel a choice made during a brief return.
            if (!row.inLibrary && !known.inLibrary && !known.recorded) return null
            val entering = row.inLibrary && (MEMBERSHIP in fields || ENTERED in fields)
            val returning = entering && isReturningNovel(localId, id)
            // The user set it here: it changed, or a first-time novel comes in with a value of its own.
            // A returning previously mirrored novel takes stored sync fields unless explicitly changed here.
            val savedMember = note.signingIn && known.inLibrary
            val privateCategory = row.category?.let { categoryRow(it)?.hidden } == true
            fun mine(field: String, unset: Boolean): Boolean = when {
                field in asked -> true
                // A removal while signed out stays local. Restore with hiding on either side.
                savedMember && !row.inLibrary -> field != IN_CATEGORY || privateCategory
                savedMember && field == IN_CATEGORY -> true
                else -> entering && !returning && !unset
            }
            var edit = nothing
            val installedSource = installedSourceName(row.sourceId)
            // In the library here and not on the service: said with whatever else there is to say.
            if (row.inLibrary && !known.inLibrary) {
                edit = edit.copy(
                    membership = Membership(true, known.revision),
                    snapshot = NovelSnapshot(row.title, row.author, row.sentCover, installedSource ?: known.sourceName),
                )
            }
            val category = categoryRowOf(known.category)
            if (row.category != category) {
                val privateReturn = note.signingIn && (returning || !row.inLibrary) && privateCategory
                if (privateReturn || mine(IN_CATEGORY, row.category == null)) {
                    edit = edit.copy(category = row.category?.let { Choice.Set(categoryId(it, at)) } ?: Choice.Clear)
                } else if (entering && (category != null || known.category == null)) {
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
            if (!row.inLibrary) {
                // A removal can be undone on the service. The choices must already be there then,
                // even if a push ends between them and the removal. Keep each field's own time.
                val times = checkNotNull(note.choiceTimes)
                for (time in (times.values + at).distinct().sorted()) {
                    val choice = nothing.copy(
                        category = edit.category.takeIf { (times[IN_CATEGORY] ?: at) == time },
                        rating = edit.rating.takeIf { (times[RATING] ?: at) == time },
                        overrides = edit.overrides.takeIf { (times[OVERRIDES] ?: at) == time },
                    )
                    if (choice == nothing) continue
                    // A clock corrected after a move into hiding must not turn it
                    // into an undated choice that loses to an earlier open category.
                    val whenMade = if (choice.category != null && privateCategory) minOf(time, clock.wallMillis()) else time
                    val stamp = checkNotNull(stampOfDone(whenMade))
                    // An earlier choice may already have a counter in this same millisecond.
                    // Keep the tap time even if another row queued a later edit meanwhile.
                    val state = checkNotNull(sync.state())
                    val ordered = Hlc.stamp(
                        stamp.wallMillis, stamp.deviceId,
                        state.lastQueued?.takeIf { it.wallMillis == stamp.wallMillis },
                        state.floor?.takeIf { it.wallMillis == stamp.wallMillis },
                    )
                    sync.queueAt(choice, ordered, at)
                }
                if (MEMBERSHIP in asked && known.inLibrary) {
                    markRemovedNovel(localId, id)
                    queue(nothing.copy(membership = Membership(false, known.revision)), at)
                }
                return null
            }
            // A hidden category keeps the sign-in stamp. An undated open one only
            // fills a gap. A move away from a saved category happened after sign-out.
            val open = edit.category?.takeIf {
                entering && (ENTERED in fields || known.recorded) && IN_CATEGORY !in asked && !privateCategory
            }
            if (open != null) edit = edit.copy(category = null)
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
            if (open != null) {
                val since = if (savedMember) sql.query("SELECT since FROM $SIGNED_OUT WHERE since > 0") { it.long(0)!! }.firstOrNull() else null
                val move = sync.queueAt(nothing.copy(category = open), checkNotNull(stampOfDone(since)), at)
                if (move != null && savedMember && sync.state()?.pullFirst == true) {
                    val previous = known.category?.takeIf { records.category(it)?.hidden == true }
                    sql.execute(OPEN_MOVES_TABLE)
                    sql.execute("INSERT INTO $OPEN_MOVES (position, previousHidden) VALUES (?, ?)", listOf(move.position, previous))
                }
            }
            if (!entering) return null
            // Also when another device brings the book back: it may have been read here meanwhile.
            if (settled()) {
                resume(id, localId, null, at)
            } else if (sql.query("SELECT 1 FROM reading_history WHERE novelId = ? LIMIT 1", listOf(localId)) { it }.isNotEmpty()) {
                later(RESUME, localId)
            }
            records.resume(id)?.let { show(it) }
            return Entered(id, localId, returning = returning)
        }

        private fun markRemovedNovel(localId: Long, syncId: String) {
            if (!hasRemovedNovelsTable(sql)) return
            sql.execute("INSERT OR REPLACE INTO $REMOVED_NOVELS (novelId, syncId) VALUES (?, ?)", listOf(localId, syncId))
        }

        private fun isReturningNovel(localId: Long, syncId: String): Boolean {
            if (!hasRemovedNovelsTable(sql)) return false
            return sql.query(
                "SELECT 1 FROM $REMOVED_NOVELS WHERE novelId = ? AND syncId = ? LIMIT 1",
                listOf(localId, syncId),
            ) { it }.isNotEmpty()
        }

        private fun clearRemovedNovel(localId: Long) {
            if (!hasRemovedNovelsTable(sql)) return
            sql.execute("DELETE FROM $REMOVED_NOVELS WHERE novelId = ?", listOf(localId))
        }

        /**
         * Processes one bounded chunk of a durably captured [MarkAction] from `sync_mark_actions`.
         *
         * Preserves the action's exact timestamp ([MarkAction.at]), read flag and [MarkAction.epoch] across chunk commits, overlapping actions,
         * and process restarts. Excludes private (Incognito) marks, preserves `firstReadAt` on both
         * unread and read paths, leaves chapters with a separate `PROGRESS` note to keep that note's
         * own timestamp, and bounds expensive peeled single-row writes to [maxSingles] per transaction.
         */
        suspend fun takeMarkActionChunk(
            action: MarkAction,
            maxSingles: Int,
            pendingProgressChapters: Set<Long>,
        ): MarkActionStep {
            val rawChapters = sql.query(
                "SELECT chapterId, changed FROM $MARK_ACTION_CHAPTERS WHERE actionId = ? ORDER BY chapterId LIMIT ?",
                listOf(action.id, ChapterMarks.MAX_CHAPTERS.toLong()),
            ) { it.long(0)!! to (it.long(1) != 0L) }
            if (rawChapters.isEmpty()) {
                sql.execute("DELETE FROM $MARK_ACTIONS WHERE id = ?", listOf(action.id))
                return MarkActionStep(cost = 0, finished = true, handledChapterIds = emptyList())
            }

            val novel = novelRow("n.id = ?", action.novelLocalId)?.takeIf { it.inLibrary && it.synced }
            if (novel == null) {
                // Discard the whole action, including notes hidden by later pages of it.
                val members = "(SELECT chapterId FROM $MARK_ACTION_CHAPTERS WHERE actionId = ?)"
                sql.execute(
                    "DELETE FROM sync_changes WHERE kind = '$CHAPTER' AND field = '$READ' AND id <= ? AND localId IN $members",
                    listOf(action.changeEndId, action.id),
                )
                sql.execute(
                    "DELETE FROM $READ_REQUESTS WHERE onlyHere = 0 AND read = ? AND chapterId IN $members",
                    listOf(if (action.read) 1L else 0L, action.id),
                )
                sql.execute("DELETE FROM $MARK_ACTION_CHAPTERS WHERE actionId = ?", listOf(action.id))
                sql.execute("DELETE FROM $MARK_ACTIONS WHERE id = ?", listOf(action.id))
                return MarkActionStep(cost = 1, finished = true, handledChapterIds = rawChapters.map { it.first })
            }
            val novelId = novel.novelId
            val rowsByLocalId = HashMap<Long, ChapterRow>(rawChapters.size)
            for (chunk in rawChapters.map { it.first }.chunked(MAX_ARGUMENTS)) {
                sql.query(
                    "SELECT $CHAPTER_COLUMNS FROM chapters c WHERE c.id IN (${chunk.joinToString { "?" }}) AND c.novelId = ?",
                    chunk + action.novelLocalId,
                ) { row ->
                    val chapter = chapterRow(row)
                    rowsByLocalId[chapter.localId] = chapter
                }
            }

            val onlyHere = loadOnlyHereIds()
            val skippedIds = ArrayList<Long>()
            val activeItems = ArrayList<Pair<Pair<Long, Boolean>, ChapterRow>>(rawChapters.size)
            for (pair in rawChapters) {
                val (chId, _) = pair
                val row = rowsByLocalId[chId]
                if (row == null || syncedChapterUrl(row.url) == null || chId in onlyHere) {
                    skippedIds += chId
                    continue
                }
                val reason = blocked(row)
                if (reason != null) {
                    if (reason == Reason.VERIFY) holdChange(novelId, row.copy(read = action.read), setOf(READ),
                        action.at, true, if (!pair.second) action.epoch ?: "" else null)
                    skippedIds += chId
                    continue
                }
                activeItems += pair to row
            }

            val chapterSyncIds = activeItems.map { (_, row) -> SyncIds.chapterId(novelId, row.url) }
            val storedById = records.chapterStatesByIds(chapterSyncIds)
            val waitingMarks = waitingChapterMarks(novelId)
            val waitingSingleIds = loadWaitingSingleChapterIds()
            val refusedSingleIds = loadRefusedSingleChapterIds()
            val incogProgress = loadIncognitoProgressIds()

            val read = action.read
            val batchAt = action.at
            val actionEpoch = action.epoch ?: ""
            val candidates = ArrayList<BatchFirstReadCandidate<MarkActionChapterItem>>(activeItems.size)
            val actionSingles = ArrayList<MarkActionChapterItem>()

            for (index in activeItems.indices) {
                val (pair, row) = activeItems[index]
                val (localId, changed) = pair
                val id = chapterSyncIds[index]
                val record = storedById[id]?.takeIf { accepts(it, row.novelLocalId) }
                val item = MarkActionChapterItem(localId, changed, row, record)

                val singleWaiting: List<QueuedEdit>
                val refused: List<QueuedEdit>
                if (id in waitingSingleIds || id in refusedSingleIds) {
                    val book = exchange.book(row.novelLocalId)
                    val partitioned = sync.queuedFor(RecordRef(RecordKind.CHAPTER_STATE, id), 0)
                        .filterNot { book?.detached(row.url, it.hlc) == true }
                        .partition { it.rejection != null }
                    refused = partitioned.first
                    singleWaiting = partitioned.second
                } else {
                    singleWaiting = emptyList()
                    refused = emptyList()
                }
                val listMatches = waitingMarks.mapNotNull { (entry, byUrl) ->
                    val mark = byUrl[row.url] ?: return@mapNotNull null
                    val edit = entry.edit as SyncEdit.PutChapterMarks
                    entry.position to edit.asSingle(mark)
                }
                val waiting = if (listMatches.isEmpty()) {
                    singleWaiting.mapNotNull { it.edit as? SyncEdit.PutChapterState }
                } else {
                    (singleWaiting.mapNotNull { e -> (e.edit as? SyncEdit.PutChapterState)?.let { e.position to it } } + listMatches)
                        .sortedBy { it.first }
                        .map { it.second }
                }
                var earliest = record?.firstReadAt
                var fraction = record?.progress?.fraction
                for (edit in waiting) {
                    earliest = earliest(earliest, edit.firstReadAt)
                    edit.progress?.let { fraction = it.fraction }
                }
                val shareable = row.progress?.takeIf { localId !in incogProgress }
                // A chapter with its own PROGRESS note keeps that note's timestamp instead of peeling off here.
                // Before the first full pull a place that sync has otherwise was not taken from it, so it was made here.
                val hasProgressGap = localId !in pendingProgressChapters && shareable != null && shareable > 0 &&
                    (fraction == null || fraction.asProgress() != shareable && !settled())
                val hasRefusedProgress = refused.any { (it.edit as? SyncEdit.PutChapterState)?.progress != null }
                if (hasProgressGap || hasRefusedProgress || besideAnother(row, record, singleWaiting, waitingMarks)) {
                    actionSingles += item
                    continue
                }
                val shown = row.firstReadAt?.let { if (earliest == null) firstRead(it, changed = true, batchAt) else it }
                val validShown = shown?.takeIf { it >= EARLIEST_FIRST_READ }
                if (!read) {
                    // Preserve an unsent firstReadAt even when the chapter is marked unread before collection.
                    if (validShown != null && (earliest == null || validShown < earliest)) {
                        actionSingles += item
                        continue
                    }
                    candidates += BatchFirstReadCandidate(
                        payload = item,
                        earliest = earliest,
                        shown = null,
                        desired = earliest,
                        needsFirstRead = null,
                        refusedPositions = refused.map { it.position },
                    )
                } else {
                    val desired = earliest(earliest, validShown)
                    val needsFirstRead = validShown?.takeIf { earliest == null || it < earliest }
                    candidates += BatchFirstReadCandidate(
                        payload = item,
                        earliest = earliest,
                        shown = shown,
                        desired = desired,
                        needsFirstRead = needsFirstRead,
                        refusedPositions = refused.map { it.position },
                    )
                }
            }

            val batchFirstReadAt = if (!read) null else chooseBatchFirstReadAt(candidates)
            val batchable = ArrayList<BatchFirstReadCandidate<MarkActionChapterItem>>(candidates.size)
            for (candidate in candidates) {
                if (read && earliest(candidate.earliest, batchFirstReadAt) != candidate.desired) {
                    actionSingles += candidate.payload
                } else {
                    batchable += candidate
                }
            }

            val handledIds = ArrayList<Long>(rawChapters.size)
            handledIds += skippedIds
            val clearRequestIds = ArrayList<Long>(rawChapters.size)
            var cost = 0

            if (batchable.size >= ChapterMarks.MIN_LIST_SIZE) {
                val allRefused = ArrayList<Long>()
                val unchangedUrls = HashSet<String>()
                for (candidate in batchable) {
                    val item = candidate.payload
                    val row = item.row
                    allRefused += candidate.refusedPositions
                    val targetFirstRead = when {
                        candidate.earliest != null && (row.firstReadAt == null || row.firstReadAt > candidate.earliest) -> candidate.earliest
                        read && candidate.shown != null -> candidate.shown
                        else -> row.firstReadAt
                    }
                    if (targetFirstRead != row.firstReadAt) {
                        sql.execute("UPDATE chapters SET firstReadAt = ? WHERE id = ?", listOf(targetFirstRead, row.localId))
                    }
                    if (!item.changed && candidate.needsFirstRead == null) {
                        unchangedUrls += row.url
                    }
                    clearRequestIds += row.localId
                    handledIds += item.chapterId
                }
                if (allRefused.isNotEmpty()) {
                    sync.dequeue(allRefused)
                    refusedSingleChapterIds = null
                }
                val queued = sync.queueChapterMarks(
                    novelId = novelId,
                    read = read,
                    cause = ReadCause.BULK,
                    chapters = batchable.map { c ->
                        ChapterMark(c.payload.row.url, c.payload.row.label.title, c.payload.row.label.number)
                    },
                    firstReadAt = batchFirstReadAt,
                    wallNow = batchAt,
                    monotonicNow = clock.monotonicAt(batchAt),
                    generation = clock.generation(),
                    anchor = anchor(),
                    requestEpoch = if (unchangedUrls.isNotEmpty()) actionEpoch else null,
                    unchangedChapterUrls = unchangedUrls,
                    requestStamp = batchable.firstOrNull { it.payload.row.url in unchangedUrls }?.let {
                        requestStamp(it.payload.chapterId, batchAt)
                    },
                )
                marksCache.remove(novelId)
                if (queued.any { it.edit is SyncEdit.PutChapterState }) waitingSingleChapterIds = null
                cost += maxOf(queued.size.coerceAtLeast(1), (batchable.size + 9) / 10)
                // If any peeled singles remain, emit up to remaining budget in this tx (rest continue in next tx).
                val singleRoom = (maxSingles - cost).coerceAtLeast(0)
                val singlesToProcess = if (singleRoom >= actionSingles.size) actionSingles else actionSingles.subList(0, singleRoom)
                for (item in singlesToProcess) {
                    emitActionSingle(novelId, action, item, actionEpoch, pendingProgressChapters)
                    clearRequestIds += item.chapterId
                    handledIds += item.chapterId
                    cost++
                }
            } else {
                // Fewer than 10 batchable chapters (e.g., tail of split action, overlapping shrink, or
                // all-singles firstReadAt preservation): emit strictly within maxSingles budget per tx!
                val allSingles = ArrayList<MarkActionChapterItem>(batchable.size + actionSingles.size)
                for (c in batchable) allSingles += c.payload
                allSingles += actionSingles
                allSingles.sortBy { it.chapterId }
                val takeCount = minOf(allSingles.size, maxSingles)
                for (i in 0 until takeCount) {
                    val item = allSingles[i]
                    emitActionSingle(novelId, action, item, actionEpoch, pendingProgressChapters)
                    clearRequestIds += item.chapterId
                    handledIds += item.chapterId
                    cost++
                }
            }

            if (clearRequestIds.isNotEmpty()) {
                for (chunk in clearRequestIds.chunked(MAX_ARGUMENTS)) {
                    sql.execute(
                        "DELETE FROM $READ_REQUESTS WHERE onlyHere = 0 AND read = ? AND chapterId IN " +
                            "(SELECT chapterId FROM $MARK_ACTION_CHAPTERS WHERE actionId = ? " +
                            "AND chapterId IN (${chunk.joinToString { "?" }}))",
                        listOf(if (action.read) 1L else 0L, action.id) + chunk,
                    )
                }
            }
            if (handledIds.isNotEmpty()) {
                for (chunk in handledIds.chunked(MAX_ARGUMENTS)) {
                    sql.execute(
                        "DELETE FROM $MARK_ACTION_CHAPTERS WHERE actionId = ? AND chapterId IN (${chunk.joinToString { "?" }})",
                        listOf(action.id) + chunk,
                    )
                    if (action.changeEndId > 0L) {
                        sql.execute(
                            "DELETE FROM sync_changes WHERE kind = '$CHAPTER' AND field = '$READ' AND id <= ? " +
                                "AND localId IN (${chunk.joinToString { "?" }})",
                            listOf(action.changeEndId) + chunk,
                        )
                    }
                }
            }
            val remaining = sql.query(
                "SELECT 1 FROM $MARK_ACTION_CHAPTERS WHERE actionId = ? LIMIT 1",
                listOf(action.id),
            ) { it }.isNotEmpty()
            if (!remaining) {
                sql.execute("DELETE FROM $MARK_ACTIONS WHERE id = ?", listOf(action.id))
            }
            return MarkActionStep(cost = cost.coerceAtLeast(1), finished = !remaining, handledChapterIds = handledIds)
        }

        private suspend fun emitActionSingle(
            novelId: String,
            action: MarkAction,
            item: MarkActionChapterItem,
            actionEpoch: String,
            pendingProgressChapters: Set<Long>,
        ) {
            val row = if (item.row.read == action.read) item.row else item.row.copy(read = action.read)
            chapterChanged(
                novelId = novelId,
                stored = row,
                noted = if (item.changed) setOf(READ) else emptySet(),
                changedAt = action.at,
                forceRequestedRead = true,
                preloadedRecord = item.storedRecord,
                hasPreloadedRecord = true,
                requestEpoch = if (!item.changed) actionEpoch else null,
                suppressProgressGap = item.chapterId in pendingProgressChapters,
                bulkClearRequests = true,
            )
        }

        /**
         * Weighs at most [limit] chapters of [novel], by row, from the one after [after].
         * When sync holds no chapter of the novel, only those with something to say are read.
         */
        suspend fun chaptersOf(novel: Entered, at: Long, after: Long, limit: Int): Weighed {
            if (novel.returning) {
                val pageLimit = limit.coerceAtLeast(1)
                val cleared = HashSet<Long>()
                val chapters = sql.query(
                    "SELECT $CHAPTER_COLUMNS, p.fraction FROM chapters c LEFT JOIN sync_removed_places p " +
                        "ON p.novelId = c.novelId AND p.chapterUrl = c.url " +
                        "WHERE c.novelId = ? AND c.id > ? AND (c.read = 1 OR c.firstReadAt IS NOT NULL " +
                        "OR c.readProgress > 0 OR EXISTS (SELECT 1 FROM sync_chapter_states WHERE novelId = ?) " +
                        "OR EXISTS (SELECT 1 FROM $READ_REQUESTS WHERE chapterId = c.id AND onlyHere = 0 AND read = 0)) " +
                        "ORDER BY c.id LIMIT ?",
                    listOf(novel.localId, after, novel.novelId, pageLimit.toLong()),
                ) { row ->
                    val chapter = chapterRow(row)
                    if (chapter.hasPlace(row.double(9))) cleared += chapter.localId
                    chapter
                }
                // A pending place protects just the place. A hand mark protects
                // just the mark. A chapter moving to a new address weighs itself.
                val returning = chapters.filter { NEW !in chapterNotes[it.localId]?.fields.orEmpty() }
                val allIds = returning.mapNotNull { row ->
                    syncedChapterUrl(row.url)?.let { SyncIds.chapterId(novel.novelId, it) }
                }
                val storedById = records.chapterStatesByIds(allIds)
                for (chapter in returning) {
                    val url = syncedChapterUrl(chapter.url) ?: continue
                    val chapterId = SyncIds.chapterId(novel.novelId, url)
                    if (blocked(chapter) != null) continue
                    val held = storedById[chapterId]
                    if (held != null && !accepts(held, chapter.novelLocalId)) continue
                    val stored = held?.takeUnless { isOfAnother(chapter, it.chapterTitle, it.hlc) }
                    // A missing record normally imports local reading. A restore
                    // that explicitly took back this same place must not re-send it.
                    val importLocal = stored == null
                    val reset = importLocal && chapter.localId in cleared
                    if (importLocal && chapter.localId !in noted) {
                        // An explicit unread can be the only thing to import. Keep the
                        // request's time and let an account reset retire that repeat.
                        val tap = askedAt(chapter)
                        val unread = !chapter.read && tap != null
                        chapterChanged(
                            novel.novelId, chapter, emptySet(), tap ?: at, forceRequestedRead = unread,
                            requestEpoch = if (unread) sync.state()?.currentEpoch() ?: "" else null,
                            preloadedRecord = held, hasPreloadedRecord = true, suppressProgressGap = reset,
                        )
                    }
                    if (importLocal && !reset) continue
                    val fields = chapterNotes[chapter.localId]?.fields.orEmpty()
                    val waitingRead = chapter.localId in actionChapters || READ in fields || ASKED in fields
                    val record = stored ?: SyncRecord.ChapterState(
                        chapterId = chapterId, novelId = novel.novelId, chapterUrl = url,
                        read = false, firstReadAt = null, progress = ChapterProgress(0.0),
                        seq = 0, hlc = Hlc(0, 0, ""),
                    )
                    show(
                        record, progressOnly = waitingRead || reset, removing = stored == null,
                        respectUncollectedNotes = true, returningRow = chapter,
                    )
                }
                val last = if (chapters.size < pageLimit) null else chapters.lastOrNull()?.localId ?: after
                if (last == null) clearRemovedNovel(novel.localId)
                return Weighed(chapters.size, last)
            }
            val useLists = sync.state()?.features?.chapterMarks == true
            val fetchLimit = if (useLists) ChapterMarks.MAX_CHAPTERS else limit.coerceAtLeast(1)
            val chapters = sql.query(
                "SELECT $CHAPTER_COLUMNS FROM chapters c WHERE c.novelId = ? AND c.id > ? AND (c.read = 1 OR c.firstReadAt IS NOT NULL " +
                    "OR c.readProgress > 0 OR EXISTS (SELECT 1 FROM sync_chapter_states WHERE novelId = ?)) ORDER BY c.id LIMIT ?",
                listOf(novel.localId, after, novel.novelId, fetchLimit.toLong()), ::chapterRow,
            )
            if (!useLists) {
                // A chapter with its own note has its turn, at the time of its own change.
                for (chapter in chapters) if (chapter.localId !in noted) chapterChanged(novel.novelId, chapter, emptySet(), at)
                return Weighed(chapters.size, if (chapters.size < fetchLimit) null else chapters.lastOrNull()?.localId ?: after)
            }
            // With chapterMarks enabled, batch eligible newly-read chapters into a single whole-list entry,
            // while bounding peeled singles to at most `limit` per transaction in strict `c.id` order.
            val unnoted = chapters.filter { it.localId !in noted && blocked(it) == null && !sources.isDoubted(it.localId) }
            val onlyHere = loadOnlyHereIds()
            val incogProgress = loadIncognitoProgressIds()
            val waitingSingleIds = loadWaitingSingleChapterIds()
            val refusedSingleIds = loadRefusedSingleChapterIds()
            val waitingMarks = waitingChapterMarks(novel.novelId)

            val allIds = unnoted.mapNotNull { row ->
                syncedChapterUrl(row.url)?.let { SyncIds.chapterId(novel.novelId, row.url) }
            }
            val storedById = records.chapterStatesByIds(allIds)

            val candidates = ArrayList<BatchFirstReadCandidate<ChapterRow>>(unnoted.size)
            val singleIds = HashSet<Long>()
            for (row in unnoted) {
                if (!row.read || syncedChapterUrl(row.url) == null || row.localId in onlyHere) {
                    singleIds += row.localId
                    continue
                }
                val id = SyncIds.chapterId(novel.novelId, row.url)
                val record = storedById[id]
                if (record != null && !accepts(record, row.novelLocalId) ||
                    // Marked unread under an old number: whether it is finished is weighed for this chapter alone.
                    record == null && saidByNumbers(novel.novelId, row.novelLocalId)[row.url]?.read == false
                ) {
                    singleIds += row.localId
                    continue
                }
                val singleWaiting: List<QueuedEdit>
                val refused: List<QueuedEdit>
                if (id in waitingSingleIds || id in refusedSingleIds) {
                    val book = exchange.book(row.novelLocalId)
                    val partitioned = sync.queuedFor(RecordRef(RecordKind.CHAPTER_STATE, id), 0)
                        .filterNot { book?.detached(row.url, it.hlc) == true }
                        .partition { it.rejection != null }
                    refused = partitioned.first
                    singleWaiting = partitioned.second
                } else {
                    singleWaiting = emptyList()
                    refused = emptyList()
                }
                if (besideAnother(row, record, singleWaiting, waitingMarks)) {
                    singleIds += row.localId
                    continue
                }
                val listMatches = waitingMarks.mapNotNull { (entry, byUrl) ->
                    val mark = byUrl[row.url] ?: return@mapNotNull null
                    val edit = entry.edit as SyncEdit.PutChapterMarks
                    entry.position to edit.asSingle(mark)
                }
                val waiting = if (listMatches.isEmpty()) {
                    singleWaiting.mapNotNull { it.edit as? SyncEdit.PutChapterState }
                } else {
                    (singleWaiting.mapNotNull { e -> (e.edit as? SyncEdit.PutChapterState)?.let { e.position to it } } + listMatches)
                        .sortedBy { it.first }
                        .map { it.second }
                }
                var readKnown = record?.read ?: false
                var earliest = record?.firstReadAt
                var fraction = record?.progress?.fraction
                var label = Label(record?.chapterTitle, record?.chapterNumber)
                for (edit in waiting) {
                    edit.read?.let { readKnown = it.read }
                    earliest = earliest(earliest, edit.firstReadAt)
                    edit.progress?.let { fraction = it.fraction }
                    Label(edit.chapterTitle, edit.chapterNumber).takeUnless { it.isEmpty }?.let { label = it }
                }
                val shareable = row.progress?.takeIf { row.localId !in incogProgress }
                // A list says nothing of places: another one than sync has goes with its chapter.
                val hasProgressWork = (shareable != null && shareable > 0 && fraction?.asProgress() != shareable) ||
                    (fraction != null && (row.progress == null || row.progress == 0.0) && (fraction.asProgress() != row.progress || row.oldPlace))
                val relabelWork = !row.label.isEmpty && (record != null || waiting.isNotEmpty()) && label.isEmpty
                if (readKnown || hasProgressWork || relabelWork || refused.isNotEmpty()) {
                    singleIds += row.localId
                    continue
                }
                val shown = row.firstReadAt?.let { if (earliest == null) firstRead(it, changed = false, at) else it }
                val validShown = shown?.takeIf { it >= EARLIEST_FIRST_READ }
                val desired = earliest(earliest, validShown)
                val needsFirstRead = validShown?.takeIf { earliest == null || it < earliest }
                candidates += BatchFirstReadCandidate(
                    payload = row,
                    earliest = earliest,
                    shown = shown,
                    desired = desired,
                    needsFirstRead = needsFirstRead,
                    refusedPositions = emptyList(),
                )
            }
            val batchFirstReadAt = chooseBatchFirstReadAt(candidates)
            // A list has one time: that of most of its marks.
            val markedAt = candidates.associate { candidate ->
                val row = candidate.payload
                row.localId to markedAt(row, told(novel.novelId, row, storedById[SyncIds.chapterId(novel.novelId, row.url)]))
            }
            val batchMarkedAt = markedAt.values.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            val batchStamp = stampOfDone(batchMarkedAt)?.let { stamp ->
                if (batchFirstReadAt != null && stamp.wallMillis < batchFirstReadAt) Hlc(batchFirstReadAt, 0, stamp.deviceId) else stamp
            }
            val batchableIds = HashSet<Long>(candidates.size)
            for (candidate in candidates) {
                if (earliest(candidate.earliest, batchFirstReadAt) != candidate.desired || markedAt[candidate.payload.localId] != batchMarkedAt ||
                    batchFirstReadAt != null && (batchMarkedAt == null || batchFirstReadAt > latestOpening())
                ) {
                    singleIds += candidate.payload.localId
                } else {
                    batchableIds += candidate.payload.localId
                }
            }
            // If fewer than 10 batchable, every candidate is a single.
            if (batchableIds.size < ChapterMarks.MIN_LIST_SIZE) {
                singleIds += batchableIds
                batchableIds.clear()
            }
            // Bound single-row work in strict c.id order to at most `limit` singles per transaction.
            val singleCap = limit.coerceAtLeast(1)
            val batchable = ArrayList<ChapterRow>(batchableIds.size)
            val singles = ArrayList<ChapterRow>()
            var cutId: Long? = null
            for (row in unnoted) {
                if (row.localId in batchableIds) {
                    batchable += row
                } else if (row.localId in singleIds) {
                    singles += row
                    if (singles.size >= singleCap) {
                        cutId = row.localId
                        break
                    }
                }
            }
            // If cutting early reduced batchable below 10, route them as singles within the same cut.
            var cost = 0
            if (batchable.size >= ChapterMarks.MIN_LIST_SIZE) {
                val queued = sync.queueChapterMarks(
                    novelId = novel.novelId,
                    read = true,
                    cause = ReadCause.BULK,
                    chapters = batchable.map { ChapterMark(it.url, it.label.title, it.label.number) },
                    firstReadAt = batchFirstReadAt,
                    wallNow = at,
                    monotonicNow = clock.monotonicAt(at),
                    generation = clock.generation(),
                    anchor = anchor(),
                )
                for (entry in queued) sync.replace(entry.copy(hlc = checkNotNull(batchStamp)))
                marksCache.remove(novel.novelId)
                if (queued.any { it.edit is SyncEdit.PutChapterState }) waitingSingleChapterIds = null
                cost += maxOf(queued.size.coerceAtLeast(1), (batchable.size + 9) / 10)
            } else {
                singles += batchable
            }
            for (chapter in singles) {
                val rec = syncedChapterUrl(chapter.url)?.let { storedById[SyncIds.chapterId(novel.novelId, chapter.url)] }
                chapterChanged(novel.novelId, chapter, emptySet(), at, preloadedRecord = rec, hasPreloadedRecord = true)
                cost++
            }
            val nextAfter = when {
                cutId != null && cutId < (chapters.lastOrNull()?.localId ?: Long.MIN_VALUE) -> cutId
                chapters.size < fetchLimit -> null
                else -> chapters.lastOrNull()?.localId ?: after
            }
            return Weighed(if (chapters.isEmpty()) 0 else cost.coerceAtLeast(1), nextAfter)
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

        private suspend fun chapterChanged(
            localId: Long,
            fields: Set<String>,
            at: Long,
            forceRequestedRead: Boolean = false,
            deferReadToPendingAction: Boolean = false,
        ) {
            val found = sql.query(
                "SELECT $CHAPTER_COLUMNS, n.sourceId, n.url FROM chapters c JOIN novels n ON n.id = c.novelId " +
                    "WHERE c.id = ? AND n.favorite = 1 AND ${synced("n.")}",
                listOf(localId),
            ) { row ->
                chapterRow(row) to SyncLimits.url(row.text(10))?.let { url -> wireSource(row.long(9)!!, url)?.let { SyncIds.novelId(it, url) } }
            }.firstOrNull() ?: return movedBeforeLeaving(localId)
            chapterChanged(
                found.second ?: return, found.first, fields, at,
                forceRequestedRead = forceRequestedRead,
                deferReadToPendingAction = deferReadToPendingAction,
            )
        }

        /**
         * [fields] names nothing that changed for a chapter that only came into sync, with
         * its novel or as a new row: one nobody has read here takes what sync knows.
         */
        private suspend fun chapterChanged(
            novelId: String,
            stored: ChapterRow,
            noted: Set<String>,
            changedAt: Long,
            forceRequestedRead: Boolean = false,
            deferReadToPendingAction: Boolean = false,
            preloadedRecord: SyncRecord.ChapterState? = null,
            hasPreloadedRecord: Boolean = false,
            requestEpoch: String? = null,
            suppressProgressGap: Boolean = false,
            bulkClearRequests: Boolean = false,
        ) {
            if (syncedChapterUrl(stored.url) == null || sources.isDoubted(stored.localId)) return
            val reason = blocked(stored)
            if (reason != null) {
                if (reason == Reason.VERIFY) holdChange(novelId, stored, noted, changedAt, forceRequestedRead, requestEpoch)
                return
            }
            var row = stored
            var fields = noted
            var forcedRead = forceRequestedRead
            val id = SyncIds.chapterId(novelId, row.url)
            val offered = if (hasPreloadedRecord) preloadedRecord else records.chapterState(id)
            val held = offered?.takeIf { accepts(it, row.novelLocalId) }
            if (offered != null && held == null && !forcedRead && fields.none { it == READ || it == PROGRESS || it == ASKED }) {
                if (NEW in fields) reconcileStoredResume(novelId, id, row)
                return
            }
            // The record of another edition's chapter says nothing about this one. What goes out then says all
            // there is to say, so that no mark or place of that chapter stays under the title of this one.
            val ofAnother = isOfAnother(row, held?.chapterTitle, held?.hlc)
            val record = held?.takeUnless { ofAnother }
            var read = record?.read ?: false
            var firstReadAt = record?.firstReadAt
            var fraction = record?.progress?.fraction
            var label = Label(record?.chapterTitle, record?.chapterNumber)
            val (waiting, refused, besideAnother) = chapterEdits(
                novelId, id, row.url, weighing = true,
                keepRequestFor = row.read.takeUnless { forcedRead || READ in fields || ASKED in fields }, row = row,
            )
            // So does what moved here from another position of the file.
            val whole = ofAnother || besideAnother != null || (NEW in fields && chapterNotes[row.localId]?.moved?.isNotEmpty() == true &&
                sources.has(row.novelLocalId, row.localId))
            // And it replaces all that is there of the other chapter, also what was read later.
            val at = if (ofAnother || besideAnother != null) maxOf(changedAt, clock.wallMillis()) else changedAt
            // That a chapter came to this address is nothing the reader did. What it says here counts from when they
            // last did something to it, or as late as it takes to replace another chapter.
            val ofSource = sources.has(row.novelLocalId, row.localId)
            val came = NEW in fields && ofSource && (ofAnother || chapterNotes[row.localId]?.moved?.isNotEmpty() == true)
            val before = sources.decision(row.novelLocalId, row.localId)
            val note = chapterNotes[row.localId]
            // A mark that waits to be collected as part of a longer list left no note of its own here.
            val markedAt = if (came) maxOf(note?.markedAt ?: 0L, askedAt(row) ?: 0L).takeIf { it > 0 } else changedAt.takeIf { forcedRead || READ in fields || ASKED in fields }
            val placedAt = if (came) note?.placedAt else changedAt.takeIf { PROGRESS in fields }
            var decision = before
            if (ofSource && (before != null || came) && (markedAt != null || placedAt != null)) {
                val acted = SourceChapters.Decision(markedAt?.let { stampOf(it) }, placedAt?.let { stampOf(it) }, before?.url ?: row.url)
                sources.decided(row.novelLocalId, row.localId, acted)
                decision = before?.with(acted) ?: acted
            }
            // It came here before the chapters were weighed for the first time: what nobody did since has its own time.
            val unweighed = came && !settled()
            val earlier = if (unweighed) told(novelId, row, record) else null
            if (unweighed && placedAt == null && (row.progress ?: 0.0) > 0.0 && !isIncognitoProgress(row.localId)) {
                val place = SourceChapters.Decision(null, stampOfDone(placedAt(row, earlier)), row.url)
                if ((place.place?.wallMillis ?: 0L) > UNDATED) sources.decided(row.novelLocalId, row.localId, place)
                decision = decision?.with(place) ?: place
            }
            val marked = if (unweighed) {
                val done = markedAt(row, earlier)
                Hlc.newest(decision?.mark, if (done != null || row.read) stampOfDone(done) else null)
            } else decision?.mark ?: row.firstReadAt?.takeIf { came && row.read }?.let { stampOf(it) }
            // The same chapter may have been marked here by a device that has had this edition for longer.
            var differs = came && record != null && record.read != row.read && !isOnlyHere(row.localId)
            if (differs && record != null && sources.markOf(record)?.let { at -> marked?.let { at > it } ?: !row.read } == true) {
                row = takeDecision(row, record, undecided = marked == null)
                differs = false
            }
            val replaces = Hlc.newest(held?.hlc?.takeIf { ofAnother || differs && record != null && sources.markOf(record) == null }, besideAnother)
            val ownPlace = unweighed && replaces == null
            val asOf = if (!came) null else Hlc.newest(marked ?: decision?.place, replaces)?.let { newest -> sync.state()?.let { newest.after(it.deviceId) } }
            val said = SourceChapters.Decision(marked, decision?.place, row.url)
            val replacing = ofAnother || besideAnother != null
            // Nothing of it changed now: it only comes into sync, and what it says is from before.
            val entering = !whole && !forcedRead && fields.all { it == BACKFILL }
            // Something of it changed. What no note names was so before, and keeps its own time all the same.
            val ordinary = !whole && !entering && (NEW !in fields || !settled())
            // A place the service refused goes again with this change.
            val placeBefore = ordinary && PROGRESS !in fields && refused.none { it.progress != null }
            val told = if (entering || ordinary && !settled()) told(novelId, row, record) else null
            val doneMark = if (entering || ordinary) markedAt(row, told) else null
            val donePlace = if (entering) placedAt(row, told) else null
            val untouched = entering || ordinary && !forcedRead && fields.none { it == NEW || it == READ || it == ASKED }
            if (untouched && !row.read && row.firstReadAt != null && record?.read == true && doneMark == null && waiting.none { it.read != null } &&
                !isOnlyHere(row.localId)
            ) {
                // Unread here since nobody knows when: what the account says stands.
                sql.execute("UPDATE chapters SET read = 1 WHERE id = ?", listOf(row.localId))
                wroteRead(row.localId)
                row = row.copy(read = true)
            }
            suspend fun say(edit: SyncEdit.PutChapterState) {
                if (asOf != null) queueAsOf(edit, asOf, decision?.place, ownPlace)
                else if (entering) queueAsDone(edit, row, doneMark, donePlace, at)
                else if (placeBefore && edit.progress != null) {
                    queueAsDone(edit, row, null, placedAt(row, told), at)
                    if (LABEL in fields) queue(edit.copy(progress = null), at)
                } else queue(edit, at)
            }
            for (edit in waiting) {
                edit.read?.let { read = it.read }
                firstReadAt = earliest(firstReadAt, edit.firstReadAt)
                edit.progress?.let { fraction = it.fraction }
                Label(edit.chapterTitle, edit.chapterNumber).takeUnless { it.isEmpty }?.let { label = it }
            }
            // A chapter that comes in with its book, and of which the account has the place under an old number, from after the
            // reader was last here: that is no gap. It is weighed by its own time after this, and what is said now would be later.
            val byNumber = if (fields.isNotEmpty() || record != null) null else saidByNumbers(novelId, row.novelLocalId)[row.url]
            // In a book that was taken out and comes back, only a move since then is later: each one is noted.
            val here = if (byNumber != null && isReturningNovel(row.novelLocalId, novelId)) movedOutside(row.localId) else donePlace
            val numbered = byNumber?.takeIf { waiting.isEmpty() && it.placedAt != null && it.placedAt >= (here ?: 0L) }
            // Nor is "finished" said over a later "unread" there.
            val takenBack = byNumber?.read == false && waiting.none { it.read != null } && askedAt(row) == null &&
                (if (entering) doneMark?.let { stampOf(it) } else before?.mark ?: row.firstReadAt?.let { stampOf(it) })?.let { byNumber.markedAt!! > it } != false
            if (row.read && (numbered?.read == true || takenBack)) {
                read = true
                firstReadAt = earliest(byNumber?.firstReadAt, row.firstReadAt)
            }
            // "Unread" from after it was finished there is said at the address it has now.
            if (entering && !row.read && byNumber?.read == true && doneMark?.let { stampOf(it) }?.let { it > byNumber.markedAt!! } == true) read = true
            if (deferReadToPendingAction) {
                // A later durable MarkAction owns this chapter's read/firstReadAt at its own timestamp:
                // emit only progress/label at this note's timestamp without touching read state.
                val normalizedFraction = fraction?.asProgress()
                val settled = settled()
                val shareable = row.progress?.takeIf { !isIncognitoProgress(row.localId) }
                val gap = shareable?.takeIf { it > 0 && fraction == null && PROGRESS !in fields && numbered == null }
                val further = NEW in fields && shareable != null && normalizedFraction != null && shareable > normalizedFraction
                val progress = shareable
                    ?.takeIf { it != normalizedFraction && (PROGRESS in fields || (settled && gap != null) || further) }
                    ?.let { ChapterProgress(it) }
                val known = record != null || waiting.isNotEmpty()
                val relabelled = !row.label.isEmpty && known && row.label != label && ((settled && label.isEmpty) || LABEL in fields)
                if (progress != null || relabelled) {
                    val edit = SyncEdit.PutChapterState(
                        id, novelId, row.url, progress = progress, chapterTitle = row.label.title, chapterNumber = row.label.number,
                    )
                    say(if (whole) edit.whole(if (isOnlyHere(row.localId)) row.copy(read = read) else row, shareable, said, replacing) else edit)
                }
                if (NEW in fields) reconcileStoredResume(novelId, id, row)
                return
            }
            if (isOnlyHere(row.localId)) {
                forcedRead = false
                if (row.read && PROGRESS in fields && (row.progress ?: 0.0) >= 1.0 && !isIncognitoProgress(row.localId)) {
                    // Read to its end once more, where everybody may know. That is its first read then.
                    row = row.copy(firstReadAt = forgetOnlyHere(row, at))
                    fields = fields + READ
                } else {
                    // Sync says the same by now, or it is not told: either way the row has nothing to say.
                    // Only end a legacy private mark when sync (or a queued read edit) actually knows a read value.
                    if (row.read == read && (record != null || waiting.any { it.read != null })) {
                        forgetOnlyHere(row, firstReadAt)
                    } else if (!row.read && row.firstReadAt != null && record == null && waiting.none { it.read != null }) {
                        // A legacy chapter read and unread privately has no public firstReadAt to keep;
                        // drop its private date while keeping onlyHere = 1 until sync confirms unread.
                        if (sql.query("SELECT 1 FROM $READ_REQUESTS WHERE chapterId = ? AND onlyHere = $ONLY_HERE_DATED", listOf(row.localId)) { it }.isNotEmpty()) {
                            sql.execute("UPDATE chapters SET firstReadAt = NULL WHERE id = ?", listOf(row.localId))
                            sql.execute("UPDATE $READ_REQUESTS SET onlyHere = 1 WHERE chapterId = ? AND onlyHere = $ONLY_HERE_DATED", listOf(row.localId))
                        }
                    }
                    row = row.copy(read = read, firstReadAt = firstReadAt)
                    fields = fields - READ
                }
            }
            val normalizedFraction = fraction?.asProgress()
            // What the user asked for before sync knew otherwise is a change of theirs too.
            val asked = ASKED in fields || (READ !in fields && record != null && read != row.read && opposes(row, record))
            // What the service refused is asked about again, as for a novel.
            val changed = forcedRead || READ in fields || asked || differs || (fields.any { it == PROGRESS || it == LABEL } &&
                refused.any { it.read != null || it.firstReadAt != null })
            // Progress made here, or that of a chapter sync has none for. A gap in what sync holds
            // is filled only once sync has pulled all the account has: the service may have one. Except by a chapter
            // that comes in: its place has its own time, so the service keeps the newer of the two.
            val settled = settled()
            // Progress made in incognito stays on the device.
            val shareable = row.progress?.takeIf { !isIncognitoProgress(row.localId) }
            val gap = shareable?.takeIf { !suppressProgressGap && it > 0 && fraction == null && PROGRESS !in fields && numbered == null }
            // A chapter that came to this address may have a place here, and another device one there: the
            // further one counts for both.
            val further = NEW in fields && shareable != null && normalizedFraction != null && shareable > normalizedFraction
            val backAtTitle = (entering || ordinary && NEW !in fields) && isBackAtTitle(row, told)
            val progress = shareable
                ?.takeIf { it != normalizedFraction && (PROGRESS in fields || gap != null && (settled || ordinary || unweighed) || further ||
                    (entering || ordinary && !settled && NEW !in fields) && (it > 0 || backAtTitle) && !suppressProgressGap && numbered == null) }
                ?.let { ChapterProgress(it) }
            // A new or entering chapter without progress here takes what sync has. One that came to this
            // address takes it when it is further.
            val enteringChapter = NEW in fields || fields.isEmpty()
            val wantsAdopt = normalizedFraction?.takeIf {
                enteringChapter && !suppressProgressGap && !differs && PROGRESS !in fields && !backAtTitle &&
                    (row.progress == null || row.progress == 0.0 || (NEW in fields && it > row.progress)) &&
                    (it != row.progress || row.oldPlace) && !isIncognitoProgress(row.localId) && !row.keepItemAndOffer(record)
            }
            val adoptedProgress = wantsAdopt?.takeUnless { deferIfChapterActive(row.localId, false) }
            // The label goes with whatever else there is to say. By itself it goes when the source
            // renames a chapter, and for a chapter sync knows without one, as an older version left it.
            val known = record != null || waiting.isNotEmpty()
            val unlabelled = !row.label.isEmpty && known && label.isEmpty
            val relabelled = !row.label.isEmpty && known && row.label != label && ((settled && label.isEmpty) || LABEL in fields)
            if (!settled && (gap != null && progress == null || unlabelled)) later(CHAPTER, row.localId)
            val edit = SyncEdit.PutChapterState(
                id, novelId, row.url, progress = progress, chapterTitle = row.label.title, chapterNumber = row.label.number,
            )
            // Marked unread here since sync was told that it is finished.
            val markedUnread = untouched && !row.read && read && doneMark != null && waiting.none { it.read != null }
            if (!changed && !row.read && row.firstReadAt == null && !markedUnread) {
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
                // A chapter marked unread says so at its new address too.
                val unread = whole && marked != null && record == null && waiting.isEmpty()
                if (progress != null || relabelled || unread) say(if (whole) edit.whole(row, wantsAdopt ?: shareable, said, replacing) else edit)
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
            // The row says what is sent, and adopts any earlier synced firstReadAt already held by sync.
            val targetFirstReadAt = if (earliest != null && (shown == null || shown > earliest)) earliest else shown
            if (targetFirstReadAt != row.firstReadAt) {
                sql.execute("UPDATE chapters SET firstReadAt = ? WHERE id = ?", listOf(targetFirstReadAt, row.localId))
            }
            // A round trip back to the old value still has a READ note. Finishing
            // an already-read chapter has only a public progress note.
            val finished = PROGRESS in fields && shareable == 1.0 && row.read
            val manualAt = if (!forcedRead && READ in fields) askedAt(row) else null
            val cause = when {
                forcedRead -> ReadCause.BULK
                READ in fields && (shownRead != read || manualAt != null) -> ReadCause.EXPLICIT
                finished -> ReadCause.AUTOMATIC
                shownRead != read -> if (changed) ReadCause.EXPLICIT else ReadCause.BULK
                else -> null
            }
            val finalEdit = edit.copy(
                read = cause?.let { ReadIntent(shownRead, it) },
                // The service keeps the earliest first read, and refuses one before the app existed. One from before this
                // change that is ahead of the clock is not known: brought down to a stamp it would be a date nobody read on.
                firstReadAt = shown?.takeIf {
                    val date = row.firstReadAt ?: it
                    it >= EARLIEST_FIRST_READ && (earliest == null || it < earliest) &&
                        (date <= latestOpening() || changed && row.read && abs(at - date) <= SAME_MOMENT)
                },
            ).let { if (whole && (cause != null || it.firstReadAt != null || progress != null || relabelled)) it.whole(row, wantsAdopt ?: shareable, said, replacing) else it }
            val oldMark = ordinary && cause == ReadCause.BULK && !forcedRead
            val oldPlace = placeBefore && progress != null
            if (oldMark || oldPlace) queueAsDone(
                finalEdit.copy(
                    read = finalEdit.read.takeIf { oldMark }, firstReadAt = finalEdit.firstReadAt.takeIf { oldMark },
                    progress = finalEdit.progress.takeIf { oldPlace },
                ),
                row, doneMark, if (oldPlace) placedAt(row, told) else null, at,
            )
            val now = finalEdit.copy(
                read = finalEdit.read.takeUnless { oldMark }, firstReadAt = finalEdit.firstReadAt.takeUnless { oldMark },
                progress = finalEdit.progress.takeUnless { oldPlace },
            )
            if (now.read != null || now.firstReadAt != null || now.progress != null || relabelled && (LABEL in fields || !oldMark && !oldPlace)) {
                // An older opposing record can promote a saved request long after
                // the tap, even alongside a newer progress or label note.
                val promotedAt = if (asked && !forcedRead && !finished && READ !in fields && cause != null) askedAt(row) else null
                val origin = if (promotedAt != null) sync.state()?.currentEpoch() ?: "" else requestEpoch
                val trackAsUnchanged = !whole && origin != null && now.read != null
                // An epoch change can drop an unchanged mark while a real place,
                // label or earlier date from the same chapter still has to go.
                // A second tap may leave only the first tap's READ note. Its
                // progress still belongs to the original note, not the later tap.
                val repeatedAt = manualAt?.takeIf { it > at }
                val mixed = (trackAsUnchanged && (now.firstReadAt != null || now.progress != null || relabelled)) ||
                    (!whole && repeatedAt != null && now.progress != null)
                if (mixed) say(now.copy(read = null))
                if (asOf != null && whole) queueAsOf(now, asOf, decision?.place, ownPlace)
                else if (entering && !trackAsUnchanged) queueAsDone(now, row, doneMark, donePlace, at)
                else queue(
                    if (mixed) now.copy(firstReadAt = null, progress = null) else now,
                    if (ofAnother || besideAnother != null) at else promotedAt ?: repeatedAt ?: at,
                    requestEpoch = if (trackAsUnchanged) origin else null,
                    unchangedIndices = if (trackAsUnchanged) ALL_UNCHANGED_MASK else null,
                    requestStamp = if (trackAsUnchanged) {
                        requestStamp(row.localId, promotedAt ?: at, compared = promotedAt != null)
                    } else null,
                )
                // The edit carries the time of the request to the service, where an older mark loses against it.
                if (!bulkClearRequests && (asked || forcedRead || manualAt != null) && cause != null) forgetAsked(row.localId)
            }
            if (NEW in fields) reconcileStoredResume(novelId, id, row)
        }

        /**
         * With all there is to say of the chapter in [row], at an address it did not have before. That nobody read it, or was
         * at a place in it, is part of that only where it [replaces] what is there of another chapter: a lasting address never
         * had one, and another device can have said there or under an old number what this one has not heard yet.
         */
        private fun SyncEdit.PutChapterState.whole(row: ChapterRow, place: Double?, decision: SourceChapters.Decision, replaces: Boolean): SyncEdit.PutChapterState {
            val all = replaces || !hasLastingAddress(row.url)
            return copy(
                read = read ?: ReadIntent(row.read, ReadCause.EXPLICIT).takeIf { all || row.read || decision.mark != null },
                progress = progress ?: ChapterProgress(place ?: 0.0).takeIf {
                    !row.oldPlace && (all || decision.place != null || it.fraction > 0.0)
                },
            )
        }

        /** A temporarily doubtful row can still receive a real public tap. Keep its original stamp. */
        private suspend fun holdChange(
            novelId: String, row: ChapterRow, fields: Set<String>, at: Long, bulk: Boolean, epoch: String?,
        ) {
            val marked = (bulk || READ in fields || ASKED in fields) && !isOnlyHere(row.localId)
            val progress = row.progress?.takeIf { PROGRESS in fields && !isIncognitoProgress(row.localId) }
            if (!marked && progress == null) return
            val edit = SyncEdit.PutChapterState(
                SyncIds.chapterId(novelId, row.url), novelId, row.url,
                read = if (marked) ReadIntent(row.read, if (bulk) ReadCause.BULK else ReadCause.EXPLICIT) else null,
                firstReadAt = row.firstReadAt?.takeIf { marked && epoch == null && it >= EARLIEST_FIRST_READ },
                progress = progress?.let { ChapterProgress(it) },
                chapterTitle = row.label.title, chapterNumber = row.label.number,
            )
            val entry = sync.queueWithRequestOrigin(edit, at, clock.monotonicAt(at), clock.generation(), anchor(),
                epoch, ALL_UNCHANGED_MASK.takeIf { epoch != null }, epoch?.let { requestStamp(row.localId, at) }) ?: return
            exchange.check(listOf(entry))
            if (marked) forgetAsked(row.localId)
        }

        private suspend fun reconcileStoredResume(novelId: String, chapterId: String, row: ChapterRow) {
            val stored = resumeOf(novelId, row.novelLocalId) ?: return
            if (stored.chapterId != chapterId || sources.hasMoved(row.novelLocalId) && isCleared(stored, row.novelLocalId, row)) return
            applyResume(stored, row.novelLocalId, row)
        }

        /**
         * Of the chapters in [notes] that got another address, sends the one its novel is resumed at
         * again: it has another id now. With the time of the resume it replaces, so that it does not
         * win from a chapter opened since on another device. A stamp is never older than the last
         * one, so this comes before the other edits. What the account says by an old number of an EPUB
         * stays as it is: each device reads that itself, and another app can have meant another chapter.
         */
        suspend fun resumesFollow(notes: Collection<Note>) {
            val moved = notes.filter { it.kind == CHAPTER && it.moved.isNotEmpty() }.associateBy { it.localId }
            if (moved.isEmpty()) return
            val byNovel = moved.keys.chunked(MAX_ARGUMENTS).flatMap { ids ->
                sql.query("SELECT $CHAPTER_COLUMNS FROM chapters c WHERE c.id IN (${ids.joinToString { "?" }})", ids, ::chapterRow)
            }.groupBy { it.novelLocalId }
            for ((localId, chapters) in byNovel) {
                val novel = novelRow("n.id = ?", localId)?.takeIf { it.synced && it.inLibrary } ?: continue
                var known = resumeOf(novel.novelId, localId)?.takeUnless { sources.isNumbered(localId, it) }?.let { Triple(it.chapterId, it.hlc, it.chapterTitle) }
                for (entry in sync.queuedFor(RecordRef(RecordKind.RESUME, novel.novelId), 0)) {
                    val edit = entry.edit
                    if (edit is SyncEdit.PutResume && entry.rejection == null) known = Triple(edit.chapterId, entry.hlc, edit.chapterTitle)
                }
                val (resumeId, stamp, title) = known ?: continue
                val chapter = chapters.firstOrNull { row ->
                    syncedChapterUrl(row.url) != null && !isOfAnother(row, title, null) && moved.getValue(row.localId).moved.any {
                        syncedChapterUrl(it) != null && SyncIds.chapterId(novel.novelId, it) == resumeId
                    }
                } ?: continue
                val book = exchange.book(localId)
                if (blocked(chapter) != null || moved.getValue(chapter.localId).moved.any { old ->
                    book?.ledger?.urls?.get(old)?.let { it.permanent != null || it.doubted || it.verifying } == true
                }) continue
                val id = SyncIds.chapterId(novel.novelId, chapter.url)
                if (id == resumeId) continue
                val edit = SyncEdit.PutResume(novel.novelId, id, chapterTitle = chapter.label.title, chapterNumber = chapter.label.number)
                val at = sync.state().localOpeningTime(stamp.wallMillis)
                val device = sync.state()?.deviceId
                if (device != null && hasLastingAddress(chapter.url)) sync.queueAt(edit, stamp.after(device), at) else sync.queue(edit, at)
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
        private suspend fun resumed(
            localId: Long, opened: String?, at: Long, openedId: Long = 0L, openedElsewhere: Boolean = false,
        ) {
            val url = opened?.let { currentUrl(localId, it) }
            if (url != null) {
                val book = exchange.book(localId)
                val reason = book?.blocked(url)
                if (reason != null) {
                    if (reason == Reason.VERIFY) {
                        val id = book.wireId ?: return
                        val label = book.owner(url)?.label ?: return
                        val edit = SyncEdit.PutResume(id, SyncIds.chapterId(id, url),
                            chapterTitle = SyncLimits.chapterTitle(label.title), chapterNumber = SyncLimits.chapterNumber(label.number))
                        // A held resume cannot coalesce away a different, safe one.
                        val entry = sync.queueAt(edit, stampOf(at) ?: return, at) ?: return
                        exchange.check(listOf(entry))
                    }
                    return
                }
            }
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
            if (row.synced && row.inLibrary) resume(row.novelId, localId, url, at, openedId, openedElsewhere)
        }

        /**
         * Queues the chapter at [url], opened at [at], as where to resume the novel, when that is a new claim on the
         * account. Opening a chapter other than the account's place is one. Opening the account's own chapter is not:
         * Continue already follows the account, also to a newer place that is stamped earlier than this opening. It
         * waits instead: a place made before it that arrives later is weighed against it (see [weighReopenings]).
         * Except a reread, which only a claim can show: the chapter was finished after the account's place was made.
         * While a claim of this device's still waits, or was refused, every opening replaces it.
         *
         * Without a [url] the novel enters sync. A place the account does not have yet is what was opened here last.
         * Where the account has one, only an opening that has not had its say counts, made since the last sign-out
         * (while signed out, or while the book was outside the library), sent with its own time when it is newer
         * and of another chapter, or of any chapter while an older claim of this device's still waits. So a book that
         * is removed and brought back with nothing opened sends nothing.
         */
        private suspend fun resume(
            novelId: String, localId: Long, url: String?, at: Long, openedId: Long = 0L, openedElsewhere: Boolean = false,
        ) {
            val stored = resumeOf(novelId, localId)
            val account = stored?.takeIf { accepts(it, localId) }
            // Without a new opening a claim that waits or was refused stays: it is still this device's say.
            // What was opened since, with the book outside the library, is a new opening.
            val fresh = url != null || openedSinceItsSay(novelId, localId)
            val (held, refused) = queued(RecordRef(RecordKind.RESUME, novelId), weighing = fresh)
            val unsent = (held + refused).any { it is SyncEdit.PutResume }
            // A withheld Resume is still a claim on the account. Only a fresh opening may replace it.
            if (url == null && (unsent && !fresh || account == null && stored != null)) return
            var openedAt = at
            var datedAhead = false
            var knownThen: Boolean? = null
            val chapter = if (url != null) {
                sql.query("SELECT $CHAPTER_COLUMNS FROM chapters c WHERE c.novelId = ? AND c.url = ? LIMIT 1", listOf(localId, url), ::chapterRow)
                    .firstOrNull()
            } else {
                sql.query(
                    "SELECT $CHAPTER_COLUMNS, h.openedAt, $KNOWN_THEN FROM reading_history h JOIN chapters c " +
                        "ON c.novelId = h.novelId AND c.url = h.chapterUrl " +
                        "WHERE h.novelId = ? AND h.$HISTORY_LISTED ORDER BY h.openedAt <= ? DESC, h.openedAt DESC, h.id DESC LIMIT 1",
                    listOf(localId, latestOpening()),
                ) { row -> Triple(chapterRow(row), row.long(9)!!, row.long(10)) }.firstOrNull()?.let { (row, opened, known) ->
                    // A time ahead of the clock is never sent.
                    openedAt = minOf(opened, clock.wallMillis())
                    datedAhead = opened > latestOpening()
                    knownThen = known?.let { it != 0L }
                    row
                }
            }?.takeIf { syncedChapterUrl(it.url) != null } ?: return
            if (blocked(chapter) != null) return
            val id = SyncIds.chapterId(novelId, chapter.url)
            val accountAt = account?.let { sync.state().localOpeningTime(it.hlc.wallMillis) }
            val own = account != null && account.chapterId == id && !isOfAnother(chapter, account.chapterTitle, account.hlc)
            if (url == null) {
                val settled = settled(novelId)
                // Zero: it waited to be sent when the device signed out.
                val counts = accountAt == null ||
                    (settled == 0L || openedSinceSignOut(openedAt)) && openedAt > (settled ?: 0L)
                // A reopening that waits stays, unless something was opened after it.
                if (settled == null || openedAt > settled) settle(novelId, openedAt)
                // Nobody knows when an opening dated ahead of the clock was made: it does not stand over the account's place.
                if (!counts || accountAt != null && (datedAhead || openedAt <= accountAt)) return
                // As inside the library: a chapter finished since the account's place was made is read again only by a new claim.
                // One nobody finished is sent: a place in another chapter from before it must not win.
                val finished = chapter.read || records.chapterState(id)?.takeIf { accepts(it, localId) }?.read == true
                if (own && !unsent && finished && !(knownThen == true && isNewReread(chapter, openedAt, checkNotNull(accountAt)))) {
                    // A reopening of the account's chapter: a place made before it that arrives later is weighed against it.
                    settle(novelId, openedAt, chapter.url, knownRead = wasKnownRead(novelId, chapter, openedAt, knownThen))
                    return
                }
            } else if (own && !unsent && !openedElsewhere && !isNewReread(chapter, openedAt, checkNotNull(accountAt))) {
                settle(novelId, openedAt, chapter.url, knownRead = chapter.read)
                return
            } else {
                settle(novelId, openedAt)
            }
            val markedReadAfterOpen = chapter.read && records.chapterState(id)?.takeIf { accepts(it, localId) }?.read != true && openedId > 0L &&
                sql.query(
                    "SELECT 1 FROM sync_changes WHERE kind = '$CHAPTER' AND localId = ? AND field = '$READ' AND id > ? LIMIT 1",
                    listOf(chapter.localId, openedId),
                ) { it }.isNotEmpty()
            val edit = SyncEdit.PutResume(
                novelId, id, chapterTitle = chapter.label.title, chapterNumber = chapter.label.number,
                knownRead = if (url == null && accountAt != null) wasKnownRead(novelId, chapter, openedAt, knownThen)
                    else chapter.read && !markedReadAfterOpen,
            )
            if (url == null) {
                // Its own time, not one raised above what arrived since: it was opened then.
                sync.queueAt(edit, stampOfDone(openedAt.takeUnless { datedAhead }) ?: return, openedAt)
            } else {
                queue(edit, openedAt)
            }
        }

        /** Openings of the novel up to [at] have had their say. With a [url] that one waits, as a reopening. */
        private fun settle(novelId: String, at: Long, url: String? = null, knownRead: Boolean = false) {
            if (hasOpenings) sql.execute(
                "INSERT OR REPLACE INTO $OPENINGS (novelId, settled, chapterUrl, reopenedAt, knownRead) VALUES (?, ?, ?, ?, ?)",
                listOf(novelId, at, url, at.takeIf { url != null }, if (knownRead) 1L else 0L),
            )
        }

        /** Both tables are made when changes are first noted. */
        private val hasOpenings by lazy {
            sql.query("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name IN ('$OPENINGS', '$SIGNED_OUT')") {
                it.long(0)
            }.first() == 2L
        }

        /** An opening dated after this was made while the clock ran ahead: nobody knows when. */
        private fun latestOpening(): Long = clock.wallMillis() + Hlc.MAX_AHEAD_MILLIS

        /** Whether the novel was opened after the last opening that had its say. */
        private fun openedSinceItsSay(novelId: String, localId: Long): Boolean {
            val had = settled(novelId)?.takeIf { it > 0L } ?: return false
            return sql.query(
                "SELECT 1 FROM reading_history WHERE novelId = ? AND $HISTORY_LISTED AND openedAt > ? AND openedAt <= ?",
                listOf(localId, had, latestOpening()),
            ) { it }.isNotEmpty()
        }

        private fun settled(novelId: String): Long? = if (!hasOpenings) null else
            sql.query("SELECT settled FROM $OPENINGS WHERE novelId = ?", listOf(novelId)) { it.long(0)!! }.firstOrNull()

        /**
         * Whether this device showed the chapter as finished when it was opened at [openedAt]: only then it is read again.
         * [then] is what was noted at the opening. Without it the chapter was opened before this was noted, and signed out this
         * device may not show yet what it had heard of: what another device finished counts as far as it was heard of at sign-out.
         */
        private suspend fun wasKnownRead(novelId: String, chapter: ChapterRow, openedAt: Long, then: Boolean?): Boolean {
            if (then == true || !chapter.read || then == false && !openedSignedOut(openedAt)) return then == true
            val novel = chapter.novelLocalId
            val said = listOfNotNull(records.chapterState(SyncIds.chapterId(novelId, chapter.url))) + saidByNumber(novelId, novel, chapter.url)
            val finished = said.filter { it.read && it.hlc.deviceId != sync.state()?.deviceId }.ifEmpty { return true }
            val seen = if (!hasOpenings) 0L else sql.query("SELECT seen FROM $SIGNED_OUT") { it.long(0)!! }.firstOrNull() ?: 0L
            return finished.none { it.seq > seen }
        }

        /**
         * The novel comes into the library. A chapter the reader moved in meanwhile keeps its place when that came later than
         * the last word on it, and the others hear of it with its own time. One that was finished meanwhile says so too. One
         * this device showed as finished was read again: without its place Continue passes it. That takes an opening as well,
         * later than that word, but where the word is a place of this device a later move alone reads on from there, also to
         * the end. One finished elsewhere that did not show so here was not read again. Else the account's place is taken, as
         * for all that was in the row before. This comes before anything else is said of the chapters.
         */
        suspend fun keepMoved(novelId: String, novel: Long) {
            val latest = latestOpening()
            val moved = sql.query(
                "SELECT $CHAPTER_COLUMNS, h.openedAt, a.at, $KNOWN_THEN " +
                    "FROM $PLACES_OUTSIDE a JOIN chapters c ON c.id = a.chapterId LEFT JOIN reading_history h ON h.novelId = c.novelId " +
                    "AND h.chapterUrl = c.url AND h.$HISTORY_LISTED AND h.openedAt <= ? " +
                    "WHERE c.novelId = ? AND c.readProgress > 0 AND a.at <= ? ORDER BY h.openedAt, h.id", listOf(latest, novel, latest),
            ) { row ->
                val chapter = chapterRow(row)
                MovedOutside(chapter, openedAt = row.long(9), movedAt = row.long(10)!!, known = chapter.read && row.long(11) == 1L)
            }
                // Of several openings the last one counts. While signed out no move is noted: who did not open the chapter
                // before this one, or opened it again after, can have read on since, and then this is not when.
                .associateBy { it.chapter.localId }.values.filter { it.known || it.movedAt > signedOutAt() || (it.openedAt ?: Long.MAX_VALUE) <= it.movedAt }
            val state = sync.state() ?: return
            // At the number of a chapter another app can have another one. When the title does not tell them apart, nothing is said.
            val numbered = sources.has(novel) && !sources.hasLastingAddresses(novel)
            val titles = if (numbered && moved.isNotEmpty()) novelChapterRows(novel).values.flatten().groupingBy { it.label.title }.eachCount() else emptyMap()
            // What the account says under old numbers, by the chapter it is about, and the chapters it may be about while that is in doubt.
            val (known, doubted) = (if (sources.hasMoved(novel) && moved.isNotEmpty()) records.chapterStatesOf(novelId) else emptyList())
                .filter { sources.isEarlier(novel, it.chapterUrl) }.map { sources.chapterOf(novel, it) to it }.partition { it.first != null }
            val numbers = known.groupBy({ it.first }, { it.second })
            val maybe = doubted.flatMapTo(HashSet()) { (_, record) ->
                NumberingApp.entries.mapNotNull { sources.chapterAt(novel, record.chapterUrl, record.chapterTitle, record.hlc, it) }
            }
            for (move in moved) {
                val chapter = move.chapter
                val place = chapter.progress ?: continue
                if (numbered && titles[chapter.label.title] != 1) continue
                if (syncedChapterUrl(chapter.url) == null || blocked(chapter) != null || sources.isDoubted(chapter.localId) ||
                    isOnlyHere(chapter.localId) || isIncognitoProgress(chapter.localId) || chapter.url in maybe
                ) continue
                val id = SyncIds.chapterId(novelId, chapter.url)
                val held = records.chapterState(id)?.takeIf { accepts(it, novel) && !isOfAnother(chapter, it.chapterTitle, it.hlc) }
                val edits = chapterEdits(novelId, id, chapter.url, row = chapter)
                val byNumber = numbers[chapter.url].orEmpty()
                val words = byNumber + listOfNotNull(held)
                val said = Hlc.newest(words.maxOfOrNull { it.hlc }, edits.last) ?: continue
                val there = edits.waiting.lastOrNull { it.progress != null }?.progress ?: words.filter { it.progress != null }.maxByOrNull { it.hlc }?.progress
                val finishedThere = (edits.waiting.lastOrNull { it.read != null }?.read?.read
                    ?: words.filter { sources.markOf(it) != null }.maxByOrNull { it.hlc }?.read) == true
                val asked = askedAt(chapter) != null
                // A mark by hand goes by itself, see [opposes]. Who read to the end has the date of that first read. One the
                // account has already is of an earlier finish, and may be by another clock.
                val finishedAt = chapter.firstReadAt?.takeIf {
                    chapter.read && !finishedThere && !asked && it in EARLIEST_FIRST_READ..latest && it > state.localOpeningTime(said.wallMillis) &&
                        words.none { word -> word.firstReadAt == it }
                }
                val readOn = if (chapter.read == finishedThere) !chapter.read else asked || finishedAt != null
                // A move since the book is back has a note that says the place itself. Only the finish from before it is said here.
                val movedSince = (chapterNotes[chapter.localId]?.placedAt ?: 0L) > move.movedAt
                if (if (movedSince) finishedAt == null else !move.known && !readOn) continue
                // Another device can have passed the place of this one on from an old number, with its time.
                val readsOn = there != null && (words.map { it.hlc } + listOfNotNull(edits.last)).any { it.deviceId == state.deviceId && it.wallMillis >= said.wallMillis }
                // To have finished it once more is something new, whatever was said since it was opened.
                val at = minOf(if (!move.known || readsOn || place >= 1.0) move.movedAt else minOf(move.openedAt ?: move.movedAt, move.movedAt), clock.wallMillis())
                if (state.localOpeningTime(said.wallMillis) >= at) continue
                val stamp = stampOf(at) ?: return
                val edit = SyncEdit.PutChapterState(
                    id, novelId, chapter.url, progress = ChapterProgress(place),
                    firstReadAt = chapter.firstReadAt?.takeIf { finishedAt == null && held == null && it >= EARLIEST_FIRST_READ },
                    chapterTitle = chapter.label.title, chapterNumber = chapter.label.number,
                )
                // Under its address the account may have nothing of it yet, and a place alone would say it is unread. "Finished"
                // goes along with the time it was said: an "unread" from after that stands, also one this device hears of later.
                val mark = byNumber.filter { sources.markOf(it) != null }.maxByOrNull { it.hlc }
                val finished = if (finishedAt != null) stampOf(minOf(finishedAt, clock.wallMillis()))
                    else mark?.takeIf { it.read && held == null && edits.waiting.none { edit -> edit.read != null } }?.hlc?.after(state.deviceId)
                // The date of a finish goes by the service's clock like its time: one that is ahead here wins over no later "unread".
                val done = edit.copy(read = ReadIntent(true, ReadCause.BULK), firstReadAt = finishedAt ?: edit.firstReadAt)
                val together = finishedAt != null && finished == stamp && !movedSince
                if (finished != null && !together && (finishedAt != null || finished < stamp)) sync.queueAt(done.copy(progress = null), finished, at)
                if (!movedSince) sync.queueAt(if (together) done else edit, stamp, at)
                waitingSingleChapterIds?.add(id)
                // What else goes out of a chapter that has another address since keeps these times.
                if (sources.has(novel, chapter.localId)) {
                    sources.decided(novel, chapter.localId, SourceChapters.Decision(finished, stamp.takeUnless { movedSince }, chapter.url))
                }
            }
        }

        private val byNumbers = HashMap<Long, Map<String, ByNumber>>()

        /** By the address of the chapter. Read once for a book: there can be thousands of chapters. */
        private suspend fun saidByNumbers(novelId: String, novel: Long): Map<String, ByNumber> = byNumbers.getOrPut(novel) {
            if (!sources.hasMoved(novel)) return@getOrPut emptyMap()
            val state = sync.state() ?: return@getOrPut emptyMap()
            records.chapterStatesOf(novelId).filter { sources.isEarlier(novel, it.chapterUrl) }
                .mapNotNull { record -> sources.chapterOf(novel, record)?.let { it to record } }.groupBy({ it.first }, { it.second })
                .mapValues { (_, said) ->
                    val mark = said.mapNotNull { record -> sources.markOf(record)?.let { record.read to it } }.maxByOrNull { it.second }
                    ByNumber(
                        mark?.first, mark?.second, said.mapNotNull { it.firstReadAt }.minOrNull(),
                        said.filter { it.progress != null }.maxOfOrNull { it.hlc }?.let { state.localOpeningTime(it.wallMillis) },
                        said.filter { it.progress != null }.maxByOrNull { it.hlc }?.progress?.fraction,
                    )
                }
        }

        private val hasPlacesOutside by lazy { hasTable(sql, PLACES_OUTSIDE) }

        /** The books in which the reader moved while they were outside the library. */
        val readOutside: Set<Long> by lazy {
            if (!hasPlacesOutside) emptySet() else
                sql.query("SELECT DISTINCT c.novelId FROM $PLACES_OUTSIDE a JOIN chapters c ON c.id = a.chapterId") { it.long(0)!! }.toHashSet()
        }

        /** When the reader last moved in the chapter while its book was outside the library. */
        private fun movedOutside(chapter: Long): Long? = if (!hasPlacesOutside) null else
            sql.query("SELECT at FROM $PLACES_OUTSIDE WHERE chapterId = ?", listOf(chapter)) { it.long(0)!! }.firstOrNull()

        /** The book left the library before this move in the chapter was collected: it is kept as one made outside, until the book comes in. */
        private fun movedBeforeLeaving(chapter: Long) {
            val at = chapterNotes[chapter]?.placedAt?.takeIf { hasPlacesOutside && it > (movedOutside(chapter) ?: 0L) } ?: return
            sql.execute(
                "INSERT OR REPLACE INTO $PLACES_OUTSIDE (chapterId, at) SELECT c.id, ? FROM chapters c JOIN novels n ON n.id = c.novelId " +
                    "WHERE c.id = ? AND n.favorite = 0 AND ${synced("n.")} AND NOT EXISTS (SELECT 1 FROM sync_changes s " +
                    "WHERE s.kind = '$CHAPTER' AND s.localId = c.id AND s.field = '$PROGRESS' AND s.sourceId = $RESTORED)", listOf(at, chapter),
            )
        }

        /** What the account holds about the chapter at [url] under its old numbers, from devices with an earlier version. */
        private fun saidByNumber(novelId: String, novel: Long, url: String): List<SyncRecord.ChapterState> =
            if (!sources.hasMoved(novel)) emptyList() else records.chapterStatesOf(novelId).filter {
                sources.isEarlier(novel, it.chapterUrl) && sources.chapterOf(novel, it) == url
            }

        private fun openedSignedOut(openedAt: Long): Boolean = hasOpenings &&
            sql.query("SELECT 1 FROM $SIGNED_OUT WHERE since > 0 AND ? BETWEEN since AND COALESCE(until, ?)", listOf(openedAt, openedAt)) { true }.isNotEmpty()

        /** A device that never signed out has no such time: all it opened counts. */
        private fun openedSinceSignOut(openedAt: Long): Boolean = hasOpenings && openedAt > signedOutAt()

        private fun signedOutAt(): Long =
            if (!hasOpenings) 0L else sql.query("SELECT since FROM $SIGNED_OUT") { it.long(0)!! }.firstOrNull() ?: 0L

        /**
         * Whether opening the finished [chapter] at [openedAt] reads it again, while the account's place, made at
         * [accountAt], does not say so yet. By [ContinueRule]'s own limit, so that claim and button agree.
         */
        private fun isNewReread(chapter: ChapterRow, openedAt: Long, accountAt: Long): Boolean {
            val finished = ContinueChapter(read = chapter.read, progress = 0.5, firstReadAt = chapter.firstReadAt)
            return ContinueRule.isBeingReread(finished, openedAt) && !ContinueRule.isBeingReread(finished, accountAt)
        }

        /**
         * Reconciles waiting unsent resumes against pulled read marks and remote resumes using
         * [ResumeRule.resolve], so two devices reading apart converge on the further chapter
         * without rolling Continue back onto an already-finished chapter.
         */
        suspend fun reconcileResumes() {
            val state = sync.state() ?: return
            val deviceId = state.deviceId
            weighReopenings(deviceId)
            var after = 0L
            val waitingResumes = ArrayList<QueuedEdit>()
            while (true) {
                val page = sync.queued(after, 200)
                for (entry in page) {
                    if (entry.rejection == null && entry.batch == null && entry.edit is SyncEdit.PutResume) {
                        if (!exchange.check(listOf(entry))) waitingResumes += entry
                    }
                }
                if (page.size < 200) break
                after = page.last().position
            }
            if (waitingResumes.isEmpty()) return
            for ((_, group) in waitingResumes.groupBy { (it.edit as SyncEdit.PutResume).novelId }) {
                val entry = group.last()
                val edit = entry.edit as SyncEdit.PutResume
                val novelRow = libraryRow(edit.novelId) ?: continue
                if (hasOpenings && records.resume(edit.novelId)?.let { sources.awaits(novelRow, it) } == true) {
                    // Which chapter the account's place is in decides over this one. Until it is known this waits as a reopening does.
                    val url = chapterForResume(edit.novelId, novelRow, edit.chapterId)?.url
                    if (url != null) {
                        sync.dequeue(group.map { it.position })
                        settle(edit.novelId, state.localOpeningTime(entry.hlc.wallMillis), url, edit.knownRead)
                        continue
                    }
                }
                val weighed = weigh(edit, entry.hlc, novelRow, deviceId)
                when (weighed.decision) {
                    // Older than what another device sent: the service would drop it, so it is not sent.
                    ResumeDecision.NEWEST_WINS -> weighed.arriving?.takeIf { it.hlc > entry.hlc }?.let { newer ->
                        sync.dequeue(group.map { it.position })
                        show(newer)
                    }
                    ResumeDecision.TAKE_ARRIVING -> {
                        sync.dequeue(group.map { it.position })
                        takeArriving(novelRow, weighed)
                    }
                    ResumeDecision.KEEP_WAITING_FRESH -> {
                        sync.dequeue(group.map { it.position })
                        sync.queue(edit, clock, anchor())
                    }
                }
            }
        }

        /**
         * A reopening of the account's own chapter sent nothing. A place that arrives since, made before it
         * and of another chapter, is decided as two openings made without knowledge of each other: the
         * reopening is sent now with its own time, or the place is taken and the reopening is done with.
         */
        private suspend fun weighReopenings(deviceId: String) {
            if (!hasOpenings) return
            val reopenings = sql.query("SELECT novelId, chapterUrl, reopenedAt, knownRead FROM $OPENINGS WHERE reopenedAt IS NOT NULL") {
                Reopening(it.text(0)!!, it.text(1)!!, it.long(2)!!, it.long(3) != 0L)
            }
            for (opening in reopenings) {
                val novelRow = libraryRow(opening.novelId) ?: continue
                if (records.resume(opening.novelId)?.let { sources.awaits(novelRow, it) } == true) continue
                val account = resumeOf(opening.novelId, novelRow)?.takeIf { accepts(it, novelRow) && it.hlc.deviceId != deviceId }
                    ?: continue
                val id = SyncIds.chapterId(opening.novelId, opening.url)
                if (account.chapterId == id) continue
                val stamp = stampOf(opening.at) ?: continue
                val chapter = sql.query(
                    "SELECT $CHAPTER_COLUMNS FROM chapters c WHERE c.novelId = ? AND c.url = ? LIMIT 1",
                    listOf(novelRow, opening.url), ::chapterRow,
                ).firstOrNull()
                // A newer place wins as usual, and so does any when the chapter is gone or has a claim waiting.
                val superseded = account.hlc >= stamp || chapter == null || blocked(chapter) != null ||
                    waiting(RecordRef(RecordKind.RESUME, opening.novelId)).any { it is SyncEdit.PutResume }
                if (!superseded) {
                    val edit = SyncEdit.PutResume(
                        opening.novelId, id, chapterTitle = checkNotNull(chapter).label.title,
                        chapterNumber = chapter.label.number, knownRead = opening.knownRead,
                    )
                    val weighed = weigh(edit, stamp, novelRow, deviceId)
                    if (weighed.decision == ResumeDecision.TAKE_ARRIVING) {
                        takeArriving(novelRow, weighed)
                    } else {
                        sync.queueAt(edit, stamp, opening.at)
                    }
                }
                settle(opening.novelId, opening.at)
            }
        }

        private suspend fun weigh(edit: SyncEdit.PutResume, waitingStamp: Hlc, novelRow: Long, deviceId: String): ResumeWeighed {
            val chapters = sql.query(
                "SELECT $CHAPTER_COLUMNS FROM chapters c WHERE c.novelId = ? ORDER BY c.chapterNumber ASC, c.id ASC",
                listOf(novelRow), ::chapterRow,
            )
            // What another edition's chapter at the same address was read says nothing here.
            fun ofAnother(chapterId: String, title: String?, hlc: Hlc) = chapters.any {
                isOfAnother(it, title, hlc) && syncedChapterUrl(it.url) != null && SyncIds.chapterId(edit.novelId, it.url) == chapterId
            }
            val arriving = resumeOf(edit.novelId, novelRow)?.takeIf { accepts(it, novelRow) }
                ?.takeUnless { it.hlc.deviceId == deviceId || ofAnother(it.chapterId, it.chapterTitle, it.hlc) }
            val waitingIndex = chapters.indexOfFirst {
                syncedChapterUrl(it.url) != null && SyncIds.chapterId(edit.novelId, it.url) == edit.chapterId
            }.takeIf { it >= 0 }
            val arrivingIndex = arriving?.let { remote ->
                chapters.indexOfFirst {
                    syncedChapterUrl(it.url) != null && SyncIds.chapterId(edit.novelId, it.url) == remote.chapterId
                }.takeIf { it >= 0 }
            }

            val syncedWaitingChapter = records.chapterState(edit.chapterId)?.takeIf { accepts(it, novelRow) }?.takeUnless { ofAnother(it.chapterId, it.chapterTitle, it.hlc) }
            val waitingUrl = waitingIndex?.let { chapters[it].url } ?: syncedWaitingChapter?.chapterUrl
            val latestWaitingRead = if (waitingUrl != null) {
                chapterEdits(edit.novelId, edit.chapterId, waitingUrl, row = waitingIndex?.let(chapters::get)).waiting
                    .lastOrNull { it.read != null }?.read?.read
            } else {
                waiting(RecordRef(RecordKind.CHAPTER_STATE, edit.chapterId))
                    .filterIsInstance<SyncEdit.PutChapterState>()
                    .lastOrNull { it.read != null }?.read?.read
            }
            val localUnreadWaiting = latestWaitingRead == false
            // A mark made later takes back what came under an old number: the chapter itself says how it is now.
            val finishedByNumber = waitingIndex?.let(chapters::get)?.takeIf { it.read }?.let { chapter ->
                saidByNumber(edit.novelId, novelRow, chapter.url).firstOrNull { it.read && it.hlc.deviceId != deviceId }
            }
            val finishedElsewhere = syncedWaitingChapter?.takeIf { it.read && it.hlc.deviceId != deviceId } ?: finishedByNumber
            val waitingArrivedRead = finishedElsewhere != null && !localUnreadWaiting

            val arrivingRecord = arriving?.let { records.chapterState(it.chapterId) }?.takeIf { accepts(it, novelRow) }?.takeUnless { ofAnother(it.chapterId, it.chapterTitle, it.hlc) }
            val arrivingUrl = arrivingIndex?.let { chapters[it].url } ?: arrivingRecord?.chapterUrl
            // The newest of what the account says. What this device only passes on from an old number is no finish of its own.
            val arrivingSaid = arrivingIndex?.let { saidByNumber(edit.novelId, novelRow, chapters[it].url) }.orEmpty().filter { sources.markOf(it) != null }
            val arrivingFinishWaitingHere = arriving != null &&
                (arrivingSaid + listOfNotNull(arrivingRecord)).maxByOrNull { it.hlc }?.read != true &&
                (if (arrivingUrl != null) {
                    chapterEdits(edit.novelId, arriving.chapterId, arrivingUrl, row = arrivingIndex?.let(chapters::get)).waiting
                } else {
                    waiting(RecordRef(RecordKind.CHAPTER_STATE, arriving.chapterId))
                        .filterIsInstance<SyncEdit.PutChapterState>()
                }).lastOrNull { it.read != null }?.read?.read == true

            val decision = ResumeRule.resolve(
                ResumeConflict(
                    waitingChapterId = edit.chapterId,
                    waitingStamp = waitingStamp,
                    waitingOrder = waitingIndex,
                    waitingKnownRead = edit.knownRead,
                    waitingArrivedRead = waitingArrivedRead,
                    arrivingChapterId = arriving?.chapterId,
                    arrivingStamp = arriving?.hlc,
                    arrivingOrder = arrivingIndex,
                    arrivingFinishWaitingHere = arrivingFinishWaitingHere,
                ),
            )
            return ResumeWeighed(decision, chapters, waitingIndex, arriving, arrivingIndex, edit, (finishedElsewhere ?: syncedWaitingChapter)?.firstReadAt)
        }

        /** The arriving place stands, over what was opened here. History stays as it is. */
        private suspend fun takeArriving(novelRow: Long, weighed: ResumeWeighed) = with(weighed) {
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
                    adoptResumeOverLocalHistory(novelRow, waitingChapter.url, waitingFirstReadAt ?: 0L)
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
        private fun isOnlyHere(localId: Long): Boolean = localId in loadOnlyHereIds()

        /** Ends that. A first read that was private too becomes [firstReadAt]. Returns the first read of the row now. */
        private fun forgetOnlyHere(row: ChapterRow, firstReadAt: Long?): Long? {
            val dated = sql.query("SELECT 1 FROM $READ_REQUESTS WHERE chapterId = ? AND onlyHere = $ONLY_HERE_DATED", listOf(row.localId)) { it }.isNotEmpty()
            if (dated) sql.execute("UPDATE chapters SET firstReadAt = ? WHERE id = ?", listOf(firstReadAt, row.localId))
            endOnlyHere(row.localId)
            return if (dated) firstReadAt else row.firstReadAt
        }

        private fun endOnlyHere(localId: Long) {
            sql.execute("DELETE FROM $READ_REQUESTS WHERE chapterId = ? AND onlyHere > 0", listOf(localId))
            onlyHereIds?.remove(localId)
        }

        /** What sync wrote to the row is no secret, also when incognito is on. */
        private fun wroteRead(localId: Long) {
            if (isIncognito()) endOnlyHere(localId)
            // Nor did the reader mark it.
            if (hasUnreadHere) sql.execute("DELETE FROM $UNREAD_HERE WHERE chapterId = ?", listOf(localId))
        }

        // ---- What the user asked for ----

        /**
         * A later scroll can make an older mark look newer. Only the service knows the mark's
         * own time. Send a conflicting request once at its saved stamp and take the answer.
         */
        private suspend fun opposes(row: ChapterRow, record: SyncRecord.ChapterState): Boolean {
            if (row.read == record.read) return false
            val at = askedAt(row) ?: return false
            return requestStamp(row.localId, at) != null
        }

        private suspend fun requestStamp(chapterId: Long, at: Long, compared: Boolean = false): Hlc? {
            val saved = sql.query(
                "SELECT requestHlc FROM $READ_REQUESTS WHERE chapterId = ? AND onlyHere = 0", listOf(chapterId),
            ) { it.text(0)?.let(::decodeHlc) }.firstOrNull()
            // The pull that promoted this request may also have changed the time
            // estimate. Queue exactly the stamp saved before that change.
            if (compared && saved != null) return saved
            val state = sync.state() ?: return null
            val tap = state.time(at, clock.monotonicAt(at), clock.generation(), anchor())
            // A fast clock before calibration can leave a request ahead of both the
            // corrected estimate and every accepted stamp. Never promote it at that time.
            if (saved != null && saved.deviceId == state.deviceId &&
                (saved.wallMillis <= tap || saved.wallMillis <= (state.floor?.wallMillis ?: 0) ||
                    saved.wallMillis <= state.time(clock, anchor()))
            ) return saved
            val stamp = Hlc.stamp(tap, state.deviceId)
            // Promotion and collection can straddle the clock sample in the pull response.
            sql.execute(
                "UPDATE $READ_REQUESTS SET requestHlc = ? WHERE chapterId = ? AND onlyHere = 0 AND at = ?",
                listOf(stamp.requestKey(), chapterId, at),
            )
            return stamp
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

        private fun loadKeptPlaces(): HashMap<Long, PlaceOffer> = keptPlaces ?: HashMap<Long, PlaceOffer>().also { map ->
            sql.query("SELECT chapterId, fraction, keptAt FROM $KEPT_PLACES") { row ->
                val fraction = row.double(1)
                val offer = if (fraction == null) PlaceOffer.Finished(row.long(2)!!) else PlaceOffer.Further(fraction, row.long(2)!!)
                map[row.long(0)!!] = offer
            }
            keptPlaces = map
        }

        private fun kept(localId: Long): PlaceOffer? = loadKeptPlaces()[localId]

        private fun keep(localId: Long, offer: PlaceOffer?) {
            if (offer == null) {
                sql.execute("DELETE FROM $KEPT_PLACES WHERE chapterId = ?", listOf(localId))
                keptPlaces?.remove(localId)
                return
            }
            sql.execute(
                "INSERT OR REPLACE INTO $KEPT_PLACES (chapterId, fraction, keptAt) VALUES (?, ?, ?)",
                listOf(localId, (offer as? PlaceOffer.Further)?.fraction, offer.keptAt),
            )
            keptPlaces?.put(localId, offer)
        }

        // ---- From sync to the app ----

        /**
         * An open move made while signed out may leave the hidden category the reader knew.
         * A different or newly hidden category on the mandatory first pull wins even if a
         * delayed clock sample dated that change before sign-out. Check after all pages,
         * before sending, and withdraw only the separate category edit made at sign-in.
         */
        suspend fun checkOpenMoves() {
            // A store can pull before this version of the mirror has been installed.
            if (!hasTable(sql, OPEN_MOVES)) return
            if (sql.query("SELECT 1 FROM $OPEN_MOVES LIMIT 1") { true }.isEmpty()) return
            val hidden = sql.query(
                "SELECT o.position, o.record FROM $OPEN_MOVES m JOIN sync_outbox o ON o.position = m.position " +
                    "JOIN sync_novels n ON n.id = o.record JOIN sync_categories c ON c.id = n.categoryId " +
                    "WHERE o.batch IS NULL AND o.rejection IS NULL AND c.hidden = 1 AND c.id IS NOT m.previousHidden",
            ) { it.long(0)!! to it.text(1)!! }
            sync.dequeue(hidden.map { it.first })
            for ((_, id) in hidden) records.novel(id)?.let { show(it) }
            sql.execute("DELETE FROM $OPEN_MOVES")
        }

        /** The last page has arrived. A category still absent is treated like a deleted one. */
        suspend fun finishMissingCategories() {
            val missing = sql.query(
                "SELECT id FROM sync_novels WHERE inLibrary = 1 AND categoryId IS NOT NULL " +
                    "AND categoryId NOT IN (SELECT m.id FROM sync_category_rows m JOIN categories c ON c.id = m.localId)",
            ) { it.text(0)!! }
            for (id in missing) records.novel(id)?.let { show(it.copy(categoryId = null)) }
        }

        suspend fun show(record: SyncRecord.Novel) {
            // An imported book is under the local source here; one this version cannot key by its file is passed over.
            val sourceId = localSource(record.sourceId, record.novelUrl) ?: return
            val waiting = known(record.novelId).waiting
            val category = categoryRowOf(record.categoryId)
            val overrides = record.overrides ?: NovelOverrides()
            // A Book Locker file that was cleared changes nothing here: the copy on this device stays.
            val row = novelRow("n.sourceId = ? AND n.url = ?", sourceId, record.novelUrl)
            // Category records can arrive on a later page. show(Category) resumes these
            // books, even after a restart. Do not insert or restore them in the open.
            val missingCategory = record.categoryId != null && category == null
            if (missingCategory && record.inLibrary && row?.inLibrary != true) return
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
            // Even outside the library, History and a local Undo can display this row.
            // Install the category in the same transaction, including on a remote return.
            if (!missingCategory && row.category != category) {
                // A book outside the library before its first sync can still have
                // private History. Its local choice has never been offered.
                val localChoice = (!row.inLibrary || row.localId in entering) && !isReturningNovel(row.localId, record.novelId)
                val hiddenHere = row.category?.let { categoryRow(it)?.hidden } == true
                val hideNow = !hiddenHere && category?.let { categoryRow(it)?.hidden } == true
                val keepLocal = localChoice && (record.inLibrary || hiddenHere)
                if (hideNow || (!keepLocal && IN_CATEGORY !in waiting)) {
                    sql.execute("UPDATE novels SET categoryId = ? WHERE id = ?", listOf(category, row.localId))
                }
            }
            if (MEMBERSHIP !in waiting && row.inLibrary != record.inLibrary) {
                sql.execute("UPDATE novels SET favorite = ? WHERE id = ?", listOf(if (record.inLibrary) 1L else 0L, row.localId))
                libraryRows = null
                if (!record.inLibrary) {
                    markRemovedNovel(row.localId, record.novelId)
                } else {
                    // What the row holds of its own is weighed against sync in the next transaction.
                    sql.execute("$NOTE VALUES ('$NOVEL', ?, '$ENTERED', $NOW, NULL, NULL)", listOf(row.localId))
                    entering += row.localId
                }
                return
            }
            if (!row.inLibrary || row.localId in entering) return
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
            val (queued, refused) = queued(record.ref)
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
            // Apply an incoming lock immediately. A pending or refused lock still
            // protects every book in this category until the service answers.
            val keepHidden = row.hidden && (waiting.any { it.hidden == true } ||
                refused.any { it is SyncEdit.PutCategory && it.hidden == true })
            val hidden = record.hidden || keepHidden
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
                incognitoProgressIds?.remove(localId)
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
                incognitoProgressIds?.remove(localId)
            }
        }

        private fun novelChapterRows(novelRow: Long): HashMap<String, MutableList<ChapterRow>> =
            chapterRows.getOrPut(novelRow) {
                val map = HashMap<String, MutableList<ChapterRow>>()
                sql.query("SELECT $CHAPTER_COLUMNS FROM chapters c WHERE c.novelId = ?", listOf(novelRow), ::chapterRow)
                    .forEach { row -> map.getOrPut(row.url) { ArrayList(1) }.add(row) }
                map
            }

        private fun isOfAnother(row: ChapterRow, title: String?, hlc: Hlc?): Boolean =
            sources.isOfAnother(row.novelLocalId, row.localId, title, hlc)

        private fun ChapterRow.hasPlace(fraction: Double?): Boolean =
            !oldPlace && progress != null && fraction != null && abs(progress - fraction) < 1e-6

        /** Another edition's chapter took the place of [previous]. That one was the last to say when its chapter was read here. */
        fun replaced(previous: SyncRecord.ChapterState, record: SyncRecord.ChapterState) {
            if (!isSourceBook(record.novelId)) return
            for (row in novelChapterRows(libraryRow(record.novelId) ?: return)[record.chapterUrl].orEmpty()) {
                if (isOfAnother(row, record.chapterTitle, record.hlc) && !isOfAnother(row, previous.chapterTitle, previous.hlc)) {
                    sources.decided(row.novelLocalId, row.localId, sources.decisionOf(previous))
                }
            }
        }

        suspend fun show(
            record: SyncRecord.ChapterState,
            progressOnly: Boolean = false,
            removing: Boolean = false,
            respectUncollectedNotes: Boolean = false,
            /** The place in the record that this one replaced. */
            known: StampedPlace? = null,
            /** True when re-projecting a pre-pull cached record after an empty delta: never ends a private mark. */
            preservePrivate: Boolean = false,
            /** A bounded page already read this row. Avoid loading the entire novel again. */
            returningRow: ChapterRow? = null,
        ) {
            // Outside the library a novel's chapters are not sync's to write. They are weighed when it enters.
            val novelRow = libraryRow(record.novelId)?.takeIf { it !in entering } ?: return
            if (!accepts(record, novelRow)) return
            val rows = if (returningRow != null) mutableListOf(returningRow)
            else novelChapterRows(novelRow)[record.chapterUrl] ?: return
            val reset = record.progress == null && (known != null || returningRow != null)
            val remoteProgress = if (reset) 0.0 else record.progress?.fraction?.asProgress()
            for (index in rows.indices) {
                val row = rows[index]
                if (isOfAnother(row, record.chapterTitle, record.hlc)) continue
                if (!removing) sources.endDoubt(row.localId)
                val waiting = chapterEdits(record.novelId, record.chapterId, record.chapterUrl, row = row).waiting
                val waitingProgress = waiting.any { it.progress != null }
                val localId = row.localId
                // A mark made in incognito stays as it is, until newly arriving sync evidence says the same.
                val onlyHere = !progressOnly && isOnlyHere(localId)
                val mine = onlyHere && (removing || preservePrivate || record.read != row.read)
                if (onlyHere && !mine) endOnlyHere(localId)
                val opposed = !mine && !progressOnly && !removing && waiting.none { it.read != null } && opposes(row, record)
                val read = if (progressOnly || mine || opposed || waiting.any { it.read != null }) row.read else record.read
                // As the service has it, also when that is later or not at all: a restore can clear a first read.
                val firstReadAt = when {
                    progressOnly || mine || waiting.any { it.firstReadAt != null } -> row.firstReadAt
                    opposed && row.read -> earliest(row.firstReadAt, record.firstReadAt)
                    else -> record.firstReadAt
                }
                val localWaits = waitingProgress || (respectUncollectedNotes && hasUncollectedNote(CHAPTER, localId, PROGRESS))
                val keepItem = row.keepsItemOver(record)
                val wantsProgress = remoteProgress != null && !localWaits && !keepItem &&
                    (remoteProgress != row.progress || row.oldPlace && record.progress != null) &&
                    (!reset || known == null || row.hasPlace(known.fraction)) &&
                    !isIncognitoProgress(localId)
                val kept = kept(localId)
                val offer = if (removing) null else PlaceRule.arrived(
                    kept,
                    PlaceArrival(
                        local = row.progress,
                        localWaits = localWaits || keepItem,
                        readBefore = row.read, readAfter = read, known = known, arriving = record.place(),
                        device = sync.state()?.deviceId.orEmpty(), open = isChapterOpen(localId),
                        incognito = isIncognitoProgress(localId),
                    ),
                    clock.wallMillis(),
                )
                val active = wantsProgress && deferIfChapterActive(localId, removing || reset)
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
                if (readChanged || applyProgress) {
                    rows[index] = row.copy(
                        read = if (readChanged) read else row.read,
                        firstReadAt = if (readChanged) firstReadAt else row.firstReadAt,
                        progress = if (applyProgress) remoteProgress else row.progress,
                        oldPlace = !applyProgress && row.oldPlace,
                    )
                }
                if (readChanged) wroteRead(localId)
                // After the row: writing that forgets the places it reaches.
                if (offer != null || kept != null) keep(localId, offer)
                // The service has to hear it. The edit carries the time the user asked, so a later mark still wins.
                if (opposed) sql.execute("$NOTE VALUES ('$CHAPTER', ?, '$ASKED', ?, NULL, NULL)", listOf(localId, askedAt(row)))
            }
        }

        /** With [again] it may have been shown before: a line of History the reader cleared since does not come back. */
        suspend fun show(stored: SyncRecord.Resume, respectUncollectedNotes: Boolean = false, again: Boolean = false) {
            val novelRow = libraryRow(stored.novelId)?.takeIf { it !in entering } ?: return
            sources.awaits(novelRow, stored)
            val record = sources.here(novelRow, stored)
            val chapter = chapterForResume(record.novelId, novelRow, record.chapterId) ?: return
            if (again && isCleared(record, novelRow, chapter)) return
            applyResume(record, novelRow, chapter, respectUncollectedNotes)
        }

        /** Whether History had this place of the account, as an opening here or shown from another device, and has it no more. */
        private suspend fun isCleared(record: SyncRecord.Resume, novelRow: Long, chapter: ChapterRow): Boolean {
            val listed = sql.query(
                "SELECT 1 FROM reading_history WHERE novelId = ? AND (chapterId = ? OR chapterUrl = ?) LIMIT 1",
                listOf(novelRow, chapter.localId, chapter.url),
            ) { true }.isNotEmpty()
            if (listed) return false
            val state = sync.state()
            if (record.hlc.deviceId == state?.deviceId) return true
            val shown = (if (hasMirroredResumesTable()) readMirroredResume(novelRow) else null)?.takeIf { it.historyRowId != null } ?: return false
            // The sample of the service's clock can be another one by now.
            return shown.chapterUrl == chapter.url && state.localOpeningTime(record.hlc.wallMillis) <= shown.openedAt + Hlc.MAX_AHEAD_MILLIS
        }

        suspend fun remove(record: SyncRecord.Resume) {
            val novelRow = mirroredResumeNovelRow(record.novelId)?.takeIf { it !in entering } ?: return
            if (!accepts(record, novelRow) || waiting(record.ref).any { it is SyncEdit.PutResume }) return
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
                if (hinted != null && syncedChapterUrl(hinted.url) != null && SyncIds.chapterId(novelId, hinted.url) == chapterId) {
                    return hinted
                }
            }
            val rows = novelChapterRows(novelRow)
            return rows.entries.firstOrNull { (url, _) ->
                syncedChapterUrl(url) != null && SyncIds.chapterId(novelId, url) == chapterId
            }?.value?.firstOrNull()
        }

        /** Invert the service clock sample for history, Last read and the wall time passed to the queue. */
        private fun SyncState?.localOpeningTime(at: Long): Long {
            val offset = this?.let { it.time(at) - at } ?: 0L
            return at - offset
        }

        private suspend fun applyResume(
            record: SyncRecord.Resume,
            novelRow: Long,
            chapter: ChapterRow,
            respectUncollectedNotes: Boolean = false,
        ) {
            if (isIncognito() || !accepts(record, novelRow) || isOfAnother(chapter, record.chapterTitle, record.hlc)) return
            if (LockerMarks.isOldNews(sql, record)) return
            if (waiting(record.ref).any { it is SyncEdit.PutResume }) return
            if (respectUncollectedNotes && hasUncollectedNote(RESUME, novelRow, OPENED)) return
            // Nobody knows when that was: it is no line of History. Continue follows it all the same.
            if (record.hlc.wallMillis == UNDATED) return
            val state = sync.state()
            val resumeAt = state.localOpeningTime(record.hlc.wallMillis)
            var priorMirror = if (hasMirroredResumesTable()) readMirroredResume(novelRow) else null
            // A changed clock sample can put the old mirror ahead of its successor. Undo only
            // our own writes so the comparison sees the original opening and Last read.
            if (priorMirror != null && priorMirror.historyRowId != ADOPTED_HISTORY_ROW_ID &&
                priorMirror.openedAt > resumeAt && record.hlc.deviceId != state?.deviceId
            ) {
                revertMirroredResume(novelRow, revertLastReadAt = true)
                priorMirror = null
            }
            val novel = sql.query(
                "SELECT sourceId, url, title, thumbnailUrl, lastReadAt FROM novels WHERE id = ?",
                listOf(novelRow),
            ) {
                ResumeNovel(it.long(0)!!, it.text(1)!!, it.text(2)!!, it.text(3), it.long(4)!!)
            }.firstOrNull() ?: return
            val latest = sql.query(
                "SELECT chapterUrl, openedAt FROM reading_history WHERE novelId = ? AND $HISTORY_LISTED ORDER BY openedAt DESC, id DESC LIMIT 1",
                listOf(novelRow),
            ) { it.text(0)!! to it.long(1)!! }.firstOrNull()
            // Never let an older remote resume regress a newer local read, unless a remote resume was
            // explicitly adopted over local history (Case 1 of ResumeRule), in which case follow newer remote resumes without touching history.
            if (latest != null && latest.second > resumeAt) {
                if (priorMirror != null && priorMirror.historyRowId == ADOPTED_HISTORY_ROW_ID &&
                    // Adopted markers compare with other service stamps and have no history row.
                    record.hlc.deviceId != state?.deviceId && record.hlc.wallMillis >= priorMirror.openedAt
                ) {
                    adoptResumeOverLocalHistory(novelRow, chapter.url, record.hlc.wallMillis)
                }
                return
            }
            // The answer to this device's own resume is no news here. One sent again for a chapter that
            // moved is dated later than the chapter was opened (see [resumesFollow]).
            if (latest?.first == chapter.url && record.hlc.deviceId == state?.deviceId) return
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
                    "SELECT id, openedAt FROM reading_history WHERE (novelId=? AND chapterId=?) OR " +
                        "(sourcePackage=? AND novelUrl=? AND chapterUrl=? AND (novelId=? OR novelId IS NULL) " +
                        "AND (chapterId IS NULL OR NOT EXISTS (SELECT 1 FROM chapters WHERE id=reading_history.chapterId)) " +
                        "AND (SELECT COUNT(*) FROM chapters WHERE novelId=? AND url=?)=1 " +
                        "AND trim(chapterUrl)!='' AND substr(ltrim(chapterUrl),1,1)!='#' " +
                        "AND NOT EXISTS (SELECT 1 FROM chapter_addresses a WHERE a.sourceId=? AND a.novelUrl=? " +
                        "AND a.book=0 AND a.url=? AND (a.permanent IS NOT NULL OR a.doubted OR a.verifying))) " +
                        "ORDER BY (chapterId IS ?) DESC, openedAt DESC, id DESC LIMIT 1",
                    listOf(novelRow, chapter.localId, sourcePackage, novel.url, chapter.url, novelRow, novelRow,
                        chapter.url, novel.sourceId, novel.url, chapter.url, chapter.localId),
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
                            "chapterName = ?, chapterNumber = ?, openedAt = ?, chapterId = ?, chapterUrl = ? WHERE id = ?",
                        listOf(novelRow, novel.title, novel.thumbnailUrl, chapterName, chapter.rawChapterNumber, resumeAt,
                            chapter.localId, chapter.url, existing.first),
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
                    "chapterUrl, chapterName, chapterNumber, openedAt, chapterId) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                listOf(
                    sourcePackage, novelRow, novel.url, novel.title, novel.thumbnailUrl,
                    chapter.url, chapterName, chapter.rawChapterNumber, openedAt, chapter.localId,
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

        const val NOVEL = "novel"
        private const val CATEGORY = "category"
        const val CHAPTER = "chapter"

        /** The novel of the row has a chapter to resume it at. */
        const val RESUME = "resume"

        /** One-shot upgrade note to apply previously stored progress and resumes on upgraded installs. */
        private const val UPGRADE = "upgrade"
        private const val RECONCILE = "reconcile"

        // What a note says of a novel's row.
        const val MEMBERSHIP = "membership"
        private const val IN_CATEGORY = "category"
        private const val RATING = "rating"
        private const val OVERRIDES = "overrides"

        /** The novel is in the library and sync has not weighed its row yet. */
        const val ENTERED = "entered"

        /** A novel in the library is gone from this row: the note names it. */
        private const val LEFT = "left"

        // Of a category's row: made, changed or deleted.
        private const val CHANGED = "changed"

        // Of a chapter's row: its read state changed, or it is a row sync has not seen.
        const val READ = "read"
        private const val NEW = "new"
        private const val LABEL = "label"

        /** Durable bulk read/unread action tables managed by [LibrarySyncSchema]. */
        const val MARK_ACTIONS = "sync_mark_actions"
        const val MARK_ACTION_CHAPTERS = "sync_mark_action_chapters"
        const val REMOVED_NOVELS = "sync_removed_novels"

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

        /** Of a novel: the account holds something under the numbers that earlier versions gave its chapters. */
        private const val NUMBERS = "numbers"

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

        /**
         * For each novel, by its sync id: up to when its openings have had their say, and the reopening of the
         * account's chapter that waits. Not synced, and gone at sign-out.
         */
        private const val OPENINGS = "sync_openings"
        private const val OPENINGS_TABLE =
            "CREATE TABLE IF NOT EXISTS $OPENINGS (novelId TEXT PRIMARY KEY NOT NULL, settled INTEGER NOT NULL, " +
                "chapterUrl TEXT, reopenedAt INTEGER, knownRead INTEGER NOT NULL) WITHOUT ROWID"

        /** The time of what is from an unknown time, in every app: before all that has one, and not before the service takes it. */
        private const val UNDATED = EARLIEST_FIRST_READ

        /** One row: the last time this device was signed out. It outlasts the sign-in after it. */
        private const val SIGNED_OUT = "sync_signed_out"
        private const val OPEN_MOVES = "sync_open_moves"
        private const val OPEN_MOVES_TABLE =
            "CREATE TABLE IF NOT EXISTS $OPEN_MOVES (position INTEGER PRIMARY KEY NOT NULL, previousHidden TEXT)"

        /** For each row of History: whether the chapter showed as finished when it was opened. */
        private const val KNOWN_READ = "sync_known_read"
        private const val KNOWN_READ_TABLE =
            "CREATE TABLE IF NOT EXISTS $KNOWN_READ (historyId INTEGER PRIMARY KEY NOT NULL, openedAt INTEGER NOT NULL, read INTEGER NOT NULL)"

        /** The same of `reading_history h`, and null where it was not noted. */
        private const val KNOWN_THEN = "(SELECT k.read FROM $KNOWN_READ k WHERE k.historyId = h.id AND k.openedAt = h.openedAt)"

        /**
         * When the reader last moved in a chapter while its book was outside the library, signed in and not in incognito, or
         * in the library when the book left before that was collected.
         */
        private const val PLACES_OUTSIDE = "sync_places_outside"
        private const val PLACES_OUTSIDE_TABLE =
            "CREATE TABLE IF NOT EXISTS $PLACES_OUTSIDE (chapterId INTEGER PRIMARY KEY NOT NULL, at INTEGER NOT NULL)"

        /** When the reader marked a chapter unread that is unread since. Noted signed out too, where `read_requests` has nothing. */
        private const val UNREAD_HERE = "sync_unread_here"
        private const val UNREAD_HERE_TABLE =
            "CREATE TABLE IF NOT EXISTS $UNREAD_HERE (chapterId INTEGER PRIMARY KEY NOT NULL, at INTEGER NOT NULL)"
        private const val SIGNED_OUT_TABLE =
            "CREATE TABLE IF NOT EXISTS $SIGNED_OUT (id INTEGER PRIMARY KEY NOT NULL, since INTEGER NOT NULL, until INTEGER, seen INTEGER NOT NULL DEFAULT 0)"

        /** What [Pass.chapterRow] reads, of `chapters c`. */
        private const val CHAPTER_COLUMNS = "c.id, c.url, c.read, c.firstReadAt, c.name, c.chapterNumber, c.readProgress, c.novelId, " +
            OLD_READING_PLACE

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

        private fun hasTable(sql: SyncSql, name: String): Boolean =
            sql.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?", listOf(name)) { it }.isNotEmpty()

        internal data class ReturningCategory(val hiddenId: Long? = null, val waiting: Boolean = false)

        /**
         * A removed book may have no local row. Browse and imports need its privacy
         * before the first write, even offline. Preserve an explicit local move.
         * As in finishMissingCategories, only an unfinished pull can still supply a missing ID.
         */
        internal fun returningCategory(
            sql: SyncSql, sourceId: Long, url: String, restoring: Boolean = false,
        ): ReturningCategory {
            val wire = wireSource(sourceId, url) ?: return ReturningCategory()
            if (!hasTable(sql, "sync_category_rows")) return ReturningCategory()
            // A missing row needs protection even if the last sign-out snapshot
            // still has the book in the library. Existing rows can have explicit
            // moves of their own. An older backup, however, cannot undo hiding.
            val books = if (hasTable(sql, "saved_sync_novels")) "saved_sync_novels" else "sync_novels"
            return sql.query(
                "SELECT c.id, c.isHidden, st.fullResync OR st.scanDirty " +
                    "FROM $books s LEFT JOIN sync_state st ON st.id = 1 " +
                    "LEFT JOIN sync_category_rows m ON m.id = s.categoryId LEFT JOIN categories c ON c.id = m.localId " +
                    "LEFT JOIN novels n ON n.sourceId = ? AND n.url = s.url " +
                    "WHERE s.id = ? AND s.categoryId IS NOT NULL AND (? OR n.id IS NULL OR " +
                    "(st.id IS NOT NULL AND n.favorite = 0 AND (s.inLibrary = 0 OR c.id IS NULL) AND NOT EXISTS " +
                    "(SELECT 1 FROM sync_changes WHERE kind = '$NOVEL' AND field = '$IN_CATEGORY' AND localId = n.id)))",
                listOf(sourceId, SyncIds.novelId(wire, url), if (restoring) 1L else 0L),
            ) {
                ReturningCategory(
                    hiddenId = if (it.long(1) == 1L) it.long(0) else null,
                    waiting = it.long(0) == null && it.long(2) == 1L,
                )
            }.firstOrNull() ?: ReturningCategory()
        }

        /** Restore return history only from records belonging to this installation and account. */
        internal fun rememberRemovedNovels(sql: SyncSql) {
            sql.execute(
                "INSERT OR IGNORE INTO $REMOVED_NOVELS (novelId, syncId) " +
                    "SELECT n.id, s.id FROM sync_novels s JOIN novels n ON n.url = s.url " +
                    "AND n.sourceId = CASE WHEN s.sourceId = ${LocalBooks.SOURCE_ID} THEN $LOCAL_SOURCE_ID ELSE s.sourceId END " +
                    "WHERE s.inLibrary = 0 OR n.favorite = 0",
            )
        }

        /** Upgrade only an installed mirror. The first sync still owns initial capture. */
        internal fun upgradeCaptureIfPresent(sql: SyncSql) {
            if (triggers(sql).isNotEmpty()) LibraryMirror().install(sql)
        }

        internal fun hasMarkActionsTable(sql: SyncSql): Boolean = hasTable(sql, MARK_ACTIONS)
        internal fun hasRemovedNovelsTable(sql: SyncSql): Boolean = hasTable(sql, REMOVED_NOVELS)

        /** Current max `sync_changes.id` (0 if sync tables are absent or empty). */
        internal fun maxChangeId(sql: SyncSql): Long {
            if (!hasTable(sql, "sync_changes")) return 0L
            return sql.query("SELECT COALESCE(MAX(id), 0) FROM sync_changes") { it.long(0)!! }.single()
        }

        /** Remove the previous owners before recording a newer manual or automatic mark. */
        internal fun supersedeMarkActions(sql: SyncSql, chapterIds: Collection<Long>) {
            if (chapterIds.isEmpty() || !hasMarkActionsTable(sql)) return
            for (chunk in chapterIds.chunked(MAX_ARGUMENTS)) {
                sql.execute(
                    "DELETE FROM $MARK_ACTION_CHAPTERS WHERE chapterId IN (${chunk.joinToString { "?" }})",
                    chunk,
                )
            }
            sql.execute(
                "DELETE FROM $MARK_ACTIONS WHERE NOT EXISTS " +
                    "(SELECT 1 FROM $MARK_ACTION_CHAPTERS c WHERE c.actionId = $MARK_ACTIONS.id)",
            )
        }

        /** In the note of a place that a backup brought. */
        private const val RESTORED = 0L

        /** A backup changed the place in the chapters in rows [chapterIds]. Nobody read there, so a book outside the library keeps no time for it. */
        internal fun placesRestored(sql: SyncSql, chapterIds: Collection<Long>) {
            for (chunk in chapterIds.chunked(MAX_ARGUMENTS)) {
                val rows = chunk.joinToString { "?" }
                if (hasTable(sql, PLACES_OUTSIDE)) sql.execute("DELETE FROM $PLACES_OUTSIDE WHERE chapterId IN ($rows)", chunk)
                if (hasTable(sql, "sync_changes")) sql.execute(
                    "UPDATE sync_changes SET sourceId = $RESTORED WHERE kind = '$CHAPTER' AND field = '$PROGRESS' AND localId IN ($rows)", chunk,
                )
            }
        }

        private fun SyncClock.monotonicAt(at: Long): Long? =
            monotonicMillis()?.let { it - (wallMillis() - at).coerceAtLeast(0) }

        // Fixed widths let SQLite compare pending reservations in clock order.
        private fun Hlc.requestKey() = "${wallMillis.toString().padStart(19, '0')}:${counter.toString().padStart(5, '0')}:$deviceId"

        // Reserve once with the tap. Advancing lastQueued here would also advance older
        // progress notes still waiting for collection. Each member keeps the reservation
        // until it is queued, including a tail collected after a restart or feature loss.
        private fun reserveRequestStamp(
            sql: SyncSql, state: SyncState, chapterIds: List<Long>, at: Long, clock: SyncClock, anchor: MonotonicAnchor?,
        ) {
            val wall = state.time(at, clock.monotonicAt(at), clock.generation(), anchor)
            // A tap prepared before the latest clock sample predates its new bounds.
            // If the wall clock itself went backwards, the earlier bounds still apply.
            val sampledAt = state.wallAtServerTime
            val now = clock.wallMillis()
            val delayed = at < now && (sampledAt == null || now >= sampledAt)
            val first = Hlc.stamp(
                wall, state.deviceId,
                state.floor?.takeUnless { delayed && sampledAt != null && at < sampledAt && it.wallMillis > wall },
                state.lastQueued?.takeUnless { delayed && it.wallMillis > wall },
            )
            // A waiting request can break a tie, never set the wall clock. A delayed
            // action must not inherit a tap made after it, even within the same tick.
            val pending = sql.query(
                "SELECT MAX(r.requestHlc) FROM $READ_REQUESTS r JOIN chapters c ON c.id = r.chapterId " +
                    "JOIN novels n ON n.id = c.novelId WHERE n.favorite = 1 AND ${synced("n.")} " +
                    "AND r.onlyHere = 0 AND r.at > ? AND r.at <= ? AND r.requestHlc BETWEEN ? AND ?",
                listOf(
                    now - PlaceRule.KEEP_MILLIS, at, first.requestKey(),
                    first.copy(counter = Hlc.MAX_COUNTER).requestKey(),
                ),
            ) { it.text(0)?.let(::decodeHlc) }.single()
            val stamp = pending?.takeIf { it.deviceId == state.deviceId }?.after(state.deviceId)
                ?.takeIf { it.wallMillis == first.wallMillis } ?: first
            val encoded = stamp.requestKey()
            for (chunk in chapterIds.chunked(MAX_ARGUMENTS)) {
                sql.execute(
                    "UPDATE $READ_REQUESTS SET requestHlc = ? WHERE onlyHere = 0 AND chapterId IN (${chunk.joinToString { "?" }})",
                    listOf(encoded) + chunk,
                )
            }
        }

        /**
         * The latest explicit command owns its request, even if the visible mark
         * stayed the same. A repeated single replacing part of an uncollected list
         * takes that chapter with it, including any real change still owed.
         * Other small commands keep using the ordinary chapter notes and requests.
         */
        internal fun recordMarkAction(
            sql: SyncSql,
            novelLocalId: Long,
            read: Boolean,
            chapters: List<Pair<Long, Boolean>>,
            changeStartId: Long,
            changeEndId: Long,
            atMillis: Long? = null,
            clock: SyncClock = SyncClock.SYSTEM,
            anchor: MonotonicAnchor? = null,
        ) {
            if (chapters.isEmpty() || !hasMarkActionsTable(sql) || !hasTable(sql, "sync_state")) return
            val state = sql.syncState() ?: return
            val prior = HashMap<Long, Boolean>()
            val chapterIds = chapters.map { it.first }
            for (chunk in chapterIds.chunked(MAX_ARGUMENTS)) {
                sql.query(
                    "SELECT chapterId, changed FROM $MARK_ACTION_CHAPTERS WHERE chapterId IN (${chunk.joinToString { "?" }})",
                    chunk,
                ) { prior[it.long(0)!!] = it.long(1) != 0L }
            }
            if (prior.isNotEmpty()) supersedeMarkActions(sql, prior.keys)
            val novelId = sql.query(
                "SELECT sourceId, url FROM novels WHERE id = ? AND favorite = 1", listOf(novelLocalId),
            ) { row ->
                val url = SyncLimits.url(row.text(1)) ?: return@query null
                wireSource(row.long(0)!!, url)?.let { SyncIds.novelId(it, url) }
            }.firstOrNull() ?: return
            // A changed single already has its own read note. An unchanged one
            // taking over a list member needs an explicit owner for its new stamp.
            val owned = if (chapters.size >= ChapterMarks.MIN_LIST_SIZE) chapters else {
                chapters.filter { (id, changed) -> !changed && id in prior }
            }
            val at = atMillis ?: if (owned.isEmpty()) {
                sql.query("SELECT at FROM $READ_REQUESTS WHERE chapterId = ?", listOf(chapterIds.first())) { it.long(0)!! }.firstOrNull()
            } else null
            val tapTime = at ?: clock.wallMillis()
            if (changeStartId > 1L) {
                for (chunk in chapterIds.chunked(MAX_ARGUMENTS)) {
                    sql.query(
                        "SELECT DISTINCT localId FROM sync_changes WHERE kind = '$CHAPTER' AND field = '$READ' " +
                            "AND id < ? AND localId IN (${chunk.joinToString { "?" }})",
                        listOf(changeStartId) + chunk,
                    ) { prior[it.long(0)!!] = true }
                }
            }
            // A returning chapter can already show the requested flag even though
            // sync never saw it. Give that difference the same note as a local flip,
            // before choosing between a list, its peeled singles and the fallback.
            val unchanged = chapters.filterNot { it.second || prior[it.first] == true }.map { it.first }
            val urls = HashMap<Long, String>()
            for (chunk in unchanged.chunked(MAX_ARGUMENTS)) {
                sql.query("SELECT id, url FROM chapters WHERE id IN (${chunk.joinToString { "?" }})", chunk) { row ->
                    syncedChapterUrl(row.text(1))?.let { urls[row.long(0)!!] = it }
                }
            }
            if (urls.isNotEmpty() && sql.hasChapterProtection()) {
                val book = ExchangeBook.read(sql, novelLocalId)
                urls.entries.removeAll { (id, url) -> book?.blocked(url, expected = id) != null }
            }
            val known = SyncRecords(sql).readChapterUrls(novelId, urls.values.toSet())
            val different = urls.filterValues { (it in known) != read }.keys
            for (chunk in different.chunked(MAX_ARGUMENTS)) {
                sql.execute(
                    "$NOTE SELECT '$CHAPTER', id, '$READ', ?, NULL, NULL FROM chapters WHERE id IN (${chunk.joinToString { "?" }})",
                    listOf(tapTime) + chunk,
                )
            }
            reserveRequestStamp(sql, state, chapterIds, tapTime, clock, anchor)
            if (owned.isEmpty()) return
            val through = if (different.isEmpty()) changeEndId else maxChangeId(sql)
            val epoch = state.currentEpoch()
            val readFlag = if (read) 1L else 0L
            sql.execute(
                "INSERT INTO $MARK_ACTIONS (novelLocalId, read, at, epoch, changeStartId, changeEndId) " +
                    "VALUES (?, ?, ?, ?, ?, ?)",
                listOf(novelLocalId, readFlag, tapTime, epoch, changeStartId, through),
            )
            val actionId = sql.query("SELECT last_insert_rowid()") { it.long(0)!! }.single()
            for (chunk in owned.chunked(300)) {
                val placeholders = chunk.joinToString(",") { "(?, ?, ?)" }
                val args = ArrayList<Any?>(chunk.size * 3)
                for ((chapterId, changed) in chunk) {
                    val effectiveChanged = changed || prior[chapterId] == true || chapterId in different
                    args += actionId
                    args += chapterId
                    args += if (effectiveChanged) 1L else 0L
                }
                sql.execute(
                    "INSERT OR REPLACE INTO $MARK_ACTION_CHAPTERS (actionId, chapterId, changed) VALUES $placeholders",
                    args,
                )
            }
        }

        private const val CHANGES_INDEX = "CREATE INDEX IF NOT EXISTS index_sync_changes_row ON sync_changes (kind, localId, field)"
        /** A version with these triggers noted all of what was read. */
        private val SENDS_WHAT_WAS_READ = listOf("chapter_label", "chapter_progress", "chapter_opened").map { PREFIX + it }
        private const val NOTE = "INSERT INTO sync_changes (kind, localId, field, at, sourceId, url)"

        /**
         * When the reader last did something to the chapters in [rows], by row and address, before they get other
         * addresses: as sync holds it, as it waits to be sent, and as it is noted here. One nobody touched is left out.
         * What sync holds counts only where the row says it too: it can be later than what waits here, or of a book that was
         * not in the library, and is weighed after the move then. Notes after [through] are the mirror's own: no reader did it.
         */
        fun decisions(
            sql: SyncSql, novelLocalId: Long, sourceId: Long, novelUrl: String, rows: Map<Long, String>, through: Long = Long.MAX_VALUE,
        ): Map<Long, SourceChapters.Decision> {
            val wire = wireSource(sourceId, novelUrl) ?: return emptyMap()
            if (rows.isEmpty() || SyncLimits.url(novelUrl) == null || !hasTable(sql, "sync_changes") || !hasTable(sql, "sync_chapter_states")) return emptyMap()
            val novelId = SyncIds.novelId(wire, novelUrl)
            val sources = SourceChapters(sql)
            val records = SyncRecords(sql)
            val state = sql.syncState()
            val listed = rows.entries.filter { syncedChapterUrl(it.value) != null }.associate { it.value to it.key }
            val waiting = records.queuedChapters(novelId, listed.keys).groupBy { it.first.chapterUrl }
            val here = HashMap<Long, SourceChapters.Decision>()
            sql.query(
                "SELECT localId, field = '$PROGRESS', MAX(at) FROM (SELECT localId, field, at FROM sync_changes WHERE kind = '$CHAPTER' AND field IN ('$READ', '$PROGRESS') AND id <= ? " +
                    "UNION ALL SELECT r.chapterId, '$READ', r.at FROM $READ_REQUESTS r JOIN chapters q ON q.id = r.chapterId AND q.read = r.read WHERE r.onlyHere = 0) " +
                    "JOIN chapters c ON c.id = localId WHERE c.novelId = ? GROUP BY 1, 2", listOf(through, novelLocalId),
            ) { Triple(it.long(0)!!, it.long(1) == 1L, Hlc(state?.time(it.long(2)!!) ?: it.long(2)!!, 0, state?.deviceId.orEmpty())) }.forEach { (row, place, at) ->
                val noted = SourceChapters.Decision(at.takeUnless { place }, at.takeIf { place }, "")
                here[row] = here[row]?.with(noted) ?: noted
            }
            val now = sql.query("SELECT id, read, readProgress FROM chapters WHERE novelId = ?", listOf(novelLocalId)) {
                it.long(0)!! to ((it.long(1) == 1L) to (it.double(2) ?: 0.0))
            }.toMap()
            return rows.mapNotNull { (row, url) ->
                fun isOfAnother(title: String?, hlc: Hlc) = sources.isOfAnother(novelLocalId, row, title, hlc)
                val before = sources.decision(novelLocalId, row)
                val own = records.chapterState(SyncIds.chapterId(novelId, url))?.takeUnless { isOfAnother(it.chapterTitle, it.hlc) }
                // Not sent from there yet: other devices still know it by the address before that.
                var known = SourceChapters.Decision(before?.mark, before?.place, if (own != null || before == null) url else before.url)
                here[row]?.let { known = known.with(it) }
                for ((edit, hlc) in waiting[url].orEmpty()) if (!isOfAnother(edit.chapterTitle, hlc)) {
                    // One that says all there is to say has "unread" in it also for a chapter nobody read.
                    val marked = edit.read != null && (edit.read!!.read || edit.firstReadAt != null || edit.progress == null || own?.read == true)
                    known = known.with(SourceChapters.Decision(hlc.takeIf { marked }, hlc.takeIf { edit.progress != null }, url))
                }
                own?.let { record ->
                    val held = sources.decisionOf(record)
                    val (read, place) = now[row] ?: return@let
                    val said = record.progress?.fraction ?: 0.0
                    if ((held.mark == null || record.read == read) && (held.place == null || abs(said - place) < 1e-6)) known = known.with(held)
                    // It says something else. What is here is later in one of the two, or this device has yet to follow it.
                    else known = known.with(SourceChapters.Decision(
                        held.mark.takeIf { record.read == read && known.place?.let { record.hlc < it } == true },
                        held.place.takeIf { abs(said - place) < 1e-6 && known.mark?.let { record.hlc < it } == true }, url,
                    ))
                }
                if (known.mark == null && known.place == null) null else row to known
            }.toMap()
        }

        /** See [SyncRecords.withdraw]. [moving] has the old address of each row, [now] what the new file makes of those it has. */
        fun withdraw(sql: SyncSql, novelLocalId: Long, sourceId: Long, novelUrl: String, moving: Map<Long, String>, now: Map<Long, ChapterMark>) {
            val wire = wireSource(sourceId, novelUrl) ?: return
            if (moving.isEmpty() || SyncLimits.url(novelUrl) == null || !hasTable(sql, "sync_outbox")) return
            val rows = moving.entries.filter { syncedChapterUrl(it.value) != null }.associate { it.value to it.key }
            val sources = SourceChapters(sql)
            SyncRecords(sql).withdraw(SyncIds.novelId(wire, novelUrl), rows.keys) { url, title ->
                val row = rows.getValue(url)
                // From a push that was refused after its chapter had left this address: it must not get the title of this one.
                now[row]?.let { if (sources.isOfAnother(novelLocalId, row, title, null)) ChapterMark(it.chapterUrl, title) else it }
            }
        }

        /** Has what the account holds of the [novel] under old chapter numbers read by the next sync, if it is one that syncs. */
        fun numbersToRead(sql: SyncSql, novel: Long) {
            if (hasTable(sql, "sync_changes")) sql.execute(
                "$NOTE SELECT '$NOVEL', n.id, '$NUMBERS', $NOW, NULL, NULL FROM novels n WHERE n.id = ? AND n.favorite = 1 AND ${synced("n.")} " +
                    "AND NOT EXISTS (SELECT 1 FROM sync_changes WHERE kind = '$NOVEL' AND localId = n.id AND field = '$NUMBERS')", listOf(novel),
            )
        }

        /** What is kept for sync by the address of a chapter. [moves] is from old to new, and no new one is among the old. */
        fun addressesFollow(sql: SyncSql, novelLocalId: Long, sourceId: Long, novelUrl: String, moves: Map<String, String>) {
            fun update(table: String, column: String, id: Any) {
                if (hasTable(sql, table)) for ((old, new) in moves) sql.execute(
                    "UPDATE OR REPLACE $table SET chapterUrl = ? WHERE $column = ? AND chapterUrl = ?", listOf(new, id, old),
                )
            }
            update(MIRRORED_RESUMES, "novelId", novelLocalId)
            update("sync_removed_places", "novelId", novelLocalId)
            if (SyncLimits.url(novelUrl) != null) wireSource(sourceId, novelUrl)?.let { update(OPENINGS, "novelId", SyncIds.novelId(it, novelUrl)) }
            if (!hasTable(sql, "sync_changes")) return
            // Notes of chapters opened.
            sql.query("SELECT id, url FROM sync_changes WHERE kind = '$RESUME' AND localId = ? AND url IS NOT NULL", listOf(novelLocalId)) {
                it.long(0)!! to it.text(1)!!
            }.forEach { (id, url) -> moves[url]?.let { sql.execute("UPDATE sync_changes SET url = ? WHERE id = ?", listOf(it, id)) } }
        }

        /** What [write] changes in chapters is no news for sync. */
        fun unnoticed(sql: SyncSql, write: () -> Unit) {
            val last = maxChangeId(sql)
            write()
            if (hasTable(sql, "sync_changes")) sql.execute("DELETE FROM sync_changes WHERE kind = '$CHAPTER' AND id > ?", listOf(last))
        }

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

        /** Updates existing private triggers in place (e.g. dropping legacy `sync_private_mark`) without creating them on installs that never used Incognito. */
        internal fun upgradePrivateTriggersIfPresent(sql: SyncSql) {
            if (triggers(sql, PRIVATE_PREFIX).isNotEmpty()) replaceTriggers(sql, PRIVATE_PREFIX, PRIVATE_TRIGGERS)
        }

        private fun triggers(sql: SyncSql, prefix: String = PREFIX): Map<String, String?> = sql.query(
            "SELECT name, sql FROM sqlite_master WHERE type = 'trigger' AND substr(name, 1, ${prefix.length}) = '$prefix'",
        ) { it.text(0)!! to it.text(1) }.toMap()

        /** The library goes to another account: what this device had said and heard in the last one counts for nothing there. */
        internal fun forgetAccount(sql: SyncSql) {
            for (table in listOf(OPENINGS, SIGNED_OUT, PLACES_OUTSIDE, UNREAD_HERE, SourceChapters.TAKEN_BACK)) if (hasTable(sql, table)) sql.execute("DELETE FROM $table")
            SourceChapters.forgetDecisions(sql)
        }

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
        private val OF_OTHER_NOVEL =
            "EXISTS (SELECT 1 FROM novels WHERE id = NEW.novelId AND favorite = 0 AND ${synced()})"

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
                "WHEN (OLD.read != NEW.read OR OLD.firstReadAt IS NOT NEW.firstReadAt) AND $OF_LIBRARY_NOVEL " +
                "BEGIN ${note(CHAPTER, "NEW.id", READ)} END",
            // Marked again where everybody may know, also when that changed nothing in the row.
            "chapter_released" to "AFTER UPDATE OF onlyHere ON $READ_REQUESTS WHEN OLD.onlyHere > 0 AND NEW.onlyHere = 0 " +
                "BEGIN ${note(CHAPTER, "NEW.chapterId", READ)} END",
            // Reading in incognito saves the place on the device only.
            "chapter_progress" to "AFTER UPDATE OF readProgress ON chapters " +
                "WHEN OLD.readProgress != NEW.readProgress AND $OF_LIBRARY_NOVEL AND $NOT_INCOGNITO " +
                "BEGIN DELETE FROM sync_changes WHERE kind = '$CHAPTER' AND localId = NEW.id AND field = '$PROGRESS'; " +
                "${note(CHAPTER, "NEW.id", PROGRESS)} END",
            // Of a book outside the library sync has no use for a place, until the book comes in. See [Pass.keepMoved].
            "chapter_place_outside" to "AFTER UPDATE OF readProgress ON chapters WHEN OLD.readProgress != NEW.readProgress " +
                "AND NEW.readProgress > 0 AND $OF_OTHER_NOVEL AND $NOT_INCOGNITO " +
                "BEGIN DELETE FROM $PLACES_OUTSIDE WHERE chapterId = NEW.id; INSERT INTO $PLACES_OUTSIDE (chapterId, at) VALUES (NEW.id, $NOW); END",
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
                "BEGIN UPDATE $MIRRORED_RESUMES SET chapterUrl = NEW.url WHERE novelId = NEW.novelId AND chapterUrl = OLD.url " +
                "AND OLD.novelId=NEW.novelId AND NOT EXISTS (SELECT 1 FROM chapters c WHERE c.novelId=NEW.novelId " +
                "AND c.id!=NEW.id AND c.url IN (OLD.url,NEW.url)); " +
                "${note(CHAPTER, "NEW.id", NEW, "NULL, CASE WHEN OLD.novelId = NEW.novelId THEN OLD.url END")} END",
            // As [PlaceRule.moved] has it. Manual read marks apply in Incognito too; private progress does not.
            "place_reached" to "AFTER UPDATE OF readProgress, read ON chapters " +
                "WHEN (OLD.read != NEW.read OR (OLD.readProgress != NEW.readProgress AND $NOT_INCOGNITO)) " +
                "BEGIN DELETE FROM $KEPT_PLACES WHERE chapterId = NEW.id AND CASE WHEN fraction IS NULL " +
                "THEN NEW.read = 0 OR NEW.readProgress >= 1 " +
                "ELSE NEW.read = 1 OR fraction >= 1 OR fraction - (CASE WHEN NEW.read = 0 AND NEW.readProgress >= 1 THEN 0.0 ELSE NEW.readProgress END) < ${PlaceRule.FURTHER - PlaceRule.ROUNDING} END; END",
        ).mapKeys { PREFIX + it.key }

        /** `onlyHere` of a mark that gave the chapter its first read: the time of that stays here with it. */
        const val ONLY_HERE_DATED = 2

        /**
         * What a chapter was when it was opened, also of a book outside the library: one may be added later, and sync marks
         * its chapters only then. These notes go on while signed out, for the same reason: signing in marks them.
         */
        private val KNOWN_TRIGGERS: Map<String, String> = mapOf(
            "${KNOWN_READ}_noted" to "AFTER INSERT ON reading_history BEGIN DELETE FROM $KNOWN_READ WHERE historyId = NEW.id; " +
                "INSERT INTO $KNOWN_READ (historyId, openedAt, read) SELECT NEW.id, NEW.openedAt, read FROM chapters " +
                "WHERE novelId = NEW.novelId AND url = NEW.chapterUrl ORDER BY id IS NEW.chapterId DESC LIMIT 1; END",
            "${KNOWN_READ}_gone" to "AFTER DELETE ON reading_history BEGIN DELETE FROM $KNOWN_READ WHERE historyId = OLD.id; END",
            "${KNOWN_READ}_over" to "AFTER UPDATE OF read ON chapters WHEN OLD.read != NEW.read BEGIN DELETE FROM $UNREAD_HERE WHERE chapterId = NEW.id; " +
                "INSERT INTO $UNREAD_HERE (chapterId, at) SELECT NEW.id, $NOW WHERE NEW.read = 0; END",
        )

        private const val PRIVATE_PREFIX = "sync_private_"

        /**
         * See [watchPrivately]. Keeps the progress guard as a second lock behind the reader while
         * Incognito is on, and clears legacy `onlyHere` rows when a chapter's read state is marked
         * by hand. No new `onlyHere` marks are created; existing rows from older versions remain protected.
         */
        val PRIVATE_TRIGGERS: Map<String, String> = linkedMapOf(
            "place" to "AFTER UPDATE OF readProgress ON chapters WHEN OLD.readProgress != NEW.readProgress AND NOT $NOT_INCOGNITO " +
                "BEGIN INSERT OR IGNORE INTO $INCOGNITO_PROGRESS (chapterId) VALUES (NEW.id); END",
            "place_over" to "AFTER UPDATE OF readProgress ON chapters WHEN OLD.readProgress != NEW.readProgress AND $NOT_INCOGNITO " +
                "BEGIN DELETE FROM $INCOGNITO_PROGRESS WHERE chapterId = NEW.id; END",
            // Any manual mark takes the place of a legacy private or asked mark (including in Incognito).
            // The time of a legacy private first read goes with it.
            "mark_over" to "AFTER UPDATE OF read ON chapters WHEN OLD.read != NEW.read " +
                "BEGIN UPDATE chapters SET firstReadAt = CASE WHEN NEW.read = 1 THEN $NOW END WHERE id = NEW.id " +
                "AND NEW.firstReadAt IS OLD.firstReadAt AND EXISTS " +
                "(SELECT 1 FROM $READ_REQUESTS WHERE chapterId = NEW.id AND onlyHere = $ONLY_HERE_DATED); " +
                "DELETE FROM $READ_REQUESTS WHERE chapterId = NEW.id AND read != NEW.read; END",
            // Pages that count as read only because the reader was past them: not once nothing else of the book is read.
            "passed_over" to "AFTER UPDATE OF read ON chapters WHEN OLD.read = 1 AND NEW.read = 0 " +
                // Runs for each row of a long list: it stops at the first page that was really read, by the index of (novelId, read).
                "AND NOT EXISTS (SELECT 1 FROM chapters c WHERE c.novelId = NEW.novelId AND c.read = 1 " +
                "AND NOT EXISTS (SELECT 1 FROM $READ_REQUESTS r WHERE r.chapterId = c.id AND r.at = $PASSED AND r.onlyHere > 0)) " +
                "BEGIN UPDATE chapters SET read = 0 WHERE novelId = NEW.novelId AND read = 1; END",
        ).mapKeys { PRIVATE_PREFIX + it.key }

        private fun earliest(a: Long?, b: Long?): Long? = if (a == null || (b != null && b < a)) b else a

        /**
         * Picks one `firstReadAt` (or null) for a `read = true` whole-list batch maximizing how
         * many [candidates] satisfy `earliest(candidate.earliest, batchFirstReadAt) == candidate.desired`,
         * in O(N log N) time. Prefers a non-null date on ties.
         */
        private fun <T> chooseBatchFirstReadAt(candidates: List<BatchFirstReadCandidate<T>>): Long? {
            if (candidates.isEmpty()) return null
            var nullOnlyCount = 0
            val needsFreq = LinkedHashMap<Long, Int>()
            val existingEarliest = ArrayList<Long>()
            for (c in candidates) {
                when {
                    c.desired == null -> nullOnlyCount++
                    c.needsFirstRead != null -> needsFreq[c.needsFirstRead] = (needsFreq[c.needsFirstRead] ?: 0) + 1
                    c.earliest != null -> existingEarliest += c.earliest
                }
            }
            existingEarliest.sort()
            var bestDate: Long? = null
            var bestCount = nullOnlyCount + existingEarliest.size
            for ((date, freq) in needsFreq) {
                val count = freq + upperBound(existingEarliest, date)
                if (count > bestCount || (count == bestCount && bestDate == null)) {
                    bestCount = count
                    bestDate = date
                }
            }
            return bestDate
        }

        private fun upperBound(sorted: List<Long>, value: Long): Int {
            var lo = 0
            var hi = sorted.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (sorted[mid] <= value) lo = mid + 1 else hi = mid
            }
            return lo
        }
    }
}
