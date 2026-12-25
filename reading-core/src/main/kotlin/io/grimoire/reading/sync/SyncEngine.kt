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

    /** The account's hidden-categories lock, when this sync stored a new one. */
    val hiddenLock: HiddenLockRecord? = null,

    /**
     * Book Locker files the service refused. Each `file` was taken out of its edit, and the
     * rest of the edit sent as it was: the novel syncs without its file.
     */
    val fileRefusals: List<BookFileRefusal> = emptyList(),

    /**
     * Sendable edits or a pending hidden-categories lock still wait in the outbox after this
     * call (for example after [SyncEngine.fetch], which only pulls, or when a sync hit its
     * round limit). Callers must not treat the device as fully synced while this is true.
     */
    val unsent: Boolean = false,
) {
    /** Binary-compatibility constructor for reading-core 0.7.0 callers. */
    constructor(
        pushed: Int,
        pulled: Int,
        rejected: Int,
        fullResync: Boolean,
        hiddenLock: HiddenLockRecord?,
        fileRefusals: List<BookFileRefusal>,
    ) : this(pushed, pulled, rejected, fullResync, hiddenLock, fileRefusals, unsent = false)
}

/** The sync state on this device belongs to another account. */
class SyncAccountException(message: String) : IllegalStateException(message)

/**
 * Keeps one device in step with the sync service for one [account].
 *
 * A local change is queued as an edit ([queue]). [sync] sends the queue in order,
 * stores what the service answers, then pulls every change made elsewhere. [fetch] only
 * pulls. The service decides each record's final value and the device stores it as is,
 * so devices converge without merging with each other.
 *
 * The newest place in a chapter wins, wherever the reader was before. So when a place,
 * or the chapter opened last, waits to be sent, [sync] pulls before it sends it as well:
 * the store sees the place that this device's own is about to replace, and an app can tell
 * the reader of it. The first pull of all records is not moved ahead of the queue.
 *
 * Four rules keep this safe:
 * - **A push is fixed before it is sent.** Its edits get one client token, saved
 *   with them. If the answer is lost, the same token and edits go again and the
 *   service returns its first answer, so nothing is applied twice.
 * - **No pull runs while a push is unanswered.** A repeated answer can be old. It
 *   is still at least as new as the service state stored here, because only a pull
 *   brings newer state, and the pull that follows corrects what is left. An edit
 *   queued while the push was unanswered is not in the answer; it goes in the
 *   next push, before that pull or, for a place, after it. A push the service turned
 *   away at a rate limit is answered: nothing of it was applied, and it goes again as a
 *   new one.
 * - **A push the service has no room for gets smaller.** The service says how long to wait
 *   until that push fits, which is much longer for a full one than for a single edit. So
 *   one edit goes at once in its place, the newest reading place if one waits, and pushes
 *   grow again while the service takes them. Only a push that was answered is made smaller.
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
    private val clock: SyncClock = SyncClock.SYSTEM,
    private val random: Random = SecureRandom(),
    /**
     * The [monotonicAnchor] of an engine before this one, if [clock] still counts from
     * the same start. It is used only while it matches the stored server time and the
     * clock's generation, so one that is out of date does nothing.
     */
    initialAnchor: MonotonicAnchor? = null,
) {
    constructor(
        account: String,
        device: SyncDevice,
        store: SyncStore,
        remote: SyncRemote,
        wallClock: () -> Long,
        random: Random = SecureRandom(),
    ) : this(account, device, store, remote, SyncClock.wallOnly(wallClock), random)

    private val running = Mutex()
    private var registered = false

    @Volatile
    private var anchor: MonotonicAnchor? = initialAnchor

    /** The most edits the next push may have: fewer than [MAX_BATCH] after the service had no room for more. */
    private var room = MAX_BATCH

    /** How long the service asked to wait before it takes the larger push that was made smaller, until a push goes through. */
    private var largerWaits: Long? = null

    /**
     * The in-memory monotonic anchor `M` paired with the latest persisted server
     * response, or null before any response or when [clock] provides no monotonic
     * reading. Before this engine's first response it is the one it was given.
     */
    val monotonicAnchor: MonotonicAnchor? get() = anchor

    /**
     * Stamps and queues an edit by itself. An adapter that also writes local tables
     * calls the [SyncTransaction.queue] extension in its own transaction instead.
     */
    suspend fun queue(edit: SyncEdit): QueuedEdit = store.transaction {
        open()
        checkNotNull(queue(edit, clock, anchor))
    }

    /**
     * Stamps and queues [edits] across bounded transactions of at most [chunkSize]
     * edits each, initializing sync state for this account if needed.
     */
    suspend fun queueChunked(edits: Iterable<SyncEdit>, chunkSize: Int = DEFAULT_SEED_CHUNK_SIZE): Int {
        require(chunkSize > 0) { "Chunk size must be positive" }
        store.transaction { open() }
        return store.queueChunked(edits, chunkSize, clock, anchor)
    }

    /**
     * Pushes the queue, then pulls. A failure of the service or the network throws
     * [SyncRemoteException] and loses nothing: what the service had answered by then
     * stays stored, the rest of the queue stays queued, and the next call continues.
     * When the failure is a push the service could not read
     * ([RemoteFailure.INVALID]) or turned away at a rate limit
     * ([SyncRemoteException.throttled], which no other failure of this call has), the pull
     * has run and its cursor is stored. What it brought is in [SyncRemoteException.report].
     */
    suspend fun sync(): SyncReport = running.withLock {
        val deviceId = store.transaction { open() }.deviceId
        var report = SyncReport()
        for (round in 1..MAX_ROUNDS) {
            var refused: SyncRemoteException? = null
            try {
                report = pushLock(deviceId, report)
            } catch (failure: SyncRemoteException) {
                if (!failure.throttled) throw failure
                refused = failure
            }
            if (refused == null) {
                val looked = look(deviceId, report)
                val pushed = if (looked.refused != null) looked else push(deviceId, looked.report)
                report = pushed.report
                refused = pushed.refused
            }
            report = pull(deviceId, report)
            // The service could not read what was sent, or takes nothing more today. That is
            // an answer, so the pull above was safe to run; the sync still fails.
            refused?.let { throw it.also { failure -> failure.report = report.copy(unsent = hasUnsent()) } }
            // An edit or a lock set meanwhile goes in the next round. A lock already sent
            // waits for the next sync: the service answered it with nothing.
            if (store.transaction { sendable(1).isEmpty() && pendingHiddenLock()?.takeIf { it.rejection == null && it.batch == null } == null }) break
        }
        val unsent = hasUnsent()
        if (unsent) report.copy(unsent = true) else report
    }

    /**
     * Pulls every change made elsewhere and sends nothing, for an app that is about to
     * show something, or whose edits the service takes no more of today. It fails as
     * [sync] does. Null, with nothing asked, while a push is unanswered: only a [sync] can
     * settle that.
     *
     * [SyncReport.unsent] is true when sendable edits or a pending lock remain in the outbox
     * (including changes collected into the outbox by this transaction's mirror hook).
     */
    suspend fun fetch(): SyncReport? = running.withLock {
        val deviceId = store.transaction { open() }.deviceId
        val lockWaits = store.transaction { pendingHiddenLock()?.takeIf { it.rejection == null }?.batch != null }
        if (lockWaits || waiting().unanswered.isNotEmpty()) return@withLock null
        val pulled = pull(deviceId, SyncReport())
        val unsent = hasUnsent()
        if (unsent) pulled.copy(unsent = true) else pulled
    }

    /** True when sendable edits or a pending hidden-categories lock wait in the outbox to be sent. */
    suspend fun hasPending(): Boolean = running.withLock { hasUnsent() }

    private suspend fun hasUnsent(): Boolean = store.transaction {
        sendable(1).isNotEmpty() || pendingHiddenLock()?.takeIf { it.rejection == null } != null
    }

    /**
     * Lets edits the service refused be sent again. Returns how many. An app calls
     * it when a refusal may no longer hold: after an update, or when the account has
     * room again.
     */
    suspend fun retryRejected(): Int = store.transaction {
        owned(state() ?: return@transaction 0)
        var count = 0
        pendingHiddenLock()?.takeIf { it.rejection != null }?.let {
            savePendingHiddenLock(it.copy(rejection = null))
            count++
        }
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
            register(deviceId)
            registered = true
        }
        return try {
            request()
        } catch (failure: SyncRemoteException) {
            if (failure.failure != RemoteFailure.DEVICE_NOT_REGISTERED) throw failure
            register(deviceId)
            request()
        }
    }

    private suspend fun register(deviceId: String) = noPush { remote.register(deviceId, device) }

    /** A rate limit [request] ran into says nothing of a push. */
    private suspend fun <T> noPush(request: suspend () -> T): T = try {
        request()
    } catch (failure: SyncRemoteException) {
        if (!failure.throttled) throw failure
        throw SyncRemoteException(failure.failure, failure.message, failure, retryAfterSeconds = failure.retryAfterSeconds)
    }

    private class Pushed(val report: SyncReport, val refused: SyncRemoteException? = null)

    /** What the queue holds: the push still waiting for its answer, and whether a place waits besides it. */
    private class Waiting(val unanswered: List<QueuedEdit>, val place: Boolean)

    private suspend fun waiting(): Waiting {
        val unanswered = ArrayList<QueuedEdit>()
        var place = false
        var after = 0L
        while (true) {
            val page = store.transaction { queued(after, SCAN_PAGE) }
            for (entry in page) {
                if (entry.rejection != null) continue
                if (entry.batch != null) unanswered += entry
                else if (entry.edit is SyncEdit.PutResume || (entry.edit as? SyncEdit.PutChapterState)?.progress != null) place = true
            }
            if (page.size < SCAN_PAGE) return Waiting(unanswered, place)
            after = page.last().position
        }
    }

    /**
     * Pulls before a place that waits is sent over the one the service has. A push still
     * waiting for its answer is settled first, by itself. Before the first pull of all
     * records has ended there is nothing to compare with, and nothing is done.
     */
    private suspend fun look(deviceId: String, start: SyncReport): Pushed {
        val current = store.transaction { checkNotNull(state()) }
        if (current.cursor == null || current.fullResync) return Pushed(start)
        val waiting = waiting()
        if (!waiting.place) return Pushed(start)
        val settled = if (waiting.unanswered.isEmpty()) Pushed(start) else pushAgain(deviceId, waiting.unanswered, start)
        if (settled.refused != null) return settled
        return try {
            Pushed(pull(deviceId, settled.report))
        } catch (failure: SyncRemoteException) {
            // Pulls that cannot go on are no reason to keep what this device has from the service.
            if (failure.failure != RemoteFailure.INVALID && failure.failure != RemoteFailure.CURSOR_EXPIRED) throw failure
            settled
        }
    }

    /**
     * Sends [batch], the push still waiting for its answer, again as it was. When the
     * service refuses it whole, its edits wait like any others and go in the pushes that
     * follow, which look for the ones at fault.
     */
    private suspend fun pushAgain(deviceId: String, batch: List<QueuedEdit>, start: SyncReport): Pushed {
        val response = try {
            send(deviceId, batch)
        } catch (failure: SyncRemoteException) {
            if (!failure.throttled && failure.failure != RemoteFailure.TOKEN_MISMATCH && failure.failure != RemoteFailure.INVALID) throw failure
            store.transaction { batch.forEach { replace(it.copy(batch = null)) } }
            return Pushed(start, failure.takeIf { it.throttled && !smaller(batch.size, it) })
        }
        grow()
        val settled = store.transaction { settle(batch, response, park = false) }
        anchor = settled.anchor
        return Pushed(start.plus(settled))
    }

    private fun SyncReport.plus(settled: Settled) = copy(
        pushed = pushed + settled.answered,
        rejected = rejected + settled.parked,
        fileRefusals = fileRefusals + settled.fileRefusals,
    )

    /**
     * The service had no room for a push of [size] edits. True when a smaller one goes at
     * once: it may still fit, or fit much sooner. A single edit that has to wait as long as
     * the larger push was not refused for its size, so the next push is a full one again.
     */
    private fun smaller(size: Int, refusal: SyncRemoteException): Boolean {
        val wait = refusal.retryAfterSeconds
        if (size > 1) {
            room = 1
            largerWaits = wait ?: 0
            return true
        }
        largerWaits?.let { if (wait == null || wait + SAME_WAIT >= it) room = MAX_BATCH }
        largerWaits = null
        return false
    }

    /** The service took a push: the next may be twice as large, up to a full one. */
    private fun grow() {
        room = (room * 2).coerceAtMost(MAX_BATCH)
        largerWaits = null
    }

    /** Sends [batch] under the token its edits carry. */
    private suspend fun send(deviceId: String, batch: List<QueuedEdit>): PushResponse {
        val token = checkNotNull(batch.first().batch)
        val answer = call(deviceId) { remote.push(deviceId, token, batch.map { StampedEdit(it.edit, it.hlc) }) }
        if (answer.results.size != batch.size) {
            throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "${answer.results.size} results for ${batch.size} edits")
        }
        return answer
    }

    /**
     * The service refused a push as unreadable and did not say which of its edits
     * are at fault, so the fault may be in any of them. Each goes alone. If the
     * service reads none of them, the edits that follow go alone too, until it reads
     * one: it accepts an edit, or it names the edits at fault in a push. Once it has
     * read one and every edit of the refused push has gone alone, the search is
     * over. The service can read, so the edits it refused alone and did not name
     * are at fault and are set aside. The search also ends, with no edit set aside,
     * when the queue runs out or [MAX_BATCH] edits have gone alone and the service
     * has read none: nothing then shows the fault is in the edits.
     *
     * What the service answers during the search is stored as always, a refused
     * edit loses its token, and an edit the service names is set aside at once.
     * Only the edits refused alone with no name wait for the search to end.
     *
     * A push that follows is one edit, except a push still waiting for its answer:
     * that one goes whole, as it was first sent. If it is refused too and no edit
     * is named, its edits join the ones that go alone, within the same limit.
     */
    private class Search(val refused: SyncRemoteException) {
        /** Positions of the edits that still have to go alone. */
        val must = HashSet<Long>()

        /** Positions of the edits refused alone. */
        val unread = LinkedHashSet<Long>()

        /** Membership choices the service took meanwhile, by novel: the position of the latest. */
        val taken = HashMap<RecordRef, Long>()
        var read = false
        var tried = 0

        /**
         * The service named the edits at fault in a push, so it can read, and those
         * edits need not go alone. The rest of the refused push still does: a name
         * says nothing of them. True when the search is over.
         */
        fun named(positions: Collection<Long>): Boolean {
            read = true
            must -= positions.toSet()
            return must.isEmpty()
        }

        /** Counts a push the service answered, or an edit it refused alone. True when the search is over. */
        fun over(push: List<QueuedEdit>, wasRead: Boolean): Boolean {
            tried++
            push.forEach { must -= it.position }
            if (wasRead) read = true
            return if (read) must.isEmpty() else tried >= MAX_BATCH
        }
    }

    private suspend fun push(deviceId: String, start: SyncReport): Pushed {
        var report = start
        var restamps = 0
        var retokened = false
        var search: Search? = null

        /** Ends a search. Returns what to stop the push with, or null to go on. */
        suspend fun close(found: Search): Pushed? {
            search = null
            if (!found.read) return Pushed(report, found.refused)
            val aside = store.transaction { setAside(found) }
            report = report.copy(pushed = report.pushed + aside, rejected = report.rejected + aside)
            return null
        }

        while (true) {
            val found = search
            val batch = store.transaction { nextBatch(if (found == null) room else 1, found?.unread.orEmpty()) }
            // A search that runs out of edits has nothing left to compare with.
            if (batch.isEmpty()) return Pushed(report, found?.refused)
            val response = try {
                send(deviceId, batch)
            } catch (failure: SyncRemoteException) {
                when {
                    failure.throttled -> {
                        store.transaction { batch.forEach { replace(it.copy(batch = null)) } }
                        // Ends: every push but a single edit makes the next smaller, and each one taken uses up room.
                        if (!smaller(batch.size, failure)) return Pushed(report, failure)
                    }
                    // The edits no longer read as they did under this token. They are
                    // "set this value" edits, so they are safe to send as a new push.
                    failure.failure == RemoteFailure.TOKEN_MISMATCH && !retokened -> {
                        retokened = true
                        store.transaction { batch.forEach { replace(it.copy(batch = null)) } }
                    }
                    failure.failure == RemoteFailure.INVALID -> {
                        // A place that is not in this push names nothing.
                        val named = failure.unreadable.filter { it in batch.indices }.toSet()
                        store.transaction {
                            batch.forEachIndexed { at, entry ->
                                replace(entry.copy(batch = null, rejection = Rejection.INVALID.takeIf { at in named }))
                            }
                        }
                        if (named.isNotEmpty()) {
                            // The service said which edits are at fault. They are set aside
                            // now, and the rest go again as a new push: nothing to search for.
                            report = report.copy(pushed = report.pushed + named.size, rejected = report.rejected + named.size)
                            if (found != null && found.named(named.map { batch[it].position })) close(found)?.let { return it }
                            continue
                        }
                        val active = found ?: Search(failure).also { search = it }
                        if (batch.size > 1) {
                            // The fault may be in any of them: each goes alone.
                            active.must += batch.map { it.position }
                        } else {
                            active.unread += batch.single().position
                            if (active.over(batch, wasRead = false)) close(active)?.let { return it }
                        }
                    }
                    else -> throw failure
                }
                continue
            }
            val settled = store.transaction { settle(batch, response, park = restamps >= MAX_RESTAMPS) }
            anchor = settled.anchor
            grow()
            if (settled.restamped) restamps++
            report = report.plus(settled)
            if (found != null) {
                for (entry in batch) {
                    val choice = (entry.edit as? SyncEdit.PutNovel)?.membership
                    if (choice != null && entry.position in settled.taken) found.taken[entry.edit.target] = entry.position
                }
                if (found.over(batch, wasRead = true)) close(found)?.let { return it }
            }
        }
    }

    /** Marks the edits a search found. Returns how many. */
    private suspend fun SyncTransaction.setAside(found: Search): Int {
        var count = 0
        for (position in found.unread) {
            val entry = queued(position - 1, 1).firstOrNull()?.takeIf { it.position == position } ?: continue
            val parked = entry.copy(batch = null, rejection = Rejection.INVALID)
            replace(parked)
            count++
            val edit = entry.edit
            // A later choice for the same novel was taken during the search.
            if (edit is SyncEdit.PutNovel && edit.membership != null && (found.taken[edit.target] ?: 0) > position) {
                dropChoice(parked)
            }
        }
        return count
    }

    /**
     * The push still waiting for an answer, or else a new one: the first sendable
     * edits, with a token saved on each. A push holds one membership choice per
     * novel, so each later choice is sent knowing how the one before it went.
     * A waiting push goes whole, whatever [limit] is.
     *
     * While the service has no room for a full push, the reading places that wait go before
     * the other edits, the newest first: they are what the reader's other devices show next.
     */
    private suspend fun SyncTransaction.nextBatch(limit: Int, skip: Set<Long>): List<QueuedEdit> {
        val head = sendable(MAX_BATCH + skip.size).filter { it.position !in skip }
        // A store may keep its queue back, whatever else it shows of it.
        if (head.isEmpty()) return emptyList()
        // Not always the first of the queue: a place may have gone before older edits. Those
        // follow it while there is little room. Nobody remembers after a restart that there was, so
        // a push that waits with a place in it is always repeated before anything else is sent.
        // One without a place may wait while the edits before it go: when those are refused, its answer
        // shows that the service can read. A pull may pass it meanwhile, see [keepAnswer].
        val waiting = unanswered().let { all -> all.filter { it.batch == all.first().batch } }
        if (waiting.isNotEmpty() && (room < MAX_BATCH || head.first().batch != null || waiting.any { it.edit.placeOf() != null })) return waiting
        val order = if (room < MAX_BATCH && skip.isEmpty()) (newestPlaces(limit) + head).distinctBy { it.position } else head
        val token = SyncIds.random(random)
        val members = HashSet<String>()
        val batch = ArrayList<QueuedEdit>()
        for (entry in order) {
            val edit = entry.edit
            if (entry.batch != null || batch.size == limit) break
            if (edit is SyncEdit.PutNovel && edit.membership != null && !members.add(edit.novelId)) break
            batch += entry.copy(batch = token)
        }
        // A push that is repeated has to list its edits as it did before: by position.
        batch.sortBy { it.position }
        batch.forEach { replace(it) }
        return batch
    }

    /**
     * The places and resumes that wait, the newest first, at most [limit]. One whose novel
     * has an earlier edit that waits is left out: other devices would get a place in a novel
     * they have not heard of.
     */
    private suspend fun SyncTransaction.newestPlaces(limit: Int): List<QueuedEdit> {
        val unsent = HashSet<String>()
        val places = ArrayDeque<QueuedEdit>()
        scan { entry ->
            if (entry.rejection != null) return@scan
            (entry.edit as? SyncEdit.PutNovel)?.let { unsent += it.novelId }
            val novelId = entry.edit.placeOf()
            if (novelId == null || novelId in unsent) return@scan
            places.addFirst(entry)
            if (places.size > limit) places.removeLast()
        }
        return places
    }

    /** The novel an edit gives a reading place or a resume, or null for any other edit. */
    private fun SyncEdit.placeOf(): String? = when (this) {
        is SyncEdit.PutResume -> novelId
        is SyncEdit.PutChapterState -> novelId.takeIf { progress != null }
        else -> null
    }

    private class Settled(
        val answered: Int,
        val parked: Int,
        val restamped: Boolean,
        val taken: List<Long>,
        val anchor: MonotonicAnchor?,
        val fileRefusals: List<BookFileRefusal>,
    )

    private suspend fun SyncTransaction.settle(batch: List<QueuedEdit>, response: PushResponse, park: Boolean): Settled {
        val current = checkNotNull(state())
        var floor = current.floor
        var accepted = current.accepted
        var ahead: Long? = null
        val clockAheadPositions = HashSet<Long>()
        var parked = 0
        val done = ArrayList<Long>()
        val refusals = ArrayList<BookFileRefusal>()
        var stripped = 0
        for ((entry, result) in batch.zip(response.results)) {
            when (result) {
                is EditResult.Accepted -> {
                    floor = Hlc.newest(floor, result.record.hlc)
                    accepted = Hlc.newest(accepted, entry.hlc)
                    // The edit leaves the queue before its record is stored: whatever
                    // keeps the app's tables in step must not read it as still waiting.
                    dequeue(listOf(entry.position))
                    keepAnswer(result.record, current)
                    membershipTaken(entry, result.record)
                    done += entry.position
                }
                is EditResult.Rejected ->
                    if (result.reason != Rejection.CLOCK_AHEAD && fileRefused(entry, result)?.also { refusals += it } != null) {
                        // The rest of the edit goes as it was, in a push of its own.
                        stripped++
                    } else if (result.reason == Rejection.CLOCK_AHEAD && !park) {
                        val serverTime = result.serverTime ?: response.serverTime
                        ahead = if (ahead == null) serverTime else minOf(ahead, serverTime)
                        clockAheadPositions += entry.position
                    } else {
                        replace(entry.copy(batch = null, rejection = result.reason))
                        parked++
                    }
            }
        }
        val wallAt = clock.wallMillis()
        val monoAt = clock.monotonicMillis()
        val genAt = clock.generation()
        var next = current.copy(
            floor = floor, accepted = accepted,
            serverTime = response.serverTime, wallAtServerTime = wallAt,
        )
        ahead?.let { next = restamp(next, it, clockAheadPositions) }
        saveState(next)
        val nextAnchor = monoAt?.let { MonotonicAnchor(response.serverTime, wallAt, it, genAt) }
        return Settled(done.size + parked + stripped, parked, ahead != null, done, nextAnchor, refusals)
    }

    /**
     * The service refused the Book Locker file of a [PutNovel][SyncEdit.PutNovel]. The file
     * leaves the edit, which goes again without it: the novel's other fields are not held
     * back by a file. Null for any other refusal.
     */
    private suspend fun SyncTransaction.fileRefused(entry: QueuedEdit, result: EditResult.Rejected): BookFileRefusal? {
        val edit = entry.edit as? SyncEdit.PutNovel ?: return null
        val file = edit.file ?: return null
        val refusal = BookFileRefusal.of(edit.novelId, file, result) ?: return null
        val rest = edit.copy(file = null)
        if (rest == SyncEdit.PutNovel(rest.novelId, rest.sourceId, rest.novelUrl)) dequeue(listOf(entry.position))
        else replace(entry.copy(edit = rest, batch = null, rejection = null))
        return refusal
    }

    /**
     * Stores the [answer] to an edit. The service answers a repeated push as it did the first
     * time, and a pull may have gone past that by then. What the pull brought is newer, and no
     * later pull brings it again, so it stays: the record it stored, or that there is none any
     * more. A mirror hears of what stays, now that the edit no longer waits.
     *
     * In the middle of a pull of everything, a record that has not come yet may only be further on.
     * So the answer is stored as one from before that pull: whatever still exists comes with it, and
     * what does not is removed at its end.
     */
    private suspend fun SyncTransaction.keepAnswer(answer: SyncRecord, current: SyncState) {
        val held = stored(answer.ref)
        if (held != null && held.record.seq > answer.seq) return put(held.record, held.generation)
        keep(answer, if (current.fullResync) held?.generation ?: (current.generation - 1) else current.generation)
        if (held != null || current.fullResync) return
        if (answer.seq <= (cursorSeq(current.cursor) ?: return)) remove(answer.ref)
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
                if (other.rejection != null) dropChoice(other)
            } else if (other.position > sent.position && held && membership.baseRevision < record.membershipRevision) {
                replace(other.copy(edit = queued.copy(membership = membership.copy(baseRevision = record.membershipRevision))))
            }
        }
    }

    /** Takes an out-of-date membership choice out of a queued edit, and the edit too if nothing else is in it. */
    private suspend fun SyncTransaction.dropChoice(entry: QueuedEdit) {
        val rest = (entry.edit as SyncEdit.PutNovel).copy(membership = null)
        if (rest == SyncEdit.PutNovel(rest.novelId, rest.sourceId, rest.novelUrl)) dequeue(listOf(entry.position))
        else replace(entry.copy(edit = rest))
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
    private suspend fun SyncTransaction.restamp(
        state: SyncState,
        serverTime: Long,
        forced: Set<Long> = emptySet(),
    ): SyncState {
        val limit = serverTime + Hlc.MAX_AHEAD_MILLIS
        var previous = state.accepted
        var last: Hlc? = null
        scan { entry ->
            if (entry.hlc.wallMillis <= limit && entry.position !in forced) {
                previous = Hlc.newest(previous, entry.hlc)
                last = entry.hlc
                return@scan
            }
            // With no bound at all, the device had never heard from the service: now is the best it can say.
            val stamp = (Hlc.newest(previous, entry.notBefore) ?: Hlc(serverTime, 0, "")).after(state.deviceId)
            replace(entry.copy(edit = entry.edit.notAfter(stamp), hlc = stamp, batch = null))
            previous = stamp
            last = stamp
        }
        return state.copy(lastQueued = last ?: state.lastQueued)
    }

    /**
     * Sends the device's pending hidden-categories lock, if any, in a push of its own:
     * no edit, so a lock never shares the fate of an edit's push, nor an edit a lock's.
     * Its token is saved before it goes, as for edits. The answer is stored, and the
     * lock leaves the queue unless the device set another meanwhile. A lock the service
     * finds too far ahead is re-stamped and sent again, up to [MAX_RESTAMPS] times; any
     * other refusal sets it aside.
     */
    private suspend fun pushLock(deviceId: String, start: SyncReport): SyncReport {
        var report = start
        var restamps = 0
        var retokened = false
        while (true) {
            val pending = store.transaction {
                val current = pendingHiddenLock()?.takeIf { it.rejection == null } ?: return@transaction null
                if (current.batch != null) return@transaction current
                current.copy(batch = SyncIds.random(random)).also { savePendingHiddenLock(it) }
            } ?: return report
            val token = checkNotNull(pending.batch)
            val response = try {
                call(deviceId) { remote.push(deviceId, token, emptyList(), StampedHiddenLock(pending.lock, pending.hlc)) }
            } catch (_: UnsupportedOperationException) {
                // A remote that sends no lock keeps it queued for one that does.
                return report
            } catch (failure: SyncRemoteException) {
                when {
                    failure.failure == RemoteFailure.TOKEN_MISMATCH && !retokened -> {
                        retokened = true
                        store.transaction { if (pendingHiddenLock()?.batch == token) savePendingHiddenLock(pending.copy(batch = null)) }
                        continue
                    }
                    // The push held nothing but the lock: the fault is in it.
                    failure.failure == RemoteFailure.INVALID -> {
                        store.transaction { setLockAside(token, Rejection.INVALID) }
                        return report.copy(pushed = report.pushed + 1, rejected = report.rejected + 1)
                    }
                    else -> {
                        if (failure.throttled) {
                            store.transaction { if (pendingHiddenLock()?.batch == token) savePendingHiddenLock(pending.copy(batch = null)) }
                        }
                        throw failure
                    }
                }
            }
            val result = response.hiddenLock
                // Answered without a word on the lock: kept, with its token, for a service that says.
                ?: return report
            val settled = store.transaction { settleLock(pending, token, response, result, park = restamps >= MAX_RESTAMPS) }
            anchor = settled.anchor
            report = report.copy(
                pushed = report.pushed + if (settled.restamped) 0 else 1,
                rejected = report.rejected + if (settled.parked) 1 else 0,
                hiddenLock = settled.stored ?: report.hiddenLock,
            )
            if (!settled.restamped) return report
            restamps++
        }
    }

    private class LockSettled(
        val stored: HiddenLockRecord?,
        val restamped: Boolean,
        val parked: Boolean,
        val anchor: MonotonicAnchor?,
    )

    private suspend fun SyncTransaction.settleLock(
        sent: PendingHiddenLock,
        token: String,
        response: PushResponse,
        result: HiddenLockResult,
        park: Boolean,
    ): LockSettled {
        val current = checkNotNull(state())
        var next = current.copy(serverTime = response.serverTime, wallAtServerTime = clock.wallMillis())
        var stored: HiddenLockRecord? = null
        var restamped = false
        var parked = false
        // Null when the device set another lock meanwhile: that one still goes.
        val still = pendingHiddenLock()?.takeIf { it.batch == token }
        when (result) {
            is HiddenLockResult.Accepted -> {
                next = next.copy(
                    floor = Hlc.newest(next.floor, result.record.hlc),
                    accepted = Hlc.newest(next.accepted, sent.hlc),
                )
                if (still != null) savePendingHiddenLock(null)
                stored = keepLock(result.record)
            }
            is HiddenLockResult.Rejected ->
                if (result.reason == Rejection.CLOCK_AHEAD && !park) {
                    if (still != null) {
                        val serverTime = result.serverTime ?: response.serverTime
                        // As an edit's re-stamp: never later than the device can prove.
                        val stamp = (Hlc.newest(next.accepted, still.notBefore) ?: Hlc(serverTime, 0, "")).after(next.deviceId)
                        savePendingHiddenLock(still.copy(hlc = stamp, batch = null))
                    }
                    restamped = true
                } else {
                    setLockAside(token, result.reason)
                    parked = true
                }
        }
        saveState(next)
        val monoAt = clock.monotonicMillis()
        return LockSettled(
            stored, restamped, parked,
            monoAt?.let { MonotonicAnchor(response.serverTime, next.wallAtServerTime!!, it, clock.generation()) },
        )
    }

    private suspend fun SyncTransaction.setLockAside(token: String, reason: Rejection) {
        val pending = pendingHiddenLock()?.takeIf { it.batch == token } ?: return
        savePendingHiddenLock(pending.copy(batch = null, rejection = reason))
    }

    /**
     * Stores [record] unless the one stored is newer: by stamp, then by place in the
     * sequence. Returns it when stored.
     */
    private suspend fun SyncTransaction.keepLock(record: HiddenLockRecord): HiddenLockRecord? {
        val stored = hiddenLock()
        if (stored != null && (stored.hlc > record.hlc || (stored.hlc == record.hlc && stored.seq >= record.seq))) return null
        saveHiddenLock(record)
        return record
    }

    private suspend fun pull(deviceId: String, start: SyncReport): SyncReport {
        var report = start
        var restarted = false
        // The cursor the service refused, until the first page of the pull that starts again is stored.
        var refused: String? = null
        while (true) {
            val cursor = if (refused == null) store.transaction { checkNotNull(state()).cursor } else null
            val page = try {
                call(deviceId) { noPush { remote.pull(deviceId, cursor, PAGE_SIZE) } }
            } catch (failure: SyncRemoteException) {
                if (failure.failure != RemoteFailure.CURSOR_EXPIRED || cursor == null || restarted) throw failure
                restarted = true
                refused = cursor
                continue
            }
            if (!page.upToDate && page.changes.isEmpty() && page.cursor == cursor) {
                throw SyncRemoteException(RemoteFailure.INVALID, "The pull does not move")
            }
            val taken = store.transaction {
                refused?.let { startAgain(it, page.cursor) }
                take(page)
            }
            refused = null
            anchor = taken.anchor
            report = report.copy(
                pulled = report.pulled + page.changes.size,
                fullResync = report.fullResync || taken.finished,
                hiddenLock = taken.lock ?: report.hiddenLock,
            )
            if (page.upToDate) return report
        }
    }

    /** The first page of a full pull is here: the service refused [refused], and now stands at [cursor]. */
    private suspend fun SyncTransaction.startAgain(refused: String, cursor: String) {
        val current = checkNotNull(state())
        saveState(current.copy(cursor = null, fullResync = true, generation = current.generation + 1))
        if (cursorEpoch(refused) != cursorEpoch(cursor)) accountReset()
    }

    private class Taken(val finished: Boolean, val anchor: MonotonicAnchor?, val lock: HiddenLockRecord? = null)

    /** Stores one page and its cursor together. */
    private suspend fun SyncTransaction.take(page: PullResponse): Taken {
        val current = checkNotNull(state())
        var floor = current.floor
        for (record in page.changes) {
            floor = Hlc.newest(floor, record.hlc)
            keep(record, current.generation)
        }
        // On any page of a pull; taken when newer than the one stored.
        val lock = page.hiddenLock?.let {
            floor = Hlc.newest(floor, it.hlc)
            keepLock(it)
        }
        val finished = current.fullResync && page.upToDate
        if (finished) removeOlderThan(current.generation)
        val wallAt = clock.wallMillis()
        val monoAt = clock.monotonicMillis()
        val genAt = clock.generation()
        saveState(
            current.copy(
                cursor = page.cursor, fullResync = current.fullResync && !page.upToDate, floor = floor,
                serverTime = page.serverTime, wallAtServerTime = wallAt,
            ),
        )
        return Taken(finished, monoAt?.let { MonotonicAnchor(page.serverTime, wallAt, it, genAt) }, lock)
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

        /** Two waits this close, in seconds, are one: time passes between two answers. */
        private const val SAME_WAIT = 10L
    }
}
