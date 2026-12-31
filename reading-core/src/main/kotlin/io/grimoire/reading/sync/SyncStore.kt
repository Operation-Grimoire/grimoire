package io.grimoire.reading.sync

/**
 * What a device remembers between syncs. One row; it belongs to one account, and
 * edits queued under it are never sent for another.
 */
data class SyncState(
    val account: String,
    val deviceId: String,

    /** Opaque. Null before the first pull and after the service refused the old one. */
    val cursor: String? = null,

    /**
     * A pull of every record is under way. It is kept with the cursor so that a
     * restart continues it. When it ends, every confirmed record it did not return
     * was deleted on the service and is removed here.
     */
    val fullResync: Boolean = true,

    /** Counts full pulls. Each stored record carries the value it was stored under. */
    val generation: Long = 1,

    /** The newest stamp the service has accepted that this device has seen. */
    val floor: Hlc? = null,

    /** The stamp of the edit queued last. */
    val lastQueued: Hlc? = null,

    /** The newest of this device's own stamps that the service took. */
    val accepted: Hlc? = null,

    /** The service's time in its latest response, and this device's wall clock then. */
    val serverTime: Long? = null,
    val wallAtServerTime: Long? = null,

    /** Optional features last advertised by the service for this account. Cleared on sign-out. */
    val features: SyncFeatures = SyncFeatures(),

    /** True once [SyncEngine.seedExtensionsAfterPull] has completed its initial upload for this account. */
    val extensionsSeeded: Boolean = false,

    /**
     * True while an initial upload attempt started by [SyncEngine.seedExtensionsAfterPull] has
     * outstanding automatic edits awaiting answers. Cleared atomically when those edits finish
     * (setting [extensionsSeeded]) or when invalidated / discarded by `CURSOR_EXPIRED` (leaving
     * [extensionsSeeded] false).
     */
    val extensionsSeedInFlight: Boolean = false,

    /** This device's extension clock floor. Includes corrections reserved for dispatch, since an
     * unanswered corrected edit may already have been accepted when OFF discards its request.
     */
    val extensionsAccepted: Hlc? = null,

    /**
     * True after Desktop's Replace choice: suppresses both first upload and automatic missing-slot
     * fills for this account across restarts, service pauses, and forced pulls until the reader
     * turns local extension sync OFF and ON again.
     */
    val extensionsSeedSuppressed: Boolean = false,

    /**
     * Retained cursor from before a schema upgrade or expired-cursor reset, cleared once the first
     * page of the new scan commits its cursor so an epoch change still triggers `accountReset`.
     */
    val previousCursor: String? = null,

    /**
     * True when a previously settled device was scheduled for an upgrade full pull: after settling
     * any unanswered push, the engine finishes the upgrade pull before sending unsent places or resumes.
     */
    val pullFirst: Boolean = false,

    /**
     * True after a chunk or page commits until the pull reaches its end. Missing records
     * may still arrive. With a null cursor, restarting this interrupted first page bumps
     * [generation] so deleted rows from its earlier chunks cannot survive the new scan.
     */
    val scanDirty: Boolean = false,

    /** The switch was on when the optional lane last queued work. Recover an interrupted OFF on open. */
    val extensionsActive: Boolean = false,
) {
    /** The service's time now, as far as this device can tell from its wall clock. */
    fun time(wallNow: Long): Long {
        val server = serverTime ?: return wallNow
        return server + (wallNow - (wallAtServerTime ?: return wallNow))
    }

    /**
     * The service's time now using the dual-clock anchor `(S, W, M)`:
     * `max(S + (wallNow - W), S + (monotonicNow - M))` while [anchor] matches this
     * state's `(S, W)`, [generation] matches, and [monotonicNow] has not reset.
     * Falls back to `S + (wallNow - W)` (or [wallNow] before any response) otherwise.
     */
    fun time(wallNow: Long, monotonicNow: Long?, generation: Long?, anchor: MonotonicAnchor?): Long {
        val server = serverTime ?: return wallNow
        val wallAt = wallAtServerTime ?: return wallNow
        val wallEstimate = server + (wallNow - wallAt)
        if (anchor == null || monotonicNow == null) return wallEstimate
        if (anchor.serverTime != server || anchor.wallAtServerTime != wallAt) return wallEstimate
        if (anchor.generation != generation) return wallEstimate
        val elapsed = monotonicNow - anchor.monotonicAtServerTime
        if (elapsed < 0) return wallEstimate
        return maxOf(wallEstimate, server + elapsed)
    }

    /** The service's time now from [clock] and an optional in-memory [anchor]. */
    fun time(clock: SyncClock, anchor: MonotonicAnchor? = null): Long =
        time(clock.wallMillis(), clock.monotonicMillis(), clock.generation(), anchor)

    /** Current cursor epoch (from [cursor], or [previousCursor] while a scan is starting), or null. */
    fun currentEpoch(): String? = cursorEpoch(cursor ?: previousCursor)?.toString()
}

/** An edit waiting to be sent. */
data class QueuedEdit(
    /** Its place in the queue; edits are sent in this order. */
    val position: Long,
    val edit: SyncEdit,
    val hlc: Hlc,

    /**
     * A stamp the edit was certainly made after: the newer of the latest service
     * time the device knew and the newest change it had seen, when it queued the
     * edit. Used to re-stamp an edit made with a wrong clock, so the edit stays
     * above every change it was made on top of. Null when the device had not yet
     * heard from the service.
     */
    val notBefore: Hlc?,

    /** The client token of the push this edit was sent in, until the outcome is known. */
    val batch: String? = null,

    /** Set when the service refused the edit. It is kept, and not sent again until retried. */
    val rejection: Rejection? = null,

    /** For [SyncEdit.PutChapterMarks]: send remaining chapters as single edits in this entry's place. */
    val fallback: Boolean = false,

    /** For [SyncEdit.PutChapterMarks] in fallback mode: 0-based start index of the in-flight slice. */
    val batchStart: Int = 0,

    /** For [SyncEdit.PutChapterMarks] in fallback mode: number of chapters in the in-flight slice (0 for a whole-list push). */
    val batchSize: Int = 0,

    /** Optional refusal detail (e.g. `"repos"` for the repository limit). */
    val rejectionDetail: String? = null,

    /** Optional refusal quota code (e.g. `"sources"` for the extension limit). */
    val rejectionQuotaCode: String? = null,

    /** Device wall-clock time when this edit was queued, used by extension `clock_ahead` estimation. */
    val queuedWallMillis: Long? = null,

    /**
     * For chapter-mark edits containing unchanged requests promoted from a bulk action: the cursor
     * epoch under which those requests were captured (`""` if captured before any cursor). Null
     * for ordinary genuine local edits. Cleared/stripped on a real epoch reset (`accountReset`).
     */
    val requestEpoch: String? = null,

    /**
     * Identifies which chapters in this edit are unchanged requests under [requestEpoch]: `"*"`
     * ([ALL_UNCHANGED_MASK]) when the entire edit is unchanged requests, or a compact 0-based
     * range list (e.g. `"0-4,7"`) for mixed [SyncEdit.PutChapterMarks] entries.
     */
    val unchangedIndices: String? = null,
)

/** Chapter awaiting post-pull reconciliation after a `pullNeeded` whole-list answer. */
data class PendingReconcileChapter(
    val chapterId: String,
    val novelId: String,
    val chapterUrl: String,
)

/** Sentinel for [QueuedEdit.unchangedIndices] when the entire edit consists of unchanged requests. */
const val ALL_UNCHANGED_MASK: String = "*"

/**
 * Storage for sync. [SqlSyncStore] is the one meant for the apps. A store holds no sync
 * logic. It reads and writes what it is told inside one transaction, and the engine
 * decides what to write.
 */
interface SyncStore {
    /** Runs [block] in one storage transaction. If it throws, nothing it wrote is kept. */
    suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T

    /** Check ownership after credentials have been acquired, without running mirror hooks on SQL stores. */
    suspend fun matchesSession(account: String, deviceId: String): Boolean =
        transaction { state()?.let { it.account == account && it.deviceId == deviceId } == true }

    /**
     * Atomically clears all sync state, queued edits, and stored records inside one
     * transaction (for sign-out or account reset).
     */
    suspend fun clear()
}

/** A record of the service as a store holds it, and the generation it was last confirmed under. */
class StoredRecord(val record: SyncRecord, val generation: Long)

interface SyncTransaction : ExtensionOutbox {
    suspend fun state(): SyncState?

    suspend fun saveState(state: SyncState)

    /** Appends an edit after every edit already queued, at a position above 0. */
    suspend fun enqueue(edit: SyncEdit, hlc: Hlc, notBefore: Hlc?): QueuedEdit

    /** Appends an edit recording [queuedWallMillis] when supported by the store. */
    suspend fun enqueue(edit: SyncEdit, hlc: Hlc, notBefore: Hlc?, queuedWallMillis: Long?): QueuedEdit =
        enqueue(edit, hlc, notBefore)

    /** Appends an edit with optional [queuedWallMillis] and unchanged-request epoch metadata. */
    suspend fun enqueue(
        edit: SyncEdit,
        hlc: Hlc,
        notBefore: Hlc?,
        queuedWallMillis: Long?,
        requestEpoch: String?,
        unchangedIndices: String?,
    ): QueuedEdit {
        val base = enqueue(edit, hlc, notBefore, queuedWallMillis)
        if (requestEpoch == null && unchangedIndices == null) return base
        val tagged = base.copy(requestEpoch = requestEpoch, unchangedIndices = unchangedIndices)
        replace(tagged)
        return tagged
    }

    /** Highest `position` currently in the outbox, or 0 when empty. */
    suspend fun maxOutboxPosition(): Long {
        var max = 0L
        var after = 0L
        while (true) {
            val page = queued(after, 200)
            if (page.isEmpty()) return max
            max = page.last().position
            after = max
        }
    }

    /** Before freezing a request, hold unsafe edits. Return true to select again. */
    suspend fun recheckChapters(entries: List<QueuedEdit>): Boolean = false

    /** Asks a mirror, see [SyncMirror.looksFirst]. */
    suspend fun looksFirst(edit: SyncEdit): Boolean = false

    /** Tells a mirror of a refused file, see [SyncMirror.fileRefused]. */
    suspend fun fileRefused(refusal: BookFileRefusal, features: SyncFeatures) {}

    /** Drop old unchanged requests. Repeat the exact frozen push only if it contains an edit we must keep. */
    suspend fun dropPreResetRequests(newEpoch: String?) {
        fun QueuedEdit.expired() = requestEpoch != null && requestEpoch != newEpoch && unchangedIndices != null
        val replay = unanswered().mapNotNullTo(HashSet()) { entry ->
            if (!entry.expired()) return@mapNotNullTo entry.batch
            if (entry.unchangedIndices == ALL_UNCHANGED_MASK) return@mapNotNullTo null
            // A fallback token covers only its slice. A genuine edit in the tail has no token yet.
            if (entry.batchSize == 0 || entry.edit !is SyncEdit.PutChapterMarks) return@mapNotNullTo entry.batch
            val unchanged = decodeUnchangedMask(entry.unchangedIndices, entry.edit.chapters.size)
            entry.batch.takeIf { (entry.batchStart until entry.batchStart + entry.batchSize).any { it !in unchanged } }
        }
        val toDrop = ArrayList<Long>()
        val toReplace = ArrayList<QueuedEdit>()
        var after = 0L
        while (true) {
            val page = queued(after, 200)
            if (page.isEmpty()) break
            for (entry in page) {
                if (!entry.expired()) continue
                val mask = checkNotNull(entry.unchangedIndices)
                val repeat = entry.batch in replay
                if (repeat && entry.batchSize == 0) continue
                if (mask == ALL_UNCHANGED_MASK) {
                    toDrop += entry.position
                } else if (entry.edit is SyncEdit.PutChapterMarks) {
                    val frozen = if (repeat) entry.batchStart until entry.batchStart + entry.batchSize else IntRange.EMPTY
                    val dropSet = decodeUnchangedMask(mask, entry.edit.chapters.size) - frozen
                    if (dropSet.isEmpty()) continue
                    val kept = entry.edit.chapters.filterIndexed { i, _ -> i !in dropSet }
                    if (kept.isEmpty()) {
                        toDrop += entry.position
                    } else {
                        val remaining = remapUnchangedMaskAfterRemoval(mask, entry.edit.chapters.size, dropSet)
                        toReplace += entry.copy(
                            edit = entry.edit.copy(chapters = kept),
                            fallback = entry.fallback || kept.size < ChapterMarks.MIN_LIST_SIZE,
                            batch = entry.batch.takeIf { repeat },
                            batchSize = if (repeat) entry.batchSize else 0,
                            batchStart = if (repeat) entry.batchStart - dropSet.count { it < entry.batchStart } else 0,
                            requestEpoch = if (remaining == null) null else entry.requestEpoch,
                            unchangedIndices = remaining,
                        )
                    }
                }
            }
            after = page.last().position
        }
        if (toDrop.isNotEmpty()) dequeue(toDrop)
        for (updated in toReplace) replace(updated)
    }

    /** Library edits after [after], by position. See [queuedExtensions] for the independent extension queue. */
    suspend fun queued(after: Long, limit: Int): List<QueuedEdit>

    /** The first queued edits that have no rejection, by position. */
    suspend fun sendable(limit: Int): List<QueuedEdit>

    /** Compatibility alias. The engine calls [sendable] directly so a delegated store can hold back its queue. */
    suspend fun sendableLibrary(limit: Int): List<QueuedEdit> = sendable(limit)

    /** Every queued edit that was sent and not answered, by position: those of one push. */
    suspend fun unanswered(): List<QueuedEdit> {
        val found = ArrayList<QueuedEdit>()
        var after = 0L
        while (true) {
            val page = queued(after, 200)
            page.filterTo(found) { it.batch != null && it.rejection == null }
            after = page.lastOrNull()?.position ?: return found
        }
    }

    /** Compatibility alias. Store decorators should override [unanswered]. */
    suspend fun unansweredLibrary(): List<QueuedEdit> = unanswered()

    /** Every stored custom extension repository record. */
    suspend fun storedRepos(): List<SyncRecord.Repo> = emptyList()

    /** Every stored installed-extension record. */
    suspend fun storedSources(): List<SyncRecord.Source> = emptyList()

    /** Queued edits for one record after [after], by position. Excludes [SyncEdit.PutChapterMarks]. */
    suspend fun queuedFor(target: RecordRef, after: Long): List<QueuedEdit>

    /** Queued whole-list [SyncEdit.PutChapterMarks] entries for [novelId] after [after], by position. */
    suspend fun queuedChapterMarks(novelId: String, after: Long = 0): List<QueuedEdit> {
        val found = ArrayList<QueuedEdit>()
        var cursor = after
        while (true) {
            val page = queued(cursor, 200)
            page.filterTo(found) { (it.edit as? SyncEdit.PutChapterMarks)?.novelId == novelId }
            cursor = page.lastOrNull()?.position ?: return found
        }
    }

    /** Replaces the queued edit at the same position. */
    suspend fun replace(edit: QueuedEdit)

    suspend fun dequeue(positions: Collection<Long>)

    /**
     * Stores a record as the service returned it, over whatever is there, and marks
     * it confirmed under [generation]. A [SyncRecord.Deleted] for a repo or source
     * replaces its old payload and remains visible only to [stored], so first upload can
     * distinguish an undo from absence. Never called for other tombstones or [SyncRecord.Other].
     */
    suspend fun put(record: SyncRecord, generation: Long)

    /** The record as it is stored, or null. */
    suspend fun stored(ref: RecordRef): StoredRecord?

    /** The record was deleted on the service. Absent here is fine. */
    suspend fun remove(ref: RecordRef)

    /**
     * A whole-list chapter mark answer reported a chapter `absent` on the service when no
     * stored row existed in `sync_chapter_states`. Notifies any attached mirror so local
     * optimistic marks are reconciled while protecting private marks and newer waiting edits.
     */
    suspend fun chapterAbsent(novelId: String, chapterId: String, chapterUrl: String) {}

    /**
     * Re-projects a previously held chapter record after a `pullNeeded` whole-list settlement's
     * follow-up pull completed with no delta for this chapter. Never ends private marks.
     */
    suspend fun reconcileChapter(record: SyncRecord.ChapterState, generation: Long) = put(record, generation)

    /** Records chapters affected by a `pullNeeded` whole-list answer for post-pull reconciliation. */
    suspend fun addPendingReconcile(chapters: List<PendingReconcileChapter>) {}

    /** Removes chapters from post-pull reconciliation (after they arrived in a pull or were reconciled). */
    suspend fun removePendingReconcile(chapterIds: Collection<String>) {}

    /** Returns up to [limit] chapters awaiting post-pull reconciliation. */
    suspend fun pendingReconcile(limit: Int): List<PendingReconcileChapter> = emptyList()

    /** True when at least one chapter awaits post-pull reconciliation after a `pullNeeded` answer. */
    suspend fun hasPendingReconcile(): Boolean = pendingReconcile(1).isNotEmpty()

    /**
     * Runs [block] while treating the outbox entry at [position] as already being settled, so
     * a mirror projects stored answers during bounded intermediate settlement chunks before
     * the final chunk atomically dequeues [position] and advances the cursor.
     */
    suspend fun <T> withSettlingOutboxPosition(position: Long, block: suspend SyncTransaction.() -> T): T = block()

    /** The outbox position currently being settled in a bounded chunk, or null. */
    fun settlingOutboxPosition(): Long? = null

    /**
     * Ends a full pull: removes every confirmed record stored under an older
     * generation. A record never confirmed by the service stays; its edits are still
     * queued.
     */
    suspend fun removeOlderThan(generation: Long)

    /**
     * The service put the account's data back to an earlier state, and the first page of
     * it is about to be stored. Not called when a cursor was only too old.
     */
    suspend fun accountReset() {}

    /**
     * Called inside the final transaction of a pull once all pages are caught up (`upToDate`),
     * so a mirror can reconcile waiting edits (such as resumes) against the complete pulled state.
     */
    suspend fun pulled() {}

    /**
     * The account's hidden-categories lock as the service last returned it, or null. A
     * store that keeps no lock (one written before locks were synced) returns null and
     * ignores the writes below, so the engine never sends a lock from it.
     */
    suspend fun hiddenLock(): HiddenLockRecord? = null

    /** Stores the lock as the service returned it, over whatever is there. */
    suspend fun saveHiddenLock(record: HiddenLockRecord) {}

    /** The lock this device set that the service has not answered, or null. */
    suspend fun pendingHiddenLock(): PendingHiddenLock? = null

    /** Replaces the pending lock; null removes it. */
    suspend fun savePendingHiddenLock(pending: PendingHiddenLock?) {}
}

/**
 * Stamps [edit] and queues it. Call it in the transaction that makes the local
 * change, so the change and its queued edit are saved together. Returns null, and
 * queues nothing, when sync is not set up on this device.
 *
 * [wallNow] is the device's wall clock when the change was made. A first read
 * dated after the stamp is brought down to it: the device's clock ran ahead.
 */
suspend fun SyncTransaction.queue(edit: SyncEdit, wallNow: Long): QueuedEdit? =
    queue(edit, wallNow, monotonicNow = null, generation = null, anchor = null)

/**
 * Stamps [edit] using [clock] and an optional in-memory [anchor] `(M)` paired with
 * the persisted `(S, W)` anchor, then queues it. Returns null when sync is not set up.
 */
suspend fun SyncTransaction.queue(
    edit: SyncEdit,
    clock: SyncClock,
    anchor: MonotonicAnchor? = null,
): QueuedEdit? = queue(edit, clock.wallMillis(), clock.monotonicMillis(), clock.generation(), anchor)

/**
 * Stamps [edit] with dual-clock anchor `(S, W, M)` when [anchor] is valid and queues it.
 * Persists `notBefore = max(anchor.S, floor)` and never raises [SyncState.floor].
 */
suspend fun SyncTransaction.queue(
    edit: SyncEdit,
    wallNow: Long,
    monotonicNow: Long?,
    generation: Long?,
    anchor: MonotonicAnchor?,
): QueuedEdit? {
    val state = state() ?: return null
    val normalized = if (edit.isExtensionEdit) {
        if (edit.isAutomaticExtensionWrite && state.extensionsSeedSuppressed) return null
        validateAndNormalizeExtensionEdit(edit) ?: return null
    } else {
        edit
    }
    val toEnqueue = if (normalized is SyncEdit.PutRepo || normalized is SyncEdit.PutSource) {
        coalesceExtensionOutbox(normalized) ?: return null
    } else {
        normalized
    }
    val stamp = Hlc.stamp(state.time(wallNow, monotonicNow, generation, anchor), state.deviceId, state.floor, state.lastQueued)
    saveState(state.copy(lastQueued = stamp, extensionsActive = state.extensionsActive || toEnqueue.isExtensionEdit))
    // While nothing can be sent for a day, a chapter that is read on still waits as one edit.
    if (toEnqueue is SyncEdit.PutResume || (toEnqueue is SyncEdit.PutChapterState && toEnqueue.progress != null)) {
        dequeue(queuedFor(toEnqueue.target, 0).filter { it.batch == null && it.rejection == null && toEnqueue.replaces(it.edit) }.map { it.position })
    }
    return enqueue(toEnqueue.notAfter(stamp), stamp, Hlc.newest(state.serverTime?.let { Hlc(it, 0, "") }, state.floor), wallNow)
}

/**
 * Queues a read or unread mark for [chapters] of [novelId], choosing automatically between
 * single [SyncEdit.PutChapterState] edits and one or more whole-list [SyncEdit.PutChapterMarks]
 * entries:
 * - Returns empty when sync is not set up or no chapter has a valid URL.
 * - Deduplicates chapters by `chapterUrl` (preserving first-seen order, keeping the latest label).
 * - Queues single edits when the service does not advertise [SyncFeatures.chapterMarks] or
 *   fewer than [ChapterMarks.MIN_LIST_SIZE] (10) chapters remain.
 * - Otherwise splits into lists of at most [ChapterMarks.MAX_CHAPTERS] (2,000) chapters and at
 *   most [ChapterMarks.MAX_BODY_BYTES] (900,000) UTF-8 push body bytes (trailing chunks under
 *   10 chapters are queued as single edits).
 *
 * Callers must omit private (Incognito) chapters before calling this function.
 */
suspend fun SyncTransaction.queueChapterMarks(
    novelId: String,
    read: Boolean,
    cause: ReadCause,
    chapters: List<ChapterMark>,
    firstReadAt: Long? = null,
    wallNow: Long,
    monotonicNow: Long? = null,
    generation: Long? = null,
    anchor: MonotonicAnchor? = null,
    requestEpoch: String? = null,
    unchangedChapterUrls: Set<String> = emptySet(),
    /** Stamp reserved at the tap, if collection happens later. */
    requestStamp: Hlc? = null,
): List<QueuedEdit> {
    val state = state() ?: return emptyList()
    val valid = sanitizeChapterMarks(chapters)
    if (valid.isEmpty()) return emptyList()
    val validFirstRead = firstReadAt?.takeIf { read && it >= EARLIEST_FIRST_READ }
    val requests = if (requestEpoch != null) unchangedChapterUrls else emptySet()
    val time = state.time(wallNow, monotonicNow, generation, anchor)
    val fresh = Hlc.stamp(time, state.deviceId, state.floor, state.lastQueued)
    val stamp = requestStamp ?: fresh
    // When the tap is still the latest event, its reservation already beats
    // the floor. Only separate the two kinds if a genuine change needs more.
    val together = stamp == fresh || (stamp == state.lastQueued && stamp.wallMillis >= time &&
        (state.floor == null || stamp > state.floor))
    val groups = if (together || requests.isEmpty()) listOf(valid) else {
        val (unchanged, changed) = valid.partition { it.chapterUrl in requests }
        listOf(unchanged, changed)
    }
    val queued = ArrayList<QueuedEdit>()
    for (group in groups) {
        val chunks = if (state.features.chapterMarks) splitChapterMarks(novelId, group) else group.chunked(ChapterMarks.MAX_CHAPTERS)
        for (chunk in chunks) {
            val edit = SyncEdit.PutChapterMarks(novelId, read, cause, validFirstRead, chunk)
            if (state.features.chapterMarks && chunk.size >= ChapterMarks.MIN_LIST_SIZE) {
                val mask = encodeUnchangedMask(chunk.indices.filterTo(HashSet()) { chunk[it].chapterUrl in requests }, chunk.size)
                queueWithRequestOrigin(
                    edit, wallNow, monotonicNow, generation, anchor, requestEpoch, mask, stamp,
                )?.let(queued::add)
            } else {
                for (chapter in chunk) {
                    val mask = ALL_UNCHANGED_MASK.takeIf { chapter.chapterUrl in requests }
                    queueWithRequestOrigin(
                        edit.asSingle(chapter), wallNow, monotonicNow, generation, anchor, requestEpoch, mask, stamp,
                    )?.let(queued::add)
                }
            }
        }
    }
    return queued
}

/** Queue an unchanged request at its tap time, even after a restart, promotion or split. */
suspend fun SyncTransaction.queueWithRequestOrigin(
    edit: SyncEdit,
    wallNow: Long,
    monotonicNow: Long? = null,
    generation: Long? = null,
    anchor: MonotonicAnchor? = null,
    requestEpoch: String? = null,
    unchangedIndices: String? = null,
    requestStamp: Hlc? = null,
): QueuedEdit? {
    if (requestEpoch == null || unchangedIndices == null) return queue(edit, wallNow, monotonicNow, generation, anchor)
    val state = state() ?: return null
    val stamp = requestStamp ?: Hlc.stamp(state.time(wallNow, monotonicNow, generation, anchor), state.deviceId, state.floor, state.lastQueued)
    if (state.lastQueued == null || stamp > state.lastQueued) saveState(state.copy(lastQueued = stamp))
    val bound = Hlc.newest(state.serverTime?.let { Hlc(it, 0, "") }, state.floor)
    return enqueue(edit.notAfter(stamp), stamp, bound, wallNow, requestEpoch, unchangedIndices)
}

/** Queues [edit] with exactly this [stamp]: it says again what was done then, and is no new decision. */
suspend fun SyncTransaction.queueAt(edit: SyncEdit, stamp: Hlc, wallNow: Long): QueuedEdit? {
    val state = state() ?: return null
    if (state.lastQueued == null || stamp > state.lastQueued) saveState(state.copy(lastQueued = stamp))
    return enqueue(edit.notAfter(stamp), stamp, Hlc.newest(state.serverTime?.let { Hlc(it, 0, "") }, state.floor), wallNow)
}

/** Encodes a set of 0-based unchanged-request chapter indices into `"*"` or compact `"0-4,7"` form. */
internal fun encodeUnchangedMask(indices: Set<Int>, totalSize: Int): String? {
    if (indices.isEmpty() || totalSize <= 0) return null
    val valid = indices.filter { it in 0 until totalSize }.sorted()
    if (valid.isEmpty()) return null
    if (valid.size == totalSize) return ALL_UNCHANGED_MASK
    val sb = StringBuilder()
    var runStart = valid[0]
    var runEnd = valid[0]
    for (i in 1 until valid.size) {
        val v = valid[i]
        if (v == runEnd + 1) {
            runEnd = v
        } else {
            if (sb.isNotEmpty()) sb.append(',')
            if (runStart == runEnd) sb.append(runStart) else sb.append(runStart).append('-').append(runEnd)
            runStart = v
            runEnd = v
        }
    }
    if (sb.isNotEmpty()) sb.append(',')
    if (runStart == runEnd) sb.append(runStart) else sb.append(runStart).append('-').append(runEnd)
    return sb.toString()
}

/** Decodes an [encodeUnchangedMask] string into 0-based indices within `0 until totalSize`. */
internal fun decodeUnchangedMask(mask: String?, totalSize: Int): Set<Int> {
    if (mask.isNullOrEmpty() || totalSize <= 0) return emptySet()
    if (mask == ALL_UNCHANGED_MASK) return (0 until totalSize).toHashSet()
    val out = HashSet<Int>()
    for (part in mask.split(',')) {
        val dash = part.indexOf('-')
        if (dash < 0) {
            part.toIntOrNull()?.takeIf { it in 0 until totalSize }?.let(out::add)
        } else {
            val lo = part.substring(0, dash).toIntOrNull() ?: continue
            val hi = part.substring(dash + 1).toIntOrNull() ?: continue
            for (v in maxOf(0, lo)..minOf(totalSize - 1, hi)) out += v
        }
    }
    return out
}

/** Remaps an unchanged-request index mask after [removed] positions are removed from a list of [totalSize]. */
internal fun remapUnchangedMaskAfterRemoval(mask: String?, totalSize: Int, removed: Set<Int>): String? {
    if (mask == null || totalSize <= 0) return null
    val remainingCount = totalSize - removed.count { it in 0 until totalSize }
    if (remainingCount <= 0) return null
    if (mask == ALL_UNCHANGED_MASK) return ALL_UNCHANGED_MASK
    val old = decodeUnchangedMask(mask, totalSize)
    if (old.isEmpty()) return null
    val mapped = HashSet<Int>()
    var nextIndex = 0
    for (i in 0 until totalSize) {
        if (i in removed) continue
        if (i in old) mapped += nextIndex
        nextIndex++
    }
    return encodeUnchangedMask(mapped, remainingCount)
}

/** [queueChapterMarks] using [clock] and an optional [MonotonicAnchor]. */
suspend fun SyncTransaction.queueChapterMarks(
    novelId: String,
    read: Boolean,
    cause: ReadCause,
    chapters: List<ChapterMark>,
    firstReadAt: Long? = null,
    clock: SyncClock = SyncClock.SYSTEM,
    anchor: MonotonicAnchor? = null,
): List<QueuedEdit> = queueChapterMarks(
    novelId = novelId,
    read = read,
    cause = cause,
    chapters = chapters,
    firstReadAt = firstReadAt,
    wallNow = clock.wallMillis(),
    monotonicNow = clock.monotonicMillis(),
    generation = clock.generation(),
    anchor = anchor,
)

private fun sanitizeChapterMarks(chapters: List<ChapterMark>): List<ChapterMark> {
    if (chapters.isEmpty()) return emptyList()
    val byUrl = LinkedHashMap<String, ChapterMark>(chapters.size)
    for (ch in chapters) {
        val url = SyncLimits.url(ch.chapterUrl) ?: continue
        byUrl[url] = ChapterMark(
            chapterUrl = url,
            chapterTitle = SyncLimits.chapterTitle(ch.chapterTitle),
            chapterNumber = SyncLimits.chapterNumber(ch.chapterNumber),
        )
    }
    return byUrl.values.toList()
}

/**
 * Splits [chapters] into chunks of at most [ChapterMarks.MAX_CHAPTERS] entries whose
 * `PushChanges` JSON body fits within [ChapterMarks.MAX_BODY_BYTES] UTF-8 bytes.
 */
internal fun splitChapterMarks(novelId: String, chapters: List<ChapterMark>): List<List<ChapterMark>> {
    // Generous envelope reserve for clientToken, deviceId, cursor, novelId, hlc, firstReadAt, wrapper keys.
    val envelopeBytes = novelId.toByteArray(Charsets.UTF_8).size + 2_048
    val maxContentBytes = (ChapterMarks.MAX_BODY_BYTES - envelopeBytes).coerceAtLeast(1)
    val result = ArrayList<List<ChapterMark>>()
    var current = ArrayList<ChapterMark>()
    var currentBytes = 0
    for (chapter in chapters) {
        val itemBytes = chapterMarkJson(chapter).toString().toByteArray(Charsets.UTF_8).size + 1
        if (current.isNotEmpty() && (current.size >= ChapterMarks.MAX_CHAPTERS || currentBytes + itemBytes > maxContentBytes)) {
            result += current
            current = ArrayList()
            currentBytes = 0
        }
        current += chapter
        currentBytes += itemBytes
    }
    if (current.isNotEmpty()) result += current
    return result
}

/** Whether [older], which was never sent, says nothing that this edit does not say anew. */
private fun SyncEdit.replaces(older: SyncEdit): Boolean = when (this) {
    is SyncEdit.PutResume -> older is SyncEdit.PutResume
    is SyncEdit.PutChapterState -> progress != null && older is SyncEdit.PutChapterState && older.copy(progress = progress) == this
    else -> false
}

/** Default number of edits queued per transaction during chunked initial seeding. */
const val DEFAULT_SEED_CHUNK_SIZE = 200

/** One bounded batch of edits produced during chunked initial seeding. */
data class SeedChunk(
    val edits: List<SyncEdit>,
    val hasMore: Boolean,
)

/**
 * Seeds a [SyncStore] across bounded transactions of at most [chunkSize] edits each
 * by repeatedly invoking [nextChunk] until [SeedChunk.hasMore] is false.
 *
 * Each chunk runs in its own [SyncStore.transaction] so seeding a large library does
 * not hold one long-running write lock. Returns the total edits queued (0 if sync is
 * not set up in the store).
 */
suspend fun SyncStore.seedInChunks(
    chunkSize: Int = DEFAULT_SEED_CHUNK_SIZE,
    clock: SyncClock = SyncClock.SYSTEM,
    anchor: MonotonicAnchor? = null,
    nextChunk: suspend SyncTransaction.(limit: Int) -> SeedChunk,
): Int {
    require(chunkSize > 0) { "Chunk size must be positive" }
    var total = 0
    var owner: Pair<String, String>? = null
    while (true) {
        val result = transaction {
            val current = state()?.let { it.account to it.deviceId } ?: return@transaction null
            if (owner != null && owner != current) return@transaction null
            owner = current
            val chunk = nextChunk(chunkSize)
            var queuedInChunk = 0
            for (edit in chunk.edits) {
                if (queue(edit, clock, anchor) != null) queuedInChunk++
            }
            queuedInChunk to chunk.hasMore
        } ?: return total
        total += result.first
        if (!result.second) return total
    }
}

/**
 * Queues [edits] across bounded transactions of at most [chunkSize] edits each.
 * Returns the total edits queued (0 if sync is not set up in the store).
 */
suspend fun SyncStore.queueChunked(
    edits: Iterable<SyncEdit>,
    chunkSize: Int = DEFAULT_SEED_CHUNK_SIZE,
    clock: SyncClock = SyncClock.SYSTEM,
    anchor: MonotonicAnchor? = null,
): Int {
    require(chunkSize > 0) { "Chunk size must be positive" }
    val iterator = edits.iterator()
    if (!iterator.hasNext()) return 0
    return seedInChunks(chunkSize, clock, anchor) { limit ->
        val batch = ArrayList<SyncEdit>(limit)
        while (batch.size < limit && iterator.hasNext()) {
            batch += iterator.next()
        }
        SeedChunk(batch, hasMore = iterator.hasNext())
    }
}

/** The service refuses a first read dated after the edit's own stamp. */
internal fun SyncEdit.notAfter(stamp: Hlc): SyncEdit = when {
    this is SyncEdit.PutChapterState && firstReadAt != null && firstReadAt > stamp.wallMillis ->
        copy(firstReadAt = stamp.wallMillis)
    this is SyncEdit.PutChapterMarks && firstReadAt != null && firstReadAt > stamp.wallMillis ->
        copy(firstReadAt = stamp.wallMillis)
    else -> this
}

/** Save each blocked member independently. Surviving marks keep their order and request flags. */
fun QueuedEdit.splitChapterMarks(
    blocked: Set<Int>,
    hold: (index: Int, member: QueuedEdit) -> Unit,
): QueuedEdit? {
    require(batch == null)
    if (blocked.isEmpty()) return this
    val list = edit as SyncEdit.PutChapterMarks
    val requests = decodeUnchangedMask(unchangedIndices, list.chapters.size)
    val survivors = ArrayList<ChapterMark>()
    val flags = HashSet<Int>()
    fun part(chapters: List<ChapterMark>, mask: String?) = copy(
        edit = list.copy(chapters = chapters),
        requestEpoch = requestEpoch.takeIf { mask != null },
        unchangedIndices = mask,
    )
    for ((index, chapter) in list.chapters.withIndex()) {
        if (index in blocked) {
            hold(index, part(listOf(chapter), ALL_UNCHANGED_MASK.takeIf { index in requests }))
        } else {
            if (index in requests) flags.add(survivors.size)
            survivors.add(chapter)
        }
    }
    return if (survivors.isEmpty()) null else part(survivors, encodeUnchangedMask(flags, survivors.size))
}
