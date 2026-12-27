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
    private var pendingReconcile = LinkedHashMap<String, PendingReconcileChapter>()
    private var position = 0L
    private var attempt = ExtensionAttempt()
    private var answers = mutableSetOf<ExtensionAnswer>()

    override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T = mutex.withLock {
        val saved = listOf(
            state, TreeMap(outbox), HashMap(records), HashMap(generations), position, lock, pendingLock,
            LinkedHashMap(pendingReconcile), attempt, answers.toMutableSet(),
        )
        try {
            transaction.block().also { transaction.pendingActionDevice?.committed() }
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
                pendingReconcile = saved[7] as LinkedHashMap<String, PendingReconcileChapter>
                attempt = saved[8] as ExtensionAttempt
                answers = saved[9] as MutableSet<ExtensionAnswer>
            }
            throw failure
        } finally {
            transaction.pendingActionDevice = null
        }
    }

    override suspend fun clear() = mutex.withLock {
        lock = null
        pendingLock = null
        state = null
        outbox.clear()
        records.clear()
        generations.clear()
        pendingReconcile.clear()
        position = 0L
        answers.clear()
        attempt = ExtensionAttempt()
    }

    private val transaction = object : SyncTransaction {
        override var pendingActionDevice: PendingActionDevice? = null
        private var settlingPosition: Long? = null

        override suspend fun <T> withSettlingOutboxPosition(position: Long, block: suspend SyncTransaction.() -> T): T {
            val prev = settlingPosition
            settlingPosition = position
            return try {
                block()
            } finally {
                settlingPosition = prev
            }
        }

        override fun settlingOutboxPosition(): Long? = settlingPosition

        override suspend fun state() = state
        override suspend fun saveState(state: SyncState) { this@MemorySyncStore.state = state }

        override suspend fun enqueue(edit: SyncEdit, hlc: Hlc, notBefore: Hlc?): QueuedEdit =
            enqueue(edit, hlc, notBefore, queuedWallMillis = null, requestEpoch = null, unchangedIndices = null)

        override suspend fun enqueue(edit: SyncEdit, hlc: Hlc, notBefore: Hlc?, queuedWallMillis: Long?): QueuedEdit =
            enqueue(edit, hlc, notBefore, queuedWallMillis, requestEpoch = null, unchangedIndices = null)

        override suspend fun enqueue(
            edit: SyncEdit,
            hlc: Hlc,
            notBefore: Hlc?,
            queuedWallMillis: Long?,
            requestEpoch: String?,
            unchangedIndices: String?,
        ): QueuedEdit = QueuedEdit(
            ++position, edit, hlc, notBefore, queuedWallMillis = queuedWallMillis,
            requestEpoch = requestEpoch, unchangedIndices = unchangedIndices,
        ).also { outbox[it.position] = it }

        override suspend fun maxOutboxPosition(): Long =
            outbox.descendingMap().values.firstOrNull { !it.edit.isExtensionEdit }?.position ?: 0L

        override suspend fun queued(after: Long, limit: Int) = outbox.tailMap(after, false).values.filterNot { it.edit.isExtensionEdit }.take(limit)
        override suspend fun queuedExtensions(after: Long, limit: Int) =
            outbox.tailMap(after, false).values.filter { it.edit.isExtensionEdit }.take(limit)
        override suspend fun dequeueExtensions(positions: Collection<Long>) = dequeue(positions)
        override suspend fun extensionAttempt() = attempt
        override suspend fun saveExtensionAttempt(attempt: ExtensionAttempt) { this@MemorySyncStore.attempt = attempt }
        override suspend fun extensionAnswers() = answers.toList()
        override suspend fun saveExtensionAnswer(answer: ExtensionAnswer) {
            answers.removeAll { it.target == answer.target && it.slot == answer.slot }
            answers += answer
        }
        override suspend fun clearExtensionAnswers(target: RecordRef?) {
            answers.removeAll { target == null || it.target == target }
        }
        override suspend fun sendable(limit: Int) =
            outbox.values.filter { it.rejection == null && !it.edit.isExtensionEdit }.take(limit)
        override suspend fun sendableExtensions(limit: Int) =
            outbox.values.filter { it.rejection == null && it.edit.isExtensionEdit }.take(limit)
        override suspend fun unanswered() =
            outbox.values.filter { it.batch != null && it.rejection == null && !it.edit.isExtensionEdit }
        override suspend fun unansweredExtensions() =
            outbox.values.filter { it.batch != null && it.rejection == null && it.edit.isExtensionEdit }
        override suspend fun storedRepos() = records.values.filterIsInstance<SyncRecord.Repo>()
        override suspend fun storedSources() = records.values.filterIsInstance<SyncRecord.Source>()
        override suspend fun queuedFor(target: RecordRef, after: Long) =
            outbox.tailMap(after, false).values.filter { it.edit !is SyncEdit.PutChapterMarks && it.edit.target == target }

        override suspend fun replace(edit: QueuedEdit) {
            check(outbox.replace(edit.position, edit) != null) { "No queued edit at ${edit.position}" }
        }

        override suspend fun dequeue(positions: Collection<Long>) { positions.forEach(outbox::remove) }

        override suspend fun put(record: SyncRecord, generation: Long) {
            check((record !is SyncRecord.Deleted || record.ref.isExtension) && record !is SyncRecord.Other)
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

        override suspend fun addPendingReconcile(chapters: List<PendingReconcileChapter>) {
            for (ch in chapters) pendingReconcile[ch.chapterId] = ch
        }

        override suspend fun removePendingReconcile(chapterIds: Collection<String>) {
            for (id in chapterIds) pendingReconcile.remove(id)
        }

        override suspend fun pendingReconcile(limit: Int): List<PendingReconcileChapter> =
            pendingReconcile.values.take(limit)

        override suspend fun hasPendingReconcile(): Boolean = pendingReconcile.isNotEmpty()
    }
}
