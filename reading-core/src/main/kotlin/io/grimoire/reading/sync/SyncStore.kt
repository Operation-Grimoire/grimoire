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
}

interface SyncTransaction {
    suspend fun state(): SyncState?

    suspend fun saveState(state: SyncState)

    /** Appends an edit after every edit already queued, at a position above 0. */
    suspend fun enqueue(edit: SyncEdit, hlc: Hlc, notBefore: Hlc?): QueuedEdit

    /** Queued edits after [after], by position. */
    suspend fun queued(after: Long, limit: Int): List<QueuedEdit>

    /** The first queued edits that have no rejection, by position. */
    suspend fun sendable(limit: Int): List<QueuedEdit>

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

    /** The record was deleted on the service. Absent here is fine. */
    suspend fun remove(ref: RecordRef)

    /**
     * Ends a full pull: removes every confirmed record stored under an older
     * generation. A record never confirmed by the service stays; its edits are still
     * queued.
     */
    suspend fun removeOlderThan(generation: Long)
}

/**
 * Stamps [edit] and queues it. Call it in the transaction that makes the local
 * change, so the change and its queued edit are saved together. Returns null, and
 * queues nothing, when sync is not set up on this device.
 *
 * [wallNow] is the device's wall clock when the change was made. A first read
 * dated after the stamp is brought down to it: the device's clock ran ahead.
 */
suspend fun SyncTransaction.queue(edit: SyncEdit, wallNow: Long): QueuedEdit? {
    val state = state() ?: return null
    val stamp = Hlc.stamp(state.time(wallNow), state.deviceId, state.floor, state.lastQueued)
    saveState(state.copy(lastQueued = stamp))
    return enqueue(edit.notAfter(stamp), stamp, Hlc.newest(state.serverTime?.let { Hlc(it, 0, "") }, state.floor))
}

/** The service refuses a first read dated after the edit's own stamp. */
internal fun SyncEdit.notAfter(stamp: Hlc): SyncEdit =
    if (this is SyncEdit.PutChapterState && firstReadAt != null && firstReadAt > stamp.wallMillis) {
        copy(firstReadAt = stamp.wallMillis)
    } else this
