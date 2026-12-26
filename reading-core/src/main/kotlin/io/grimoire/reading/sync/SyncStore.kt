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
)

/**
 * Storage for sync. [SqlSyncStore] is the one meant for the apps. A store holds no sync
 * logic. It reads and writes what it is told inside one transaction, and the engine
 * decides what to write.
 */
interface SyncStore {
    /** Runs [block] in one storage transaction. If it throws, nothing it wrote is kept. */
    suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T

    /**
     * Atomically clears all sync state, queued edits, and stored records inside one
     * transaction (for sign-out or account reset).
     */
    suspend fun clear()
}

/** A record of the service as a store holds it, and the generation it was last confirmed under. */
class StoredRecord(val record: SyncRecord, val generation: Long)

interface SyncTransaction {
    suspend fun state(): SyncState?

    suspend fun saveState(state: SyncState)

    /** Appends an edit after every edit already queued, at a position above 0. */
    suspend fun enqueue(edit: SyncEdit, hlc: Hlc, notBefore: Hlc?): QueuedEdit

    /** Queued edits after [after], by position. */
    suspend fun queued(after: Long, limit: Int): List<QueuedEdit>

    /** The first queued edits that have no rejection, by position. */
    suspend fun sendable(limit: Int): List<QueuedEdit>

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

    /** Queued edits for one record after [after], by position. */
    suspend fun queuedFor(target: RecordRef, after: Long): List<QueuedEdit>

    /** Replaces the queued edit at the same position. */
    suspend fun replace(edit: QueuedEdit)

    suspend fun dequeue(positions: Collection<Long>)

    /**
     * Stores a record as the service returned it, over whatever is there, and marks
     * it confirmed under [generation]. Never called for [SyncRecord.Deleted] or
     * [SyncRecord.Other].
     */
    suspend fun put(record: SyncRecord, generation: Long)

    /** The record as it is stored, or null. */
    suspend fun stored(ref: RecordRef): StoredRecord?

    /** The record was deleted on the service. Absent here is fine. */
    suspend fun remove(ref: RecordRef)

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
    val stamp = Hlc.stamp(state.time(wallNow, monotonicNow, generation, anchor), state.deviceId, state.floor, state.lastQueued)
    saveState(state.copy(lastQueued = stamp))
    // While nothing can be sent for a day, a chapter that is read on still waits as one edit.
    dequeue(queuedFor(edit.target, 0).filter { it.batch == null && it.rejection == null && edit.replaces(it.edit) }.map { it.position })
    return enqueue(edit.notAfter(stamp), stamp, Hlc.newest(state.serverTime?.let { Hlc(it, 0, "") }, state.floor))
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
    while (true) {
        val result = transaction {
            if (state() == null) return@transaction null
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
internal fun SyncEdit.notAfter(stamp: Hlc): SyncEdit =
    if (this is SyncEdit.PutChapterState && firstReadAt != null && firstReadAt > stamp.wallMillis) {
        copy(firstReadAt = stamp.wallMillis)
    } else this
