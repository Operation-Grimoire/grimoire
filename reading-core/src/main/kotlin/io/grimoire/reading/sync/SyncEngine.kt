package io.grimoire.reading.sync

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.SecureRandom
import java.util.Random

/** What one [SyncEngine.sync] did. */
data class SyncReport(
    /** Edits the service answered, accepted or refused. */
    val pushed: Int = 0,

    /** Records received. */
    val pulled: Int = 0,

    /** Edits the service refused. They stay queued, aside, until [SyncEngine.retryRejected]. */
    val rejected: Int = 0,

    /** A pull of every record finished. */
    val fullResync: Boolean = false,
)

/** The sync state on this device belongs to another account. */
class SyncAccountException(message: String) : IllegalStateException(message)

/**
 * Keeps one device in step with the sync service for one [account].
 *
 * A local change is queued as an edit ([queue]). [sync] sends the queue in order,
 * stores what the service answers, then pulls every change made elsewhere. The
 * service decides each record's final value and the device stores it as is, so
 * devices converge without merging with each other.
 *
 * Three rules keep this safe:
 * - **A push is fixed before it is sent.** Its edits get one client token, saved
 *   with them. If the answer is lost, the same token and edits go again and the
 *   service returns its first answer, so nothing is applied twice.
 * - **No pull runs while a push is unanswered.** A repeated answer can be old. It
 *   is still at least as new as the service state stored here, because only a pull
 *   brings newer state, and the pull that follows corrects what is left. An edit
 *   queued while the push was unanswered is not in the answer; it goes in the
 *   next push, before that pull.
 * - **Storage decides nothing.** [SyncStore] reads and writes inside transactions
 *   this class composes.
 *
 * One engine per store. [sync] calls do not overlap; [queue] may run at any time.
 */
class SyncEngine(
    private val account: String,
    private val device: SyncDevice,
    private val store: SyncStore,
    private val remote: SyncRemote,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val random: Random = SecureRandom(),
) {
    private val running = Mutex()
    private var registered = false

    /**
     * Stamps and queues an edit by itself. An adapter that also writes local tables
     * calls the [SyncTransaction.queue] extension in its own transaction instead.
     */
    suspend fun queue(edit: SyncEdit): QueuedEdit = store.transaction {
        open()
        checkNotNull(queue(edit, wallClock()))
    }

    /**
     * Pushes the queue, then pulls. A failure of the service or the network throws
     * [SyncRemoteException] and loses nothing: the queue and the cursor stay as they
     * were, and the next call continues.
     */
    suspend fun sync(): SyncReport = running.withLock {
        val deviceId = store.transaction { open() }.deviceId
        var report = SyncReport()
        for (round in 1..MAX_ROUNDS) {
            report = push(deviceId, report)
            report = pull(deviceId, report)
            // An edit queued meanwhile goes in the next round.
            if (store.transaction { sendable(1) }.isEmpty()) break
        }
        report
    }

    /**
     * Lets edits the service refused be sent again. Returns how many. An app calls
     * it when a refusal may no longer hold: after an update, or when the account has
     * room again.
     */
    suspend fun retryRejected(): Int = store.transaction {
        owned(state() ?: return@transaction 0)
        var count = 0
        scan { entry ->
            if (entry.rejection != null) {
                replace(entry.copy(rejection = null))
                count++
            }
        }
        count
    }

    private suspend fun SyncTransaction.open(): SyncState {
        val current = state() ?: return SyncState(account, SyncIds.newDeviceId(random)).also { saveState(it) }
        return owned(current)
    }

    private fun owned(state: SyncState): SyncState {
        if (state.account != account) throw SyncAccountException("The sync state on this device belongs to another account")
        return state
    }

    /** Registers on the first call, and again if the service has forgotten the device. */
    private suspend fun <T> call(deviceId: String, request: suspend () -> T): T {
        if (!registered) {
            remote.register(deviceId, device)
            registered = true
        }
        return try {
            request()
        } catch (failure: SyncRemoteException) {
            if (failure.failure != RemoteFailure.DEVICE_NOT_REGISTERED) throw failure
            remote.register(deviceId, device)
            request()
        }
    }

    private suspend fun push(deviceId: String, start: SyncReport): SyncReport {
        var report = start
        var restamps = 0
        var retokened = false
        // When the service cannot read a push, its edits go one at a time to find
        // the ones at fault. `alone` counts the edits still to go, `unread` holds
        // those the service refused alone, and `readOne` says it read another.
        var alone = 0
        var readOne = false
        val unread = ArrayList<QueuedEdit>()

        suspend fun putBack() = store.transaction { unread.forEach { replace(it.copy(batch = null)) } }

        fun setAside() {
            report = report.copy(pushed = report.pushed + unread.size, rejected = report.rejected + unread.size)
            unread.clear()
            readOne = false
        }

        while (true) {
            val batch = store.transaction { nextBatch(if (alone > 0) 1 else MAX_BATCH) }
            if (batch.isEmpty()) return report
            val token = checkNotNull(batch.first().batch)
            val response = try {
                val answer = call(deviceId) { remote.push(deviceId, token, batch.map { StampedEdit(it.edit, it.hlc) }) }
                if (answer.results.size != batch.size) {
                    throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "${answer.results.size} results for ${batch.size} edits")
                }
                answer
            } catch (failure: SyncRemoteException) {
                when {
                    // The edits no longer read as they did under this token. They are
                    // "set this value" edits, so they are safe to send as a new push.
                    failure.failure == RemoteFailure.TOKEN_MISMATCH && !retokened -> {
                        retokened = true
                        store.transaction { batch.forEach { replace(it.copy(batch = null)) } }
                    }
                    failure.failure == RemoteFailure.INVALID && batch.size > 1 -> {
                        alone = batch.size
                        store.transaction { batch.forEach { replace(it.copy(batch = null)) } }
                    }
                    failure.failure == RemoteFailure.INVALID -> {
                        val edit = batch.single()
                        store.transaction { replace(edit.copy(batch = null, rejection = Rejection.INVALID)) }
                        unread += edit
                        if (alone > 0) alone--
                        if (alone == 0) {
                            // Not one edit of the push could be read, so the fault is
                            // not in the edits: none is set aside, and the sync stops.
                            // A push of one has nothing to compare with, and is set
                            // aside so that it cannot hold up the queue for good.
                            if (!readOne && unread.size > 1) {
                                putBack()
                                throw failure
                            }
                            setAside()
                        }
                    }
                    else -> {
                        if (!readOne) putBack()
                        throw failure
                    }
                }
                continue
            }
            val settled = store.transaction { settle(batch, response, park = restamps >= MAX_RESTAMPS) }
            if (settled.restamped) restamps++
            report = report.copy(pushed = report.pushed + settled.answered, rejected = report.rejected + settled.parked)
            if (alone > 0) {
                readOne = true
                if (--alone == 0) setAside()
            }
        }
    }

    /**
     * The push still waiting for an answer, or else a new one: the first sendable
     * edits, with a token saved on each. A push holds one membership choice per
     * novel, so each later choice is sent knowing how the one before it went.
     */
    private suspend fun SyncTransaction.nextBatch(limit: Int): List<QueuedEdit> {
        val head = sendable(MAX_BATCH)
        val waiting = head.firstOrNull()?.batch
        if (waiting != null) return head.takeWhile { it.batch == waiting }
        val token = SyncIds.random(random)
        val members = HashSet<String>()
        val batch = ArrayList<QueuedEdit>()
        for (entry in head) {
            val edit = entry.edit
            if (entry.batch != null || batch.size == limit) break
            if (edit is SyncEdit.PutNovel && edit.membership != null && !members.add(edit.novelId)) break
            batch += entry.copy(batch = token).also { replace(it) }
        }
        return batch
    }

    private class Settled(val answered: Int, val parked: Int, val restamped: Boolean)

    private suspend fun SyncTransaction.settle(batch: List<QueuedEdit>, response: PushResponse, park: Boolean): Settled {
        val current = checkNotNull(state())
        var floor = current.floor
        var accepted = current.accepted
        var ahead: Long? = null
        var parked = 0
        val done = ArrayList<Long>()
        for ((entry, result) in batch.zip(response.results)) {
            when (result) {
                is EditResult.Accepted -> {
                    floor = Hlc.newest(floor, result.record.hlc)
                    accepted = Hlc.newest(accepted, entry.hlc)
                    keep(result.record, current.generation)
                    membershipTaken(entry, result.record)
                    done += entry.position
                }
                is EditResult.Rejected ->
                    if (result.reason == Rejection.CLOCK_AHEAD && !park) {
                        ahead = result.serverTime ?: response.serverTime
                    } else {
                        replace(entry.copy(batch = null, rejection = result.reason))
                        parked++
                    }
            }
        }
        dequeue(done)
        var next = current.copy(
            floor = floor, accepted = accepted,
            serverTime = response.serverTime, wallAtServerTime = wallClock(),
        )
        ahead?.let { next = restamp(next, it) }
        saveState(next)
        return Settled(done.size + parked, parked, ahead != null)
    }

    private suspend fun SyncTransaction.keep(record: SyncRecord, generation: Long) {
        when (record) {
            is SyncRecord.Deleted -> remove(record.ref)
            is SyncRecord.Other -> Unit
            else -> put(record, generation)
        }
    }

    /**
     * The service took the membership choice in [sent] and returned [record]. Other
     * choices queued for the same novel are brought in line with it:
     * - A choice the service refused earlier is out of date, and is dropped. Sent
     *   again later, an old removal could undo the newer choice.
     * - A choice made after [sent] was made by a device that had seen [sent]. Its
     *   base moves to the revision in [record]; without this the service would read
     *   it as made before. Not when [sent] lost to a state this device had not seen:
     *   the later choice had not seen that state either, and must be judged the
     *   same way. Whether it lost shows in [record], not in the edit's outcome,
     *   which is "applied" when any other field of the edit won.
     */
    private suspend fun SyncTransaction.membershipTaken(sent: QueuedEdit, record: SyncRecord) {
        val edit = sent.edit
        if (edit !is SyncEdit.PutNovel || record !is SyncRecord.Novel) return
        val held = record.inLibrary == (edit.membership ?: return).inLibrary
        for (other in queuedFor(edit.target, 0)) {
            val queued = other.edit as? SyncEdit.PutNovel ?: continue
            val membership = queued.membership ?: continue
            if (other.position < sent.position) {
                if (other.rejection == null) continue
                val rest = queued.copy(membership = null)
                if (rest == SyncEdit.PutNovel(rest.novelId, rest.sourceId, rest.novelUrl)) dequeue(listOf(other.position))
                else replace(other.copy(edit = rest))
            } else if (other.position > sent.position && held && membership.baseRevision < record.membershipRevision) {
                replace(other.copy(edit = queued.copy(membership = membership.copy(baseRevision = record.membershipRevision))))
            }
        }
    }

    /**
     * The service refused a stamp as too far ahead of [serverTime]: the wall clock
     * was wrong when the edit was made. Every queued edit that far ahead gets a new
     * stamp, in queue order: one step above the later of its [QueuedEdit.notBefore]
     * and the stamp of the edit before it. That keeps the device's own edits in
     * order and within the service's limit, and never dates an edit later than the
     * device can prove. A re-stamped edit is sent as a new push.
     *
     * "The edit before it" is the newest of this device's stamps the service took
     * when that edit has left the queue. For an edit set aside earlier, that can be
     * an edit made after it, so a retried old edit may end the newer of the two.
     */
    private suspend fun SyncTransaction.restamp(state: SyncState, serverTime: Long): SyncState {
        val limit = serverTime + Hlc.MAX_AHEAD_MILLIS
        var previous = state.accepted
        var last: Hlc? = null
        scan { entry ->
            if (entry.hlc.wallMillis <= limit) {
                previous = Hlc.newest(previous, entry.hlc)
                last = entry.hlc
                return@scan
            }
            // With no bound at all, the device had never heard from the service: now is the best it can say.
            val stamp = (Hlc.newest(previous, entry.notBefore) ?: Hlc(serverTime, 0, "")).after(state.deviceId)
            val edit = entry.edit
            val dated = if (edit is SyncEdit.PutChapterState && edit.firstReadAt != null && edit.firstReadAt > stamp.wallMillis) {
                edit.copy(firstReadAt = stamp.wallMillis)
            } else edit
            replace(entry.copy(edit = dated, hlc = stamp, batch = null))
            previous = stamp
            last = stamp
        }
        return state.copy(lastQueued = last ?: state.lastQueued)
    }

    private suspend fun pull(deviceId: String, start: SyncReport): SyncReport {
        var report = start
        var restarted = false
        while (true) {
            val cursor = store.transaction { checkNotNull(state()).cursor }
            val page = try {
                call(deviceId) { remote.pull(deviceId, cursor, PAGE_SIZE) }
            } catch (failure: SyncRemoteException) {
                if (failure.failure != RemoteFailure.CURSOR_EXPIRED || cursor == null || restarted) throw failure
                restarted = true
                store.transaction {
                    val current = checkNotNull(state())
                    saveState(current.copy(cursor = null, fullResync = true, generation = current.generation + 1))
                }
                continue
            }
            if (!page.upToDate && page.changes.isEmpty() && page.cursor == cursor) {
                throw SyncRemoteException(RemoteFailure.INVALID, "The pull does not move")
            }
            val finished = store.transaction { take(page) }
            report = report.copy(pulled = report.pulled + page.changes.size, fullResync = report.fullResync || finished)
            if (page.upToDate) return report
        }
    }

    /** Stores one page and its cursor together. Returns true when it ends a full pull. */
    private suspend fun SyncTransaction.take(page: PullResponse): Boolean {
        val current = checkNotNull(state())
        var floor = current.floor
        for (record in page.changes) {
            floor = Hlc.newest(floor, record.hlc)
            keep(record, current.generation)
        }
        val finished = current.fullResync && page.upToDate
        if (finished) removeOlderThan(current.generation)
        saveState(
            current.copy(
                cursor = page.cursor, fullResync = current.fullResync && !page.upToDate, floor = floor,
                serverTime = page.serverTime, wallAtServerTime = wallClock(),
            ),
        )
        return finished
    }

    /** Every queued edit, in order. */
    private suspend fun SyncTransaction.scan(each: suspend (QueuedEdit) -> Unit) {
        var after = 0L
        while (true) {
            val page = queued(after, SCAN_PAGE)
            if (page.isEmpty()) return
            for (entry in page) each(entry)
            after = page.last().position
        }
    }

    companion object {
        /** The most edits the service takes in one push. */
        const val MAX_BATCH = 40
        private const val PAGE_SIZE = 200
        private const val SCAN_PAGE = 200
        private const val MAX_ROUNDS = 3
        private const val MAX_RESTAMPS = 2
    }
}
