package io.grimoire.reading.sync

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.SortedMap
import java.util.TreeMap

/** A store a test can look into. */
interface TestSyncStore : SyncStore {
    val state: SyncState?
    val outbox: SortedMap<Long, QueuedEdit>

    /** Records the service has confirmed. */
    val records: Map<RecordRef, SyncRecord>

    val lock: HiddenLockRecord?
    val pendingLock: PendingHiddenLock?
}

/** A [SyncStore] in memory. A failed transaction leaves it as it was. */
class MemorySyncStore : TestSyncStore {
    private val mutex = Mutex()
    override var lock: HiddenLockRecord? = null
    override var pendingLock: PendingHiddenLock? = null
    override var state: SyncState? = null
    override var outbox = TreeMap<Long, QueuedEdit>()

    override var records = HashMap<RecordRef, SyncRecord>()
    private var generations = HashMap<RecordRef, Long>()
    private var position = 0L

    override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T = mutex.withLock {
        val saved = listOf(state, TreeMap(outbox), HashMap(records), HashMap(generations), position, lock, pendingLock)
        try {
            transaction.block()
        } catch (failure: Throwable) {
            @Suppress("UNCHECKED_CAST")
            run {
                state = saved[0] as SyncState?
                outbox = saved[1] as TreeMap<Long, QueuedEdit>
                records = saved[2] as HashMap<RecordRef, SyncRecord>
                generations = saved[3] as HashMap<RecordRef, Long>
                position = saved[4] as Long
                lock = saved[5] as HiddenLockRecord?
                pendingLock = saved[6] as PendingHiddenLock?
            }
            throw failure
        }
    }

    override suspend fun clear() = mutex.withLock {
        lock = null
        pendingLock = null
        state = null
        outbox.clear()
        records.clear()
        generations.clear()
        position = 0L
    }

    private val transaction = object : SyncTransaction {
        override suspend fun state() = state
        override suspend fun saveState(state: SyncState) { this@MemorySyncStore.state = state }

        override suspend fun enqueue(edit: SyncEdit, hlc: Hlc, notBefore: Hlc?): QueuedEdit =
            QueuedEdit(++position, edit, hlc, notBefore).also { outbox[it.position] = it }

        override suspend fun queued(after: Long, limit: Int) = outbox.tailMap(after, false).values.take(limit)
        override suspend fun sendable(limit: Int) = outbox.values.filter { it.rejection == null }.take(limit)
        override suspend fun queuedFor(target: RecordRef, after: Long) =
            outbox.tailMap(after, false).values.filter { it.edit.target == target }

        override suspend fun replace(edit: QueuedEdit) {
            check(outbox.replace(edit.position, edit) != null) { "No queued edit at ${edit.position}" }
        }

        override suspend fun dequeue(positions: Collection<Long>) { positions.forEach(outbox::remove) }

        override suspend fun put(record: SyncRecord, generation: Long) {
            check(record !is SyncRecord.Deleted && record !is SyncRecord.Other)
            records[record.ref] = record
            generations[record.ref] = generation
        }

        override suspend fun stored(ref: RecordRef) = records[ref]?.let { StoredRecord(it, generations.getValue(ref)) }

        override suspend fun remove(ref: RecordRef) {
            records.remove(ref)
            generations.remove(ref)
        }

        override suspend fun hiddenLock() = lock
        override suspend fun saveHiddenLock(record: HiddenLockRecord) { lock = record }
        override suspend fun pendingHiddenLock() = pendingLock
        override suspend fun savePendingHiddenLock(pending: PendingHiddenLock?) { pendingLock = pending }

        override suspend fun removeOlderThan(generation: Long) {
            generations.filterValues { it < generation }.keys.forEach {
                records.remove(it)
                generations.remove(it)
            }
        }
    }
}
