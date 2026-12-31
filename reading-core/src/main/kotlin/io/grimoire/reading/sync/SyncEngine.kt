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

    /** Parked library edits only. [SyncEngine.retryRejected] retries these and the hidden lock. */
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

    /**
     * Non-blocking per-mutation extension limit refusals (50 custom repositories or 500
     * installed extensions). Library sync continues unaffected.
     */
    val extensionLimitRefusals: List<ExtensionLimitRefusal> = emptyList(),

    /** Terminal extension rejections, separate from library status. */
    val extensionRejected: Int = 0,

    /** A temporary extension-only failure and the earliest wall time to retry it. */
    val extensionFailure: RemoteFailure? = null,
    val extensionRetryAtMillis: Long? = null,

    /** This call reached an up-to-date pull page, even if it contained no records. */
    val completedPull: Boolean = false,

    /** Source attachments for which the returned novel held another edition or no file. */
    val fileConflicts: List<BookFileConflict> = emptyList(),
)

/** Result of [SyncEngine.seedExtensionsAfterPull]. */
data class ExtensionSeedResult(
    /**
     * True once every queued first-upload edit has received an answer on an enabled service
     * (including limit refusals) or first upload was already complete. False when skipped due
     * to unmet preconditions or interrupted before completion.
     */
    val completed: Boolean,
    /** Number of automatic repo/source edits queued during this call. */
    val queued: Int = 0,
    /** Report from the sync pass if [SyncEngine.seedExtensionsAfterPull] pushed immediately. */
    val report: SyncReport? = null,
)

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
 * - **A repeat can return an old answer.** Sequence checks protect newer records
 *   brought by a pull, including the check before retrying unchanged mark requests.
 *   A push turned away at a rate limit was answered and can go as a new one.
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
    account: String,
    private val device: SyncDevice,
    store: SyncStore,
    internal val remote: SyncRemote,
    internal val clock: SyncClock = SyncClock.SYSTEM,
    internal val random: Random = SecureRandom(),
    /**
     * The [monotonicAnchor] of an engine before this one, if [clock] still counts from
     * the same start. It is used only while it matches the stored server time and the
     * clock's generation, so one that is out of date does nothing.
     */
    initialAnchor: MonotonicAnchor? = null,
    /**
     * Per-device switch deciding whether extension repositories and installed extensions
     * are uploaded. When false, waiting extension edits are discarded and library sync and
     * pulling continue unaffected.
     */
    extensionsEnabled: () -> Boolean = { false },
    /**
     * Whether an edit may carry its source file, asked at each transport dispatch, including replay and
     * token refresh. Such an edit goes alone, and must have nothing else in it. See [SourceFileConsent].
     */
    private val sourceFileConsent: suspend (List<SyncEdit.PutNovel>) -> SourceFileConsent = { edits ->
        SourceFileConsent(edits.mapTo(HashSet()) { it.novelId })
    },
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

    internal val session = SyncRunSession(store, account, extensionsEnabled, random, checksAtTransport = remote is HttpSyncRemote)
    private val store get() = session
    private val extensionLane = ExtensionSync(this)

    /** True once a pull in this run of the engine ended with `upToDate == true`. */
    private var pulledUpToDate = false

    @Volatile
    internal var anchor: MonotonicAnchor? = initialAnchor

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
     *
     * For [SyncEdit.PutRepo] and [SyncEdit.PutSource], enforces the local switch and v5 wire /
     * privacy invariants before touching the outbox (throwing [IllegalArgumentException] with no
     * repository URL in the message when invalid or disabled).
     */
    suspend fun queue(edit: SyncEdit): QueuedEdit {
        val start = session.generation
        if (edit.isExtensionEdit) {
            if (!session.allows(start)) throw IllegalArgumentException("Extension sync is disabled")
            if (validateAndNormalizeExtensionEdit(edit) == null) throw IllegalArgumentException("Invalid extension mutation")
        }
        return store.transaction {
            open()
            require(!edit.isExtensionEdit || session.allows(start)) { "Extension sync is disabled" }
            checkNotNull(queue(edit, clock, anchor)) { "Edit was skipped by outbox coalescing" }
        }.also { if (!edit.isExtensionEdit) signalLibraryWork() }
    }

    /**
     * Stamps and queues [edits] across bounded transactions of at most [chunkSize]
     * edits each, initializing sync state for this account if needed.
     * Invalid or switch-disabled extension edits are skipped without affecting library edits.
     */
    suspend fun queueChunked(edits: Iterable<SyncEdit>, chunkSize: Int = DEFAULT_SEED_CHUNK_SIZE): Int {
        require(chunkSize > 0) { "Chunk size must be positive" }
        val start = session.generation
        store.transaction { open() }
        var total = 0
        for (chunk in edits.asSequence().chunked(chunkSize)) {
            var library = false
            total += try {
                store.transaction {
                    chunk.count { edit ->
                        if (!edit.isExtensionEdit) library = true
                        (!edit.isExtensionEdit || session.allows(start)) && queue(edit, clock, anchor) != null
                    }
                }
            } catch (_: SessionAbortedException) {
                break
            }
            if (library) signalLibraryWork()
        }
        return total
    }

    /**
     * Stamps and queues a read or unread mark for [chapters] of [novelId], deciding
     * automatically between a whole-list [SyncEdit.PutChapterMarks] entry and single
     * [SyncEdit.PutChapterState] edits (see [SyncTransaction.queueChapterMarks]).
     */
    suspend fun markChapters(
        novelId: String,
        read: Boolean,
        cause: ReadCause,
        chapters: List<ChapterMark>,
        firstReadAt: Long? = null,
    ): List<QueuedEdit> = store.transaction {
        open()
        queueChapterMarks(novelId, read, cause, chapters, firstReadAt, clock, anchor)
    }.also { if (it.isNotEmpty()) signalLibraryWork() }

    /** Call after a mirror or app transaction commits new library or hidden-lock work. */
    fun signalLibraryWork() = session.yieldToLibrary()

    /**
     * Pre-validates and queues adding or updating a custom extension repository.
     * Returns null without queueing if local extension sync is off, [indexUrl] is official
     * or local-only, or [publicKey] is non-null and invalid for [ExtensionPlatform.DESKTOP].
     */
    suspend fun queueRepoAdd(
        indexUrl: String,
        platform: ExtensionPlatform,
        name: String? = null,
        publicKey: String? = null,
        onlyIfMissing: Boolean = false,
    ): QueuedEdit? {
        val start = session.generation
        if (!session.allows(start)) return null
        return session.extensionTransaction(start) {
            open()
            queueRepoAdd(indexUrl, platform, name, publicKey, onlyIfMissing, clock, anchor)
        }
    }

    /** Pre-validates and queues removing a custom extension repository by its raw [indexUrl]. */
    suspend fun queueRepoRemove(indexUrl: String): QueuedEdit? {
        val start = session.generation
        if (!session.allows(start)) return null
        return session.extensionTransaction(start) {
            open()
            queueRepoRemove(indexUrl, clock, anchor)
        }
    }

    /** Pre-validates and queues removing a custom extension repository by validated [repoId]. */
    suspend fun queueRepoRemoveById(repoId: String): QueuedEdit? {
        val start = session.generation
        if (!session.allows(start)) return null
        return session.extensionTransaction(start) {
            open()
            queueRepoRemoveById(repoId, clock, anchor)
        }
    }

    /**
     * Pre-validates and queues installing an extension from [repoIndexUrl] (official or eligible custom).
     * Returns null without queueing if local extension sync is off, [packageName] is invalid, or
     * [repoIndexUrl] is local-only.
     */
    suspend fun queueSourceInstall(
        packageName: String,
        repoIndexUrl: String?,
        name: String? = null,
        lang: String? = null,
        onlyIfMissing: Boolean = false,
    ): QueuedEdit? {
        val start = session.generation
        if (!session.allows(start)) return null
        return session.extensionTransaction(start) {
            open()
            queueSourceInstall(packageName, repoIndexUrl, name, lang, onlyIfMissing, clock, anchor)
        }
    }

    /** Pre-validates and queues uninstalling an extension (`installed = false`, metadata stripped). */
    suspend fun queueSourceUninstall(packageName: String): QueuedEdit? {
        val start = session.generation
        if (!session.allows(start)) return null
        return session.extensionTransaction(start) {
            open()
            queueSourceUninstall(packageName, clock, anchor)
        }
    }

    /** Bind a reader action before waiting for the app transaction that queues it. */
    fun captureExtensionAction(): ExtensionAction? {
        val start = session.generation
        return if (session.allows(start)) ExtensionAction(session, start) else null
    }

    /** Ends this engine permanently. Cancel and join the caller before reusing the store on sign-out. */
    suspend fun invalidateExtensionSession(dropEdits: Boolean = true) {
        session.change(signOut = true, enabled = false, discard = dropEdits)
    }

    /** OFF drains the old extension request and clears its queue and attempt. ON starts a new generation. */
    suspend fun onExtensionsSwitchChanged(enabled: Boolean) {
        session.change(signOut = false, enabled = enabled, discard = !enabled)
    }

    /**
     * Suppresses both first upload ([seedExtensionsAfterPull]) and automatic missing-slot fills
     * ([fillMissingPlatformSlots]) for this account across restarts, service pauses, and forced
     * pulls, until the reader turns local extension sync OFF and ON again (Desktop Replace choice).
     */
    suspend fun suppressAutomaticExtensionUploads() = session.suppressAutomaticUploads {
        store.transaction {
            val current = open()
            discardAutomaticUploads()
            saveState(current.copy(extensionsSeeded = false, extensionsSeedInFlight = false, extensionsSeedSuppressed = true))
        }
    }

    /** Starts or resumes a first upload after a completed enabled pull. */
    suspend fun seedExtensionsAfterPull(
        repos: List<LocalExtensionRepo>,
        extensions: List<LocalInstalledExtension>,
        pushNow: Boolean = true,
    ): ExtensionSeedResult = extensionLane.seedExtensionsAfterPull(repos, extensions, pushNow)

    suspend fun fillMissingPlatformSlots(repos: List<LocalExtensionRepo>): Int = extensionLane.fillMissingPlatformSlots(repos)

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
        val coverage = PullCoverage()
        try {
            for (round in 1..MAX_ROUNDS) {
                var refused: SyncRemoteException? = null
                var lockPushed = false
                try {
                    val beforeLock = report.pushed
                    report = pushLock(deviceId, report)
                    lockPushed = report.pushed != beforeLock
                } catch (failure: SyncRemoteException) {
                    if (!failure.throttled) throw failure
                    refused = failure
                }
                var skipPull = false
                var extPausedClockAhead = false
                var extYielded = false
                if (refused == null) {
                    val looked = look(deviceId, report, coverage)
                    report = looked.report
                    val pushed = if (looked.refused != null) looked else push(
                        deviceId, report, looked.mustPull, looked.pushCeiling,
                    ) { report = it }
                    report = pushed.report
                    refused = pushed.refused
                    var anyPushed = pushed.pushedAny
                    var lastCursorOk = pushed.lastCursorOk
                    var mustPull = pushed.mustPull
                    if (refused == null && session.enabled()) {
                        val ext = extensionLane.push(deviceId, report)
                        report = ext.report
                        refused = ext.refused
                        extPausedClockAhead = ext.pausedClockAhead
                        extYielded = ext.yielded
                        if (ext.pushedAny) {
                            anyPushed = true
                            lastCursorOk = ext.lastCursorOk
                        }
                        if (ext.mustPull) mustPull = true
                    }
                    // A mandatory pull checks session ownership when reading its cursor. Only
                    // a candidate for skipping it needs a separate reconciliation check.
                    val maySkip = !lockPushed && refused == null && !extYielded && (
                        (looked.pulledUpToDate && !anyPushed) ||
                            (anyPushed && lastCursorOk && !mustPull)
                        )
                    skipPull = maySkip && store.transaction {
                        sessionState(deviceId)
                        !hasPendingReconcile()
                    }
                }
                if (!skipPull) report = pull(deviceId, report, coverage)
                // The service could not read what was sent, or takes nothing more today. That is
                // an answer, so the pull above was safe to run; the sync still fails.
                refused?.let {
                    throw it.also { failure -> failure.report = report.copy(unsent = hasUnsent() || extPausedClockAhead) }
                }
                if (extPausedClockAhead && !store.transaction { hasLibraryWork() }) return@withLock report.copy(unsent = true)
                // An edit or a lock set meanwhile goes in the next round. A lock already sent
                // waits for the next sync: the service answered it with nothing.
                if (store.transaction { sessionState(deviceId); !hasNextRoundWork() }) break
            }
        } catch (failure: SyncRemoteException) {
            report.keepFileAnswers(failure)
            throw failure
        } catch (_: SessionAbortedException) {
            return@withLock report
        }
        val unsent = try {
            store.transaction {
                sessionState(deviceId)
                hasUnsentInTx()
            }
        } catch (_: SessionAbortedException) {
            false
        }
        if (unsent) report.copy(unsent = true) else report
    }

    /**
     * Pulls every change made elsewhere and sends nothing, for an app that is about to
     * show something, or whose edits the service takes no more of today. It fails as
     * [sync] does. Null, with nothing asked, while a library push is unanswered: only a
     * [sync] can settle that.
     *
     * [SyncReport.unsent] is true when sendable edits or a pending lock remain in the outbox
     * (including changes collected into the outbox by this transaction's mirror hook).
     */
    suspend fun fetch(): SyncReport? = running.withLock {
        val deviceId = store.transaction { open() }.deviceId
        val lockWaits = store.transaction { pendingHiddenLock()?.takeIf { it.rejection == null }?.batch != null }
        if (lockWaits || waiting().unanswered.isNotEmpty()) return@withLock null
        return@withLock try {
            val pulled = pull(deviceId, SyncReport())
            store.transaction {
                val current = sessionState(deviceId)
                val retry = if (session.enabled() && current.features.extensions) {
                    val now = clock.wallMillis()
                    currentAttempt(now).takeIf { it.retryAtMillis > now }
                } else null
                pulled.copy(unsent = hasUnsentInTx(), extensionFailure = retry?.failure, extensionRetryAtMillis = retry?.retryAtMillis)
            }
        } catch (_: SessionAbortedException) {
            SyncReport()
        }
    }

    /** Includes a reader action paused for clock correction. Only actionable work starts another round. */
    suspend fun hasPending(): Boolean = hasUnsent()

    private suspend fun hasUnsent(): Boolean = store.transaction { hasUnsentInTx() }

    private suspend fun SyncTransaction.hasUnsentInTx(): Boolean {
        if (sendable(1).isNotEmpty()) return true
        if (pendingHiddenLock()?.takeIf { it.rejection == null } != null) return true
        return session.enabled() && hasExtensionWork(clock.wallMillis(), includeClockPause = true)
    }

    private suspend fun SyncTransaction.hasLibraryWork(): Boolean =
        sendable(1).isNotEmpty() || pendingHiddenLock()?.let { it.rejection == null && it.batch == null } == true

    private suspend fun SyncTransaction.hasNextRoundWork(): Boolean =
        hasLibraryWork() || session.enabled() && hasActionableExtensionEdits(clock.wallMillis())

    /**
     * Lets library edits and the hidden-categories lock that the service refused be sent again.
     * Returns how many. Extension refusals are never reactivated here: limit refusals complete
     * their attempt and only retry on a new reader action or deliberate re-seed.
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
                if (entry.batch == null && recheckChapters(listOf(entry))) {
                    // A split may have left a safe part in the queue.
                    val rest = queued(entry.position - 1, 1).firstOrNull() ?: return@scan
                    if (rest.position != entry.position) return@scan
                    replace(rest.copy(rejection = null, rejectionDetail = null, rejectionQuotaCode = null))
                    count++
                    return@scan
                }
                replace(entry.copy(rejection = null, rejectionDetail = null, rejectionQuotaCode = null))
                count++
            }
        }
        count
    }

    private suspend fun SyncTransaction.open(): SyncState {
        val current = state() ?: return session.initialState().also { saveState(it) }
        owned(current)
        // A process can die between saving the OFF preference and notifying the engine. This bit
        // avoids querying or deleting from the optional tables on a library-only device.
        if ((current.extensionsActive || current.extensionsSeedInFlight || current.extensionsSeeded ||
                current.extensionsSeedSuppressed) && session.preferenceOff()
        ) {
            return resetExtensionLane(current)
        }
        return current
    }

    private suspend fun SyncTransaction.sessionState(expectedDeviceId: String): SyncState =
        session.requireDevice(state(), expectedDeviceId)

    private fun owned(state: SyncState): SyncState = state.also(session::bind)

    /** Registers on the first call, and again if the service has forgotten the device. */
    internal suspend fun <T> call(
        deviceId: String,
        guard: (() -> Boolean)? = null,
        beforeSend: (suspend () -> Unit)? = null,
        request: suspend () -> T,
    ): T {
        suspend fun register() {
            session.request(deviceId, guard) { noPush { remote.register(deviceId, device) } }
            registered = true
        }
        if (!registered) register()
        return try {
            session.request(deviceId, guard, beforeSend, request)
        } catch (failure: SyncRemoteException) {
            if (failure.failure != RemoteFailure.DEVICE_NOT_REGISTERED) throw failure
            register()
            session.request(deviceId, guard, beforeSend, request)
        }
    }

    /** A rate limit [request] ran into says nothing of a push. */
    internal suspend fun <T> noPush(request: suspend () -> T): T = try {
        request()
    } catch (failure: SyncRemoteException) {
        if (!failure.throttled) throw failure
        throw SyncRemoteException(failure.failure, failure.message, failure, retryAfterSeconds = failure.retryAfterSeconds)
    }

    private class Pushed(
        val report: SyncReport,
        val refused: SyncRemoteException? = null,
        val pushedAny: Boolean = false,
        val lastCursorOk: Boolean = false,
        val mustPull: Boolean = false,
        val pulledUpToDate: Boolean = false,
        val pushCeiling: Long = Long.MAX_VALUE,
    )

    /** One outgoing push selected from the outbox. */
    private sealed interface NextSend {
        val repeated: Boolean

        data class Singles(val entries: List<QueuedEdit>, override val repeated: Boolean) : NextSend

        data class WholeList(val entry: QueuedEdit, override val repeated: Boolean) : NextSend

        data class FallbackSlice(
            val entry: QueuedEdit,
            val start: Int,
            val count: Int,
            override val repeated: Boolean,
        ) : NextSend
    }

    /** Highest outbox position present before the last completed pull began. */
    private class PullCoverage(var through: Long = 0L)

    private class Waiting(
        val unanswered: List<QueuedEdit>, val place: Boolean, val requests: Boolean,
        /** Some edit asked for the pull itself, see [SyncMirror.looksFirst]: also when nothing was pulled yet. */
        val looks: Boolean,
    )

    private suspend fun waiting(through: Long = 0L, ceiling: Long = Long.MAX_VALUE): Waiting {
        val unanswered = ArrayList<QueuedEdit>()
        var place = false
        var requests = false
        var looks = false
        var after = 0L
        while (true) {
            val page = store.transaction {
                queued(after, SCAN_PAGE).also { entries ->
                    // Asked only until one is found.
                    looks = looks || entries.any {
                        it.rejection == null && it.batch == null && it.position > through && it.position <= ceiling && looksFirst(it.edit)
                    }
                }
            }
            for (entry in page) {
                if (entry.rejection != null) continue
                if (entry.batch != null) unanswered += entry
                if (entry.position <= through || entry.position > ceiling) continue
                // A frozen fallback slice can leave an unfrozen tail in the same row.
                if (entry.requestEpoch != null) requests = true
                if (entry.batch == null &&
                    (entry.edit is SyncEdit.PutResume || (entry.edit as? SyncEdit.PutChapterState)?.progress != null)
                ) place = true
            }
            if (page.size < SCAN_PAGE) return Waiting(unanswered, place, requests, looks)
            after = page.last().position
        }
    }

    internal fun pushCursorForSend(state: SyncState): String? =
        if (pulledUpToDate && state.features.pushCursor && !state.fullResync && state.cursor != null) state.cursor else null

    /**
     * Validates a `cursor` returned by `PushChanges`: never moves the cursor back and never
     * crosses epochs. Returns `(cursorToSave, canSkipPostPushPull)`.
     */
    internal fun applyReturnedCursor(
        current: SyncState,
        sentCursor: String?,
        response: PushResponse,
    ): Pair<String?, Boolean> {
        val returned = response.cursor ?: return current.cursor to false
        if (current.fullResync || current.cursor == null) return current.cursor to false
        val curEpoch = cursorEpoch(current.cursor) ?: return current.cursor to false
        val curSeq = cursorSeq(current.cursor) ?: return current.cursor to false
        val retEpoch = cursorEpoch(returned) ?: return current.cursor to false
        val retSeq = cursorSeq(returned) ?: return current.cursor to false
        if (retEpoch != curEpoch || retSeq < curSeq) return current.cursor to false
        val saved = if (retSeq > curSeq) returned else current.cursor
        val canSkip = sentCursor != null && response.features.pushCursor
        return saved to canSkip
    }

    private fun nextSendFromWaiting(waiting: List<QueuedEdit>): NextSend {
        val first = waiting.first()
        if (first.edit is SyncEdit.PutChapterMarks) {
            return if (first.batchSize > 0) NextSend.FallbackSlice(first, first.batchStart, first.batchSize, repeated = true)
            else NextSend.WholeList(first, repeated = true)
        }
        return NextSend.Singles(waiting, repeated = true)
    }

    /**
     * Check for a reset before sending unchanged requests, even on a retry.
     * The pull after a repeat also gives a waiting place the chance to see
     * the other device's place. Edits past the ceiling get their own turn.
     */
    private suspend fun look(deviceId: String, start: SyncReport, coverage: PullCoverage): Pushed {
        val (current, ceiling) = store.transaction {
            val state = sessionState(deviceId)
            state to maxOutboxPosition()
        }
        val waiting = waiting(coverage.through, ceiling)
        val required = current.pullFirst || waiting.requests
        if (!required && !waiting.looks && (!waiting.place || current.cursor == null || current.fullResync)) {
            return Pushed(start, pushCeiling = ceiling)
        }
        // A failed send and a lost answer leave the same frozen batch. Pull
        // first, then repeat its exact edits and token, even if features changed.
        val settled = when {
            waiting.unanswered.isEmpty() -> Pushed(start)
            waiting.unanswered.any { it.requestEpoch != null } -> {
                val checked = pull(deviceId, start, coverage)
                // A reset can discard a whole request-only token or strip its unsent tail.
                val remaining = store.transaction { sessionState(deviceId); unanswered() }
                if (remaining.isEmpty()) Pushed(checked) else pushAgain(deviceId, remaining, checked)
            }
            else -> pushAgain(deviceId, waiting.unanswered, start)
        }
        if (settled.refused != null) return settled
        return try {
            Pushed(pull(deviceId, settled.report, coverage), pulledUpToDate = true, pushCeiling = ceiling)
        } catch (failure: SyncRemoteException) {
            if (required || (failure.failure != RemoteFailure.INVALID && failure.failure != RemoteFailure.CURSOR_EXPIRED)) {
                settled.report.keepFileAnswers(failure)
                throw failure
            }
            Pushed(settled.report, mustPull = true, pushCeiling = ceiling)
        }
    }

    /**
     * Sends [batch], the push still waiting for its answer, again as it was. When the
     * service refuses it whole, its edits wait like any others and go in the pushes that
     * follow, which look for the ones at fault.
     */
    private suspend fun pushAgain(deviceId: String, batch: List<QueuedEdit>, start: SyncReport): Pushed {
        val firstBatch = batch.filter { it.batch == batch.first().batch }
        val send = nextSendFromWaiting(firstBatch)
        val sentCursor = store.transaction { pushCursorForSend(checkNotNull(state())) }
        return when (send) {
            is NextSend.Singles -> {
                val response = try {
                    sendSingles(deviceId, send.entries, sentCursor)
                } catch (_: AttachmentWithdrawn) {
                    return Pushed(start, mustPull = true)
                } catch (failure: SyncRemoteException) {
                    if (!failure.throttled && failure.failure != RemoteFailure.TOKEN_MISMATCH && failure.failure != RemoteFailure.INVALID) throw failure
                    store.transaction { send.entries.forEach { replace(it.copy(batch = null)) } }
                    return Pushed(start, failure.takeIf { it.throttled && !smaller(send.entries.size, it) }, mustPull = true)
                }
                grow()
                val settled = store.transaction { settle(send.entries, response, sentCursor, park = false) }
                anchor = settled.anchor
                Pushed(start.plus(settled), pushedAny = true, mustPull = true)
            }
            is NextSend.WholeList -> {
                val edit = send.entry.edit as SyncEdit.PutChapterMarks
                val response = try {
                    sendWholeList(deviceId, send.entry, sentCursor)
                } catch (_: UnsupportedOperationException) {
                    store.transaction { replace(send.entry.copy(batch = null, fallback = true, batchStart = 0, batchSize = 0)) }
                    return Pushed(start, mustPull = true)
                } catch (failure: SyncRemoteException) {
                    if (!failure.throttled && failure.failure != RemoteFailure.TOKEN_MISMATCH && failure.failure != RemoteFailure.INVALID) throw failure
                    val forceFallback = failure.failure == RemoteFailure.INVALID
                    store.transaction {
                        replace(send.entry.copy(batch = null, fallback = send.entry.fallback || forceFallback, batchStart = 0, batchSize = 0))
                    }
                    return Pushed(start, failure.takeIf { it.throttled && !smaller(edit.chapters.size, it) }, mustPull = true)
                }
                if (response.chapterMarks == null) {
                    val savedAnchor = store.transaction { keepResponseMetadata(response) }
                    anchor = savedAnchor
                    if (!response.features.chapterMarks) {
                        store.transaction { replace(send.entry.copy(batch = null, batchStart = 0, batchSize = 0)) }
                        return Pushed(start, pushedAny = true, mustPull = true)
                    }
                    throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "Push answer omitted chapterMarks")
                }
                grow()
                val settled = settleChapterMarks(send.entry, response, sentCursor, park = false)
                anchor = settled.anchor
                Pushed(start.plus(settled), pushedAny = true, mustPull = true)
            }
            is NextSend.FallbackSlice -> {
                val response = try {
                    sendFallbackSlice(deviceId, send.entry, send.start, send.count, sentCursor)
                } catch (failure: SyncRemoteException) {
                    if (!failure.throttled && failure.failure != RemoteFailure.TOKEN_MISMATCH && failure.failure != RemoteFailure.INVALID) throw failure
                    store.transaction { replace(send.entry.copy(batch = null, batchStart = 0, batchSize = 0)) }
                    return Pushed(start, failure.takeIf { it.throttled && !smaller(send.count, it) }, mustPull = true)
                }
                grow()
                val settled = store.transaction { settleFallbackSlice(send.entry, send.start, send.count, response, sentCursor, park = false) }
                anchor = settled.anchor
                Pushed(start.plus(settled), pushedAny = true, mustPull = true)
            }
        }
    }

    // The attachment edit has already left the outbox. Its answer must survive a later
    // transport failure so the caller can spend the retry once or disarm a losing edition.
    private fun SyncReport.keepFileAnswers(failure: SyncRemoteException) {
        if (failure.report == null && (fileRefusals.isNotEmpty() || fileConflicts.isNotEmpty())) failure.report = this
    }

    private fun SyncReport.plus(settled: Settled) = copy(
        pushed = pushed + settled.answered,
        rejected = rejected + settled.parked,
        fileRefusals = fileRefusals + settled.fileRefusals,
        fileConflicts = fileConflicts + settled.fileConflicts,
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

    private fun QueuedEdit.sourceAttachment() = (edit as? SyncEdit.PutNovel)?.takeIf {
        it.sourceId != LocalBooks.SOURCE_ID && it.file != null
    }

    private class AttachmentWithdrawn : Exception()

    // Consent can change while looking up an access token. The file then leaves its edit, which
    // loses its token. No other edit does: this one is in a push of its own (see [nextBatch]).
    private suspend fun checkAttachment(deviceId: String, entry: QueuedEdit, edit: SyncEdit.PutNovel) {
        val enabled = store.transaction { sessionState(deviceId).features.sourceBookFiles }
        // Nothing may wait from here to the send.
        if (enabled && edit.novelId in standing { sourceFileConsent(listOf(edit)) }) return
        store.transaction {
            sessionState(deviceId)
            stripFile(entry, edit)
        }
        throw AttachmentWithdrawn()
    }

    /** Sends [batch] of single edits under the token its edits carry. */
    internal suspend fun sendSingles(
        deviceId: String,
        batch: List<QueuedEdit>,
        cursor: String?,
        guard: (() -> Boolean)? = null,
    ): PushResponse {
        val token = checkNotNull(batch.first().batch)
        val stamped = batch.map { StampedEdit(it.edit, it.hlc) }
        val only = batch.singleOrNull()
        val attached = only?.sourceAttachment()
        val check: (suspend () -> Unit)? = if (only != null && attached != null) {
            { checkAttachment(deviceId, only, attached) }
        } else null
        val answer = call(deviceId, guard, check) {
            if (cursor == null) remote.push(deviceId, token, stamped)
            else remote.push(deviceId, token, stamped, hiddenLock = null, cursor = cursor, chapterMarks = null)
        }
        if (answer.results.size != batch.size) {
            throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "${answer.results.size} results for ${batch.size} edits")
        }
        return answer
    }

    /** Sends one whole-list [entry] under its saved token. */
    private suspend fun sendWholeList(deviceId: String, entry: QueuedEdit, cursor: String?): PushResponse {
        val token = checkNotNull(entry.batch)
        val edit = entry.edit as SyncEdit.PutChapterMarks
        val marks = ChapterMarks(edit.novelId, edit.read, edit.cause, entry.hlc, edit.firstReadAt, edit.chapters)
        return call(deviceId) {
            remote.push(deviceId, token, emptyList(), hiddenLock = null, cursor = cursor, chapterMarks = marks)
        }
    }

    /** Sends [count] chapters starting at [start] from a fallback [PutChapterMarks][SyncEdit.PutChapterMarks] entry as single edits. */
    private suspend fun sendFallbackSlice(
        deviceId: String,
        entry: QueuedEdit,
        start: Int,
        count: Int,
        cursor: String?,
    ): PushResponse {
        val token = checkNotNull(entry.batch)
        val edit = entry.edit as SyncEdit.PutChapterMarks
        val slice = edit.chapters.subList(start, start + count)
        val stamped = slice.map { StampedEdit(edit.asSingle(it), entry.hlc) }
        val answer = call(deviceId) {
            if (cursor == null) remote.push(deviceId, token, stamped)
            else remote.push(deviceId, token, stamped, hiddenLock = null, cursor = cursor, chapterMarks = null)
        }
        if (answer.results.size != count) {
            throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "${answer.results.size} results for $count edits")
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
        /** Positions of the single edits that still have to go alone. */
        val must = HashSet<Long>()

        /** Positions of the single edits refused alone. */
        val unread = LinkedHashSet<Long>()

        /** Chapters of fallback lists that still have to go alone (position -> chapter URLs). */
        val mustChapters = HashMap<Long, MutableSet<String>>()

        /** Chapters of fallback lists refused alone (position -> chapter URLs). */
        val unreadChapters = HashMap<Long, LinkedHashSet<String>>()

        /** Membership choices the service took meanwhile, by novel: the position of the latest. */
        val taken = HashMap<RecordRef, Long>()
        var read = false
        var tried = 0

        private fun allDone(): Boolean = must.isEmpty() && mustChapters.values.all { it.isEmpty() }

        /**
         * The service named the edits at fault in a push, so it can read, and those
         * edits need not go alone. The rest of the refused push still does: a name
         * says nothing of them. True when the search is over.
         */
        fun named(positions: Collection<Long>): Boolean {
            read = true
            must -= positions.toSet()
            return allDone()
        }

        fun namedChapters(position: Long, urls: Collection<String>): Boolean {
            read = true
            mustChapters[position]?.removeAll(urls.toSet())
            return allDone()
        }

        /** Counts a push the service answered, or an edit it refused alone. True when the search is over. */
        fun over(push: List<QueuedEdit>, wasRead: Boolean): Boolean {
            tried++
            push.forEach { must -= it.position }
            if (wasRead) read = true
            return if (read) allDone() else tried >= MAX_BATCH
        }

        fun overChapters(position: Long, urls: Collection<String>, wasRead: Boolean): Boolean {
            tried++
            mustChapters[position]?.removeAll(urls.toSet())
            if (wasRead) read = true
            return if (read) allDone() else tried >= MAX_BATCH
        }
    }

    private suspend fun push(
        deviceId: String,
        start: SyncReport,
        hadRepeatOrRefusal: Boolean = false,
        pushCeiling: Long = Long.MAX_VALUE,
        onSettled: (SyncReport) -> Unit,
    ): Pushed {
        var report = start
        var restamps = 0
        var retokened = false
        var search: Search? = null
        var pushedAny = false
        var lastCursorOk = false
        var mustPull = hadRepeatOrRefusal
        val throttledLists = HashSet<Long>()
        var lastListThrottle: SyncRemoteException? = null

        suspend fun retrySmaller(size: Int, failure: SyncRemoteException): Boolean {
            if (!smaller(size, failure)) return false
            // A throttle can be followed by another push in this very round.
            // Check before nextBatch freezes a new token or a smaller slice.
            if (waiting(ceiling = pushCeiling).requests) report = pull(deviceId, report)
            return true
        }

        /** Ends a search. Returns what to stop the push with, or null to go on. */
        suspend fun close(found: Search): Pushed? {
            search = null
            if (!found.read) return Pushed(report, found.refused, pushedAny, lastCursorOk = false, mustPull = true)
            val aside = store.transaction { setAside(found) }
            report = report.copy(pushed = report.pushed + aside, rejected = report.rejected + aside)
            return null
        }

        while (true) {
            val found = search
            val (next, sentCursor) = store.transaction {
                val state = sessionState(deviceId)
                val send = nextBatch(
                    limit = if (found == null) room else 1,
                    skip = found?.unread.orEmpty() + throttledLists,
                    skipChapters = found?.unreadChapters.orEmpty(),
                    chapterMarksSupported = state.features.chapterMarks,
                    searching = found != null,
                    pushCeiling = pushCeiling,
                )
                send to pushCursorForSend(state)
            }
            // A search that runs out of edits has nothing left to compare with.
            if (next == null) {
                return Pushed(report, found?.refused ?: lastListThrottle, pushedAny, lastCursorOk, mustPull)
            }
            if (next.repeated) mustPull = true
            when (next) {
                is NextSend.Singles -> {
                    val batch = next.entries
                    val response = try {
                        sendSingles(deviceId, batch, sentCursor)
                    } catch (_: AttachmentWithdrawn) {
                        mustPull = true
                        continue
                    } catch (failure: SyncRemoteException) {
                        mustPull = true
                        lastCursorOk = false
                        when {
                            failure.throttled -> {
                                store.transaction { batch.forEach { replace(it.copy(batch = null)) } }
                                // Ends: every push but a single edit makes the next smaller, and each one taken uses up room.
                                if (!retrySmaller(batch.size, failure)) {
                                    return Pushed(report, failure, pushedAny, lastCursorOk = false, mustPull = true)
                                }
                            }
                            failure.failure == RemoteFailure.TOKEN_MISMATCH && !retokened -> {
                                retokened = true
                                store.transaction { batch.forEach { replace(it.copy(batch = null)) } }
                            }
                            failure.failure == RemoteFailure.INVALID -> {
                                val named = failure.unreadable.filter { it in batch.indices }.toSet()
                                store.transaction {
                                    batch.forEachIndexed { at, entry ->
                                        replace(entry.copy(batch = null, rejection = Rejection.INVALID.takeIf { at in named }))
                                    }
                                }
                                if (named.isNotEmpty()) {
                                    report = report.copy(pushed = report.pushed + named.size, rejected = report.rejected + named.size)
                                    if (found != null && found.named(named.map { batch[it].position })) close(found)?.let { return it }
                                    continue
                                }
                                val active = found ?: Search(failure).also { search = it }
                                if (batch.size > 1) {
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
                    pushedAny = true
                    val settled = store.transaction { settle(batch, response, sentCursor, park = restamps >= MAX_RESTAMPS) }
                    anchor = settled.anchor
                    grow()
                    if (settled.restamped) restamps++
                    if (settled.hadRefusal) mustPull = true
                    lastCursorOk = settled.cursorOk && !next.repeated && !settled.hadRefusal
                    report = report.plus(settled)
                    onSettled(report)
                    if (found != null) {
                        for (entry in batch) {
                            val choice = (entry.edit as? SyncEdit.PutNovel)?.membership
                            if (choice != null && entry.position in settled.taken) found.taken[entry.edit.target] = entry.position
                        }
                        if (found.over(batch, wasRead = true)) close(found)?.let { return it }
                    }
                }
                is NextSend.WholeList -> {
                    val entry = next.entry
                    val edit = entry.edit as SyncEdit.PutChapterMarks
                    val response = try {
                        sendWholeList(deviceId, entry, sentCursor)
                    } catch (_: UnsupportedOperationException) {
                        mustPull = true
                        lastCursorOk = false
                        store.transaction { replace(entry.copy(batch = null, fallback = true, batchStart = 0, batchSize = 0)) }
                        continue
                    } catch (failure: SyncRemoteException) {
                        mustPull = true
                        lastCursorOk = false
                        when {
                            failure.throttled -> {
                                store.transaction { replace(entry.copy(batch = null, batchStart = 0, batchSize = 0)) }
                                throttledLists += entry.position
                                lastListThrottle = failure
                                val hasPlace = store.transaction { newestPlaces(1, pushCeiling).isNotEmpty() }
                                if (hasPlace && retrySmaller(edit.chapters.size, failure)) continue
                                return Pushed(report, failure, pushedAny, lastCursorOk = false, mustPull = true)
                            }
                            failure.failure == RemoteFailure.TOKEN_MISMATCH && !retokened -> {
                                retokened = true
                                store.transaction { replace(entry.copy(batch = null, batchStart = 0, batchSize = 0)) }
                            }
                            failure.failure == RemoteFailure.INVALID -> {
                                // Section 2: on any ValidationException, send the chapters as single edits with
                                // the list's stamp, in the list's place in the queue.
                                store.transaction {
                                    replace(entry.copy(batch = null, fallback = true, batchStart = 0, batchSize = 0))
                                }
                            }
                            else -> throw failure
                        }
                        continue
                    }
                    pushedAny = true
                    if (response.chapterMarks == null) {
                        // Section 2: dequeue only when `chapterMarks` is in the answer.
                        val savedAnchor = store.transaction { keepResponseMetadata(response) }
                        anchor = savedAnchor
                        mustPull = true
                        lastCursorOk = false
                        if (!response.features.chapterMarks) {
                            store.transaction { replace(entry.copy(batch = null, batchStart = 0, batchSize = 0)) }
                            continue
                        }
                        throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "Push answer omitted chapterMarks")
                    }
                    val settled = settleChapterMarks(entry, response, sentCursor, park = restamps >= MAX_RESTAMPS)
                    anchor = settled.anchor
                    grow()
                    if (settled.restamped) restamps++
                    if (settled.hadRefusal) mustPull = true
                    lastCursorOk = settled.cursorOk && !next.repeated && !settled.hadRefusal
                    report = report.plus(settled)
                }
                is NextSend.FallbackSlice -> {
                    val entry = next.entry
                    val edit = entry.edit as SyncEdit.PutChapterMarks
                    val sliceUrls = edit.chapters.subList(next.start, next.start + next.count).map { it.chapterUrl }
                    val response = try {
                        sendFallbackSlice(deviceId, entry, next.start, next.count, sentCursor)
                    } catch (failure: SyncRemoteException) {
                        mustPull = true
                        lastCursorOk = false
                        when {
                            failure.throttled -> {
                                store.transaction { replace(entry.copy(batch = null, batchStart = 0, batchSize = 0)) }
                                if (!retrySmaller(next.count, failure)) {
                                    return Pushed(report, failure, pushedAny, lastCursorOk = false, mustPull = true)
                                }
                            }
                            failure.failure == RemoteFailure.TOKEN_MISMATCH && !retokened -> {
                                retokened = true
                                store.transaction { replace(entry.copy(batch = null, batchStart = 0, batchSize = 0)) }
                            }
                            failure.failure == RemoteFailure.INVALID -> {
                                val named = failure.unreadable.filter { it in 0 until next.count }.toSet()
                                if (named.isNotEmpty()) {
                                    val namedUrls = named.map { sliceUrls[it] }
                                    store.transaction {
                                        parkFallbackChapters(entry, named.map { next.start + it }.toSet(), Rejection.INVALID)
                                    }
                                    report = report.copy(pushed = report.pushed + named.size, rejected = report.rejected + named.size)
                                    if (found != null && found.namedChapters(entry.position, namedUrls)) close(found)?.let { return it }
                                    continue
                                }
                                store.transaction { replace(entry.copy(batch = null, batchStart = 0, batchSize = 0)) }
                                val active = found ?: Search(failure).also { search = it }
                                if (next.count > 1) {
                                    active.mustChapters.getOrPut(entry.position) { HashSet() } += sliceUrls
                                } else {
                                    val url = sliceUrls.single()
                                    active.unreadChapters.getOrPut(entry.position) { LinkedHashSet() } += url
                                    if (active.overChapters(entry.position, sliceUrls, wasRead = false)) close(active)?.let { return it }
                                }
                            }
                            else -> throw failure
                        }
                        continue
                    }
                    pushedAny = true
                    val settled = store.transaction {
                        settleFallbackSlice(entry, next.start, next.count, response, sentCursor, park = restamps >= MAX_RESTAMPS)
                    }
                    anchor = settled.anchor
                    grow()
                    if (settled.restamped) restamps++
                    if (settled.hadRefusal) mustPull = true
                    lastCursorOk = settled.cursorOk && !next.repeated && !settled.hadRefusal
                    report = report.plus(settled)
                    onSettled(report)
                    if (found != null && found.overChapters(entry.position, sliceUrls, wasRead = true)) close(found)?.let { return it }
                }
            }
        }
    }

    /** Moves [indices] out of a fallback [PutChapterMarks][SyncEdit.PutChapterMarks] entry into set-aside single edits. */
    private suspend fun SyncTransaction.parkFallbackChapters(
        entry: QueuedEdit,
        indices: Set<Int>,
        reason: Rejection,
    ) {
        val edit = entry.edit as SyncEdit.PutChapterMarks
        val unchanged = decodeUnchangedMask(entry.unchangedIndices, edit.chapters.size)
        val remaining = ArrayList<ChapterMark>(edit.chapters.size - indices.size)
        for ((index, mark) in edit.chapters.withIndex()) {
            if (index in indices) {
                val isUnchanged = entry.requestEpoch != null && index in unchanged
                val parked = enqueue(
                    edit.asSingle(mark), entry.hlc, entry.notBefore,
                    queuedWallMillis = null,
                    requestEpoch = if (isUnchanged) entry.requestEpoch else null,
                    unchangedIndices = if (isUnchanged) ALL_UNCHANGED_MASK else null,
                )
                replace(parked.copy(rejection = reason))
            } else {
                remaining += mark
            }
        }
        if (remaining.isEmpty()) {
            dequeue(listOf(entry.position))
        } else {
            val nextMask = remapUnchangedMaskAfterRemoval(entry.unchangedIndices, edit.chapters.size, indices)
            replace(
                entry.copy(
                    edit = edit.copy(chapters = remaining),
                    batch = null,
                    batchStart = 0,
                    batchSize = 0,
                    requestEpoch = if (nextMask != null) entry.requestEpoch else null,
                    unchangedIndices = nextMask,
                ),
            )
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
        for ((position, urls) in found.unreadChapters) {
            if (urls.isEmpty()) continue
            val entry = queued(position - 1, 1).firstOrNull()?.takeIf { it.position == position } ?: continue
            val edit = entry.edit as? SyncEdit.PutChapterMarks ?: continue
            val indices = edit.chapters.indices.filterTo(HashSet()) { edit.chapters[it].chapterUrl in urls }
            if (indices.isNotEmpty()) {
                parkFallbackChapters(entry, indices, Rejection.INVALID)
                count += indices.size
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
     * The details of a source's file go alone. They can still be taken back before a push is
     * repeated, and the other edits of that push would lose their token with them: one the
     * service took already would count as a new one, and lift an old choice made after it.
     *
     * A whole-list [SyncEdit.PutChapterMarks] goes alone when [chapterMarksSupported] and not
     * in fallback mode; otherwise its chapters go as single edits in its place in the queue.
     *
     * While the service has no room for a full push, the reading places that wait go before
     * the other edits, the newest first: they are what the reader's other devices show next.
     */
    private suspend fun SyncTransaction.nextBatch(
        limit: Int,
        skip: Set<Long>,
        skipChapters: Map<Long, Set<String>>,
        chapterMarksSupported: Boolean,
        searching: Boolean,
        pushCeiling: Long = Long.MAX_VALUE,
    ): NextSend? {
        while (true) {
            val head = sendable(MAX_BATCH + skip.size).filter { it.position !in skip }
            // A store may keep its queue back, whatever else it shows of it.
            if (head.isEmpty()) return null
            val waiting = unanswered().let { all -> if (all.isEmpty()) emptyList() else all.filter { it.batch == all.first().batch } }
            if (waiting.isNotEmpty() && (room < MAX_BATCH || head.first().batch != null || waiting.any { it.edit.placeOf() != null })) {
                return nextSendFromWaiting(waiting)
            }
            // Only send fresh edits present at the start of this round's look() so newly queued places
            // or resumes wait for the next round's pre-pull before pushing.
            val cappedHead = head.filter { it.position <= pushCeiling }
            if (cappedHead.isEmpty()) return null
            val order = if (room < MAX_BATCH && !searching) {
                (newestPlaces(limit, pushCeiling).filter { it.position !in skip } + cappedHead).distinctBy { it.position }
            } else cappedHead
            val first = order.firstOrNull { entry ->
                if (entry.batch != null) return@firstOrNull false
                val marks = entry.edit as? SyncEdit.PutChapterMarks ?: return@firstOrNull true
                val skipped = skipChapters[entry.position].orEmpty()
                marks.chapters.any { it.chapterUrl !in skipped }
            } ?: return null

            if (first.edit is SyncEdit.PutChapterMarks) {
                if (recheckChapters(listOf(first))) continue
                val token = SyncIds.random(random)
                val marks = first.edit
                if (!first.fallback && chapterMarksSupported && skipChapters.isEmpty()) {
                    val updated = first.copy(batch = token, batchStart = 0, batchSize = 0)
                    replace(updated)
                    return NextSend.WholeList(updated, repeated = false)
                }
                val skipped = skipChapters[first.position].orEmpty()
                val start = marks.chapters.indexOfFirst { it.chapterUrl !in skipped }
                if (start < 0) return null
                val maxContiguous = if (skipped.isEmpty()) marks.chapters.size - start else 1
                val count = minOf(limit, maxContiguous)
                val updated = first.copy(batch = token, batchStart = start, batchSize = count)
                replace(updated)
                return NextSend.FallbackSlice(updated, start, count, repeated = false)
            }

            val startIndex = order.indexOfFirst { it.position == first.position }
            val members = HashSet<String>()
            val batch = ArrayList<QueuedEdit>()
            for (i in startIndex until order.size) {
                val entry = order[i]
                val edit = entry.edit
                if (entry.batch != null || batch.size == limit || edit is SyncEdit.PutChapterMarks) break
                if (batch.isNotEmpty() && (entry.sourceAttachment() != null || batch.last().sourceAttachment() != null)) break
                if (edit is SyncEdit.PutNovel && edit.membership != null && !members.add(edit.novelId)) break
                batch += entry
            }
            if (batch.isEmpty()) return null
            // A push that is repeated has to list its edits as it did before: by position.
            batch.sortBy { it.position }
            if (recheckChapters(batch)) continue
            val token = SyncIds.random(random)
            for (i in batch.indices) {
                batch[i] = batch[i].copy(batch = token)
                replace(batch[i])
            }
            return NextSend.Singles(batch, repeated = false)
        }
    }

    /**
     * The places and resumes that wait, the newest first, at most [limit]. One whose novel
     * has an earlier edit that waits is left out: other devices would get a place in a novel
     * they have not heard of.
     */
    private suspend fun SyncTransaction.newestPlaces(limit: Int, pushCeiling: Long = Long.MAX_VALUE): List<QueuedEdit> {
        val unsent = HashSet<String>()
        val places = ArrayDeque<QueuedEdit>()
        scan { entry ->
            if (entry.rejection != null || entry.position > pushCeiling) return@scan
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
        val hadRefusal: Boolean = false,
        val cursorOk: Boolean = false,
        val fileConflicts: List<BookFileConflict> = emptyList(),
    )

    private suspend fun SyncTransaction.keepResponseMetadata(response: PushResponse): MonotonicAnchor? {
        val current = checkNotNull(state())
        val wallAt = clock.wallMillis()
        val monoAt = clock.monotonicMillis()
        val genAt = clock.generation()
        saveState(current.copy(serverTime = response.serverTime, wallAtServerTime = wallAt, features = response.features))
        return monoAt?.let { MonotonicAnchor(response.serverTime, wallAt, it, genAt) }
    }

    private suspend fun SyncTransaction.settle(
        batch: List<QueuedEdit>,
        response: PushResponse,
        sentCursor: String?,
        park: Boolean,
    ): Settled {
        val current = checkNotNull(state())
        var floor = current.floor
        var accepted = current.accepted
        var ahead: Long? = null
        val clockAheadPositions = HashSet<Long>()
        var parked = 0
        val done = ArrayList<Long>()
        val refusals = ArrayList<BookFileRefusal>()
        val conflicts = ArrayList<BookFileConflict>()
        var stripped = 0
        var anyRejected = false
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
                    // Even APPLIED can mean only the rating or membership won.
                    val edit = entry.edit as? SyncEdit.PutNovel
                    if (edit?.file != null && edit.sourceId != LocalBooks.SOURCE_ID) {
                        val held = (result.record as? SyncRecord.Novel)?.file
                        if (!edit.file.sameEdition(held)) conflicts += BookFileConflict(edit.novelId, edit.file, held)
                    }
                    done += entry.position
                }
                is EditResult.Rejected -> {
                    anyRejected = true
                    if (result.reason != Rejection.CLOCK_AHEAD && fileRefused(entry, result, response.features)?.also { refusals += it } != null) {
                        // The rest of the edit goes as it was, in a push of its own.
                        stripped++
                    } else if (result.reason == Rejection.CLOCK_AHEAD && !park) {
                        val serverTime = result.serverTime ?: response.serverTime
                        ahead = if (ahead == null) serverTime else minOf(ahead, serverTime)
                        clockAheadPositions += entry.position
                    } else {
                        replace(
                            entry.copy(
                                batch = null,
                                rejection = result.reason,
                                rejectionDetail = result.detail,
                                rejectionQuotaCode = result.quotaCode,
                            ),
                        )
                        parked++
                    }
                }
            }
        }
        val wallAt = clock.wallMillis()
        val monoAt = clock.monotonicMillis()
        val genAt = clock.generation()
        val (nextCursor, cursorOk) = applyReturnedCursor(current, sentCursor, response)
        var next = current.copy(
            cursor = nextCursor, floor = floor, accepted = accepted,
            serverTime = response.serverTime, wallAtServerTime = wallAt, features = response.features,
        )
        ahead?.let { next = restamp(next, it, clockAheadPositions) }
        saveState(next)
        val nextAnchor = monoAt?.let { MonotonicAnchor(response.serverTime, wallAt, it, genAt) }
        return Settled(
            done.size + parked + stripped, parked, ahead != null, done, nextAnchor, refusals,
            hadRefusal = anyRejected || conflicts.isNotEmpty(), cursorOk = cursorOk && !anyRejected,
            fileConflicts = conflicts,
        )
    }

    /**
     * Settles one whole-list [SyncEdit.PutChapterMarks] response in bounded transactions of at
     * most [PULL_CHUNK_SIZE] chapters so large lists never monopolize the database writer lock.
     *
     * Intermediate chunks run under [SyncTransaction.withSettlingOutboxPosition] without
     * dequeuing [entry] or advancing the cursor, so an interruption replays idempotently.
     * The final chunk atomically dequeues [entry], parks any refused positions, settles the
     * remaining chapters, and updates `sync_state` (including `cursor`).
     */
    private suspend fun settleChapterMarks(
        entry: QueuedEdit,
        response: PushResponse,
        sentCursor: String?,
        park: Boolean,
    ): Settled {
        val edit = entry.edit as SyncEdit.PutChapterMarks
        val result = checkNotNull(response.chapterMarks)

        if (result is ChapterMarksResult.Rejected) {
            return store.transaction {
                val current = checkNotNull(state())
                val wallAt = clock.wallMillis()
                val monoAt = clock.monotonicMillis()
                val genAt = clock.generation()
                val nextAnchor = monoAt?.let { MonotonicAnchor(response.serverTime, wallAt, it, genAt) }
                if (result.reason == Rejection.CLOCK_AHEAD && !park) {
                    val serverTime = result.serverTime ?: response.serverTime
                    var next = current.copy(serverTime = response.serverTime, wallAtServerTime = wallAt, features = response.features)
                    next = restamp(next, serverTime, forced = setOf(entry.position))
                    saveState(next)
                    Settled(0, 0, restamped = true, emptyList(), nextAnchor, emptyList(), hadRefusal = true, cursorOk = false)
                } else {
                    replace(entry.copy(batch = null, batchStart = 0, batchSize = 0, rejection = result.reason))
                    saveState(current.copy(serverTime = response.serverTime, wallAtServerTime = wallAt, features = response.features))
                    Settled(1, 1, restamped = false, emptyList(), nextAnchor, emptyList(), hadRefusal = true, cursorOk = false)
                }
            }
        }

        val applied = (result as ChapterMarksResult.Applied).applied
        val refusedByPos = LinkedHashMap<Int, Pair<Rejection, String?>>()
        for (group in applied.refused) {
            for (pos in group.chapters) {
                if (pos in edit.chapters.indices && pos !in refusedByPos) {
                    refusedByPos[pos] = group.reason to group.quotaCode
                }
            }
        }
        val recordById = applied.records.associateBy { it.chapterId }
        val absentPositions = applied.absent.toSet()
        val anyAccepted = refusedByPos.size < edit.chapters.size
        val chunks = (0 until edit.chapters.size).chunked(PULL_CHUNK_SIZE)
        var highestFloor: Hlc? = null

        for (chunkIdx in 0 until chunks.lastIndex) {
            val sliceFloor = store.transaction {
                withSettlingOutboxPosition(entry.position) {
                    val current = checkNotNull(state())
                    val f = applyChapterMarksSlice(
                        entry, edit, applied, current, chunks[chunkIdx], refusedByPos, absentPositions, recordById,
                    )
                    if (f != current.floor) saveState(current.copy(floor = f))
                    f
                }
            }
            highestFloor = Hlc.newest(highestFloor, sliceFloor)
        }

        return store.transaction {
            val current = checkNotNull(state())
            // Dequeue before storing/reconciling the final chunk so mirrors know the list is gone.
            dequeue(listOf(entry.position))
            val unchangedSet = decodeUnchangedMask(entry.unchangedIndices, edit.chapters.size)
            for ((pos, why) in refusedByPos) {
                val isUnchanged = entry.requestEpoch != null && pos in unchangedSet
                val queued = enqueue(
                    edit.asSingle(edit.chapters[pos]), entry.hlc, entry.notBefore,
                    queuedWallMillis = null,
                    requestEpoch = if (isUnchanged) entry.requestEpoch else null,
                    unchangedIndices = if (isUnchanged) ALL_UNCHANGED_MASK else null,
                )
                replace(queued.copy(rejection = why.first, rejectionQuotaCode = why.second))
            }
            var floor = Hlc.newest(current.floor, highestFloor)
            var accepted = current.accepted
            if (anyAccepted) accepted = Hlc.newest(accepted, entry.hlc)
            if (applied.pullNeeded && anyAccepted) floor = Hlc.newest(floor, entry.hlc)

            floor = Hlc.newest(
                floor,
                applyChapterMarksSlice(
                    entry, edit, applied, current, chunks.last(), refusedByPos, absentPositions, recordById,
                ),
            )

            val wallAt = clock.wallMillis()
            val monoAt = clock.monotonicMillis()
            val genAt = clock.generation()
            val nextAnchor = monoAt?.let { MonotonicAnchor(response.serverTime, wallAt, it, genAt) }
            val hasRefused = refusedByPos.isNotEmpty()
            val (nextCursor, cursorOk) = if (applied.pullNeeded) {
                current.cursor to false
            } else {
                applyReturnedCursor(current, sentCursor, response)
            }
            saveState(
                current.copy(
                    cursor = nextCursor,
                    floor = floor,
                    accepted = accepted,
                    serverTime = response.serverTime,
                    wallAtServerTime = wallAt,
                    features = response.features,
                ),
            )
            Settled(
                answered = edit.chapters.size,
                parked = refusedByPos.size,
                restamped = false,
                taken = emptyList(),
                anchor = nextAnchor,
                fileRefusals = emptyList(),
                hadRefusal = applied.pullNeeded || hasRefused,
                cursorOk = !applied.pullNeeded && cursorOk && !hasRefused,
            )
        }
    }

    private suspend fun SyncTransaction.applyChapterMarksSlice(
        entry: QueuedEdit,
        edit: SyncEdit.PutChapterMarks,
        applied: ChapterMarksApplied,
        current: SyncState,
        indices: List<Int>,
        refusedByPos: Map<Int, Pair<Rejection, String?>>,
        absentPositions: Set<Int>,
        recordById: Map<String, SyncRecord.ChapterState>,
    ): Hlc? {
        var floor = current.floor
        val pendingForPull = if (applied.pullNeeded) ArrayList<PendingReconcileChapter>(indices.size) else null
        for (pos in indices) {
            if (pos in refusedByPos) continue
            val chapter = edit.chapters[pos]
            val chapterId = SyncIds.chapterId(edit.novelId, chapter.chapterUrl)
            val ref = RecordRef(RecordKind.CHAPTER_STATE, chapterId)
            if (pos in absentPositions) {
                val heldStored = stored(ref)
                if (heldStored != null) {
                    val newerHeld = (applied.seqs != null && heldStored.record.seq > applied.seqs.last) ||
                        heldStored.record.hlc > entry.hlc
                    if (newerHeld) {
                        val heldCh = heldStored.record as? SyncRecord.ChapterState
                        if (heldCh != null) reconcileChapter(heldCh, heldStored.generation)
                        else put(heldStored.record, heldStored.generation)
                    } else {
                        remove(ref)
                    }
                } else {
                    chapterAbsent(edit.novelId, chapterId, chapter.chapterUrl)
                }
                continue
            }
            val returned = recordById[chapterId]
            if (returned != null) {
                floor = Hlc.newest(floor, returned.hlc)
                keepAnswer(returned, current)
                continue
            }
            if (applied.pullNeeded) {
                // Leave stored records untouched and defer reconciliation until AFTER the required
                // follow-up pull completes, so pre-pull cached rows can never end a later private mark.
                pendingForPull!!.add(PendingReconcileChapter(chapterId, edit.novelId, chapter.chapterUrl))
                continue
            }
            val heldStored = stored(ref)
            val held = heldStored?.record as? SyncRecord.ChapterState
            val seq = applied.seqs?.last
            if (seq == null) {
                if (held != null) reconcileChapter(held, heldStored.generation)
                else if (heldStored != null) put(heldStored.record, heldStored.generation)
                floor = Hlc.newest(floor, entry.hlc)
            } else if (heldStored != null && heldStored.record.seq > seq) {
                if (held != null) reconcileChapter(held, heldStored.generation)
                else put(heldStored.record, heldStored.generation)
            } else {
                val sentTitle = SyncLimits.chapterTitle(chapter.chapterTitle)
                val sentNumber = SyncLimits.chapterNumber(chapter.chapterNumber)
                val hasSentLabel = sentTitle != null || sentNumber != null
                val answer = SyncRecord.ChapterState(
                    chapterId = chapterId,
                    novelId = edit.novelId,
                    chapterUrl = chapter.chapterUrl,
                    read = edit.read,
                    firstReadAt = listOfNotNull(held?.firstReadAt, edit.firstReadAt).minOrNull(),
                    progress = held?.progress,
                    seq = seq,
                    hlc = checkNotNull(Hlc.newest(held?.hlc, entry.hlc)),
                    chapterTitle = if (hasSentLabel) sentTitle else held?.chapterTitle,
                    chapterNumber = if (hasSentLabel) sentNumber else held?.chapterNumber,
                )
                floor = Hlc.newest(floor, answer.hlc)
                keepAnswer(answer, current, heldStored)
            }
        }
        if (!pendingForPull.isNullOrEmpty()) addPendingReconcile(pendingForPull)
        return floor
    }

    private suspend fun SyncTransaction.settleFallbackSlice(
        entry: QueuedEdit,
        start: Int,
        count: Int,
        response: PushResponse,
        sentCursor: String?,
        park: Boolean,
    ): Settled {
        val edit = entry.edit as SyncEdit.PutChapterMarks
        val current = checkNotNull(state())
        var floor = current.floor
        var accepted = current.accepted
        var ahead: Long? = null
        var parked = 0
        var answered = 0
        var anyRejected = false
        val acceptedRecords = ArrayList<SyncRecord>()
        val removeIndices = HashSet<Int>()
        val parkedSingles = ArrayList<Triple<SyncEdit.PutChapterState, EditResult.Rejected, Int>>()

        for (offset in 0 until count) {
            val index = start + offset
            val chapter = edit.chapters[index]
            when (val result = response.results[offset]) {
                is EditResult.Accepted -> {
                    floor = Hlc.newest(floor, result.record.hlc)
                    accepted = Hlc.newest(accepted, entry.hlc)
                    removeIndices += index
                    acceptedRecords += result.record
                    answered++
                }
                is EditResult.Rejected -> {
                    anyRejected = true
                    if (result.reason == Rejection.CLOCK_AHEAD && !park) {
                        val serverTime = result.serverTime ?: response.serverTime
                        ahead = if (ahead == null) serverTime else minOf(ahead, serverTime)
                    } else {
                        removeIndices += index
                        parkedSingles += Triple(edit.asSingle(chapter), result, index)
                        parked++
                        answered++
                    }
                }
            }
        }
        // Update/dequeue the list BEFORE storing records so mirrors know settled chapters are no longer waiting.
        val unchanged = decodeUnchangedMask(entry.unchangedIndices, edit.chapters.size)
        val remaining = edit.chapters.filterIndexed { idx, _ -> idx !in removeIndices }
        if (remaining.isEmpty()) {
            dequeue(listOf(entry.position))
        } else {
            val nextMask = remapUnchangedMaskAfterRemoval(entry.unchangedIndices, edit.chapters.size, removeIndices)
            replace(
                entry.copy(
                    edit = edit.copy(chapters = remaining),
                    batch = null,
                    batchStart = 0,
                    batchSize = 0,
                    requestEpoch = if (nextMask != null) entry.requestEpoch else null,
                    unchangedIndices = nextMask,
                ),
            )
        }
        for ((single, result, index) in parkedSingles) {
            val isUnchanged = entry.requestEpoch != null && index in unchanged
            val queued = enqueue(
                single, entry.hlc, entry.notBefore,
                queuedWallMillis = null,
                requestEpoch = if (isUnchanged) entry.requestEpoch else null,
                unchangedIndices = if (isUnchanged) ALL_UNCHANGED_MASK else null,
            )
            replace(
                queued.copy(
                    rejection = result.reason,
                    rejectionDetail = result.detail,
                    rejectionQuotaCode = result.quotaCode,
                ),
            )
        }
        for (record in acceptedRecords) keepAnswer(record, current)

        val wallAt = clock.wallMillis()
        val monoAt = clock.monotonicMillis()
        val genAt = clock.generation()
        val (nextCursor, cursorOk) = applyReturnedCursor(current, sentCursor, response)
        var next = current.copy(
            cursor = nextCursor, floor = floor, accepted = accepted,
            serverTime = response.serverTime, wallAtServerTime = wallAt, features = response.features,
        )
        ahead?.let {
            next = restamp(next, it, if (remaining.isNotEmpty()) setOf(entry.position) else emptySet())
        }
        saveState(next)
        val nextAnchor = monoAt?.let { MonotonicAnchor(response.serverTime, wallAt, it, genAt) }
        return Settled(
            answered, parked, ahead != null, emptyList(), nextAnchor, emptyList(),
            hadRefusal = anyRejected, cursorOk = cursorOk && !anyRejected,
        )
    }

    /**
     * The service refused the Book Locker file of a [PutNovel][SyncEdit.PutNovel]. The file
     * leaves the edit, which goes again without it: the novel's other fields are not held
     * back by a file. For an import null when the refusal is about something else than the file. The file of a
     * source book goes with any refusal, as [BookFileRefusal.Reason.OTHER].
     */
    private suspend fun SyncTransaction.fileRefused(
        entry: QueuedEdit, result: EditResult.Rejected, features: SyncFeatures,
    ): BookFileRefusal? {
        val edit = entry.edit as? SyncEdit.PutNovel ?: return null
        val file = edit.file ?: return null
        val refusal = BookFileRefusal.of(edit.novelId, file, result)
            ?: if (edit.sourceId != LocalBooks.SOURCE_ID) {
                BookFileRefusal(edit.novelId, file, BookFileRefusal.Reason.OTHER, null)
            } else return null
        stripFile(entry, edit)
        // Here and not after the sync: the edit has left the queue, and nothing else would remember the answer.
        fileRefused(refusal, features)
        return refusal
    }

    private suspend fun SyncTransaction.stripFile(entry: QueuedEdit, edit: SyncEdit.PutNovel) {
        val rest = edit.copy(file = null)
        if (rest == SyncEdit.PutNovel(rest.novelId, rest.sourceId, rest.novelUrl)) dequeue(listOf(entry.position))
        else replace(entry.copy(edit = rest, batch = null, rejection = null))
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
    internal suspend fun SyncTransaction.keepAnswer(answer: SyncRecord, current: SyncState) =
        keepAnswer(answer, current, stored(answer.ref))

    private suspend fun SyncTransaction.keepAnswer(answer: SyncRecord, current: SyncState, held: StoredRecord?) {
        if (held != null && held.record.seq > answer.seq) {
            val heldCh = held.record as? SyncRecord.ChapterState
            if (heldCh != null) return reconcileChapter(heldCh, held.generation)
            return put(held.record, held.generation)
        }
        if (held == null && !current.fullResync && answer.seq <= (cursorSeq(current.cursor) ?: Long.MIN_VALUE)) {
            if (answer is SyncRecord.ChapterState) {
                chapterAbsent(answer.novelId, answer.chapterId, answer.chapterUrl)
            } else {
                if (!answer.ref.isExtension) keep(answer, current.generation)
                remove(answer.ref)
            }
            return
        }
        keep(answer, if (current.fullResync) held?.generation ?: (current.generation - 1) else current.generation)
    }

    private suspend fun SyncTransaction.keep(record: SyncRecord, generation: Long) {
        if (record.isLiveExtension) {
            clearExtensionLimit(record.ref)
        }
        when (record) {
            is SyncRecord.Deleted -> if (record.ref.isExtension) put(record, generation) else remove(record.ref)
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
                last = Hlc.newest(last, entry.hlc)
                return@scan
            }
            // With no bound at all, the device had never heard from the service: now is the best it can say.
            val stamp = (Hlc.newest(previous, entry.notBefore) ?: Hlc(serverTime, 0, "")).after(state.deviceId)
            replace(entry.copy(edit = entry.edit.notAfter(stamp), hlc = stamp, batch = null, batchStart = 0, batchSize = 0))
            previous = stamp
            last = Hlc.newest(last, stamp)
        }
        val validExisting = state.lastQueued?.takeIf { it.wallMillis <= limit }
        return state.copy(lastQueued = Hlc.newest(validExisting, last))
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
            if (result == null) {
                // Answered without a word on the lock: keep it queued, still save features and time.
                anchor = store.transaction { keepResponseMetadata(response) }
                return report
            }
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
        var next = current.copy(serverTime = response.serverTime, wallAtServerTime = clock.wallMillis(), features = response.features)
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

    private suspend fun pull(deviceId: String, start: SyncReport, coverage: PullCoverage? = null): SyncReport {
        var report = start
        var restarted = false
        // The cursor the service refused, until the first page of the pull that starts again is stored.
        var refused: String? = null
        var beforePull: Long? = null
        while (true) {
            val (cursor, useBlocks) = store.transaction {
                val state = sessionState(deviceId)
                if (coverage != null && beforePull == null) beforePull = maxOutboxPosition()
                (if (refused == null) state.cursor else null) to state.features.blocks
            }
            val page = try {
                call(deviceId) {
                    noPush {
                        if (useBlocks) remote.pull(deviceId, cursor, PAGE_SIZE, blocks = true)
                        else remote.pull(deviceId, cursor, PAGE_SIZE)
                    }
                }
            } catch (failure: SyncRemoteException) {
                if (failure.failure != RemoteFailure.CURSOR_EXPIRED || cursor == null || restarted) throw failure
                restarted = true
                refused = cursor
                pulledUpToDate = false
                continue
            }
            val allRecords = if (page.blocks.isEmpty()) page.changes else page.changes + page.blocks.flatMap { it.expand() }
            if (!page.upToDate && allRecords.isEmpty() && page.cursor == cursor) {
                throw SyncRemoteException(RemoteFailure.INVALID, "The pull does not move")
            }
            val taken = takePage(deviceId, page, allRecords, refused, wasNullCursor = cursor == null)
            refused = null
            anchor = taken.anchor
            if (page.upToDate) pulledUpToDate = true
            report = report.copy(
                pulled = report.pulled + allRecords.size,
                completedPull = report.completedPull || page.upToDate,
                fullResync = report.fullResync || taken.finished,
                hiddenLock = taken.lock ?: report.hiddenLock,
            )
            if (page.upToDate) {
                reconcilePendingChapters(deviceId)
                coverage?.through = checkNotNull(beforePull)
                return report
            }
        }
    }

    /**
     * Reconciles chapters affected by an earlier `pullNeeded` whole-list answer that were NOT
     * returned in the completed follow-up pull (empty delta). Runs strictly after `upToDate = true`
     * in bounded chunks, using [SyncTransaction.reconcileChapter] so pre-pull cached rows never
     * end a later private (Incognito) mark.
     */
    private suspend fun reconcilePendingChapters(deviceId: String) {
        while (true) {
            val done = store.transaction {
                sessionState(deviceId)
                val pending = pendingReconcile(PULL_CHUNK_SIZE)
                if (pending.isEmpty()) return@transaction true
                for (item in pending) {
                    val held = stored(RecordRef(RecordKind.CHAPTER_STATE, item.chapterId))
                    val chapter = held?.record as? SyncRecord.ChapterState
                    if (chapter != null) {
                        reconcileChapter(chapter, held.generation)
                    } else {
                        chapterAbsent(item.novelId, item.chapterId, item.chapterUrl)
                    }
                }
                removePendingReconcile(pending.map { it.chapterId })
                pending.size < PULL_CHUNK_SIZE
            }
            if (done) return
        }
    }

    /**
     * Stores one pulled page, chunked into bounded transactions when a page holds many
     * records (for example a 2,000-chapter block). The cursor is saved only with the last
     * part so an interrupted page repeats safely.
     */
    private suspend fun takePage(
        deviceId: String,
        page: PullResponse,
        allRecords: List<SyncRecord>,
        refused: String?,
        wasNullCursor: Boolean,
    ): Taken {
        if (allRecords.size <= PULL_CHUNK_SIZE) {
            return store.transaction {
                sessionState(deviceId)
                prepareScanStart(refused, page.cursor, wasNullCursor, isMultiChunk = false)
                takeFinal(page, allRecords).also { if (page.upToDate) pulled() }
            }
        }
        val chunks = allRecords.chunked(PULL_CHUNK_SIZE)
        for (index in 0 until chunks.lastIndex) {
            store.transaction {
                sessionState(deviceId)
                if (index == 0) prepareScanStart(refused, page.cursor, wasNullCursor, isMultiChunk = true)
                takeChunk(chunks[index])
            }
        }
        return store.transaction {
            sessionState(deviceId)
            takeFinal(page, chunks.last()).also { if (page.upToDate) pulled() }
        }
    }

    /**
     * Prepares the first chunk (or single transaction) of a pull page:
     * - On `CURSOR_EXPIRED` ([refused] != null): bumps `generation`, drops never-sent automatic
     *   extension writes, clears `extensionsSeedInFlight` (leaving `extensionsSeeded` unchanged),
     *   retains [refused] in `previousCursor`, and triggers `accountReset` if the epoch changed.
     * - On a restart from `cursor = null` after an interrupted multi-chunk page (`scanDirty`):
     *   bumps `generation` so deleted rows from the interrupted chunk cannot survive `removeOlderThan`.
     * - On an upgrade refresh (or interrupted scan) carrying `previousCursor`: compares its epoch
     *   against [pageCursor] and runs `accountReset` BEFORE storing any record of the new snapshot.
     */
    private suspend fun SyncTransaction.prepareScanStart(
        refused: String?,
        pageCursor: String,
        wasNullCursor: Boolean,
        isMultiChunk: Boolean,
    ) {
        val current = checkNotNull(state())
        val priorCursor = refused ?: current.previousCursor
        val newEpoch = cursorEpoch(pageCursor)
        val epochChanged = priorCursor != null && cursorEpoch(priorCursor) != newEpoch
        var next = current
        var changed = false
        if (refused != null) {
            next = next.copy(
                cursor = null,
                fullResync = true,
                generation = next.generation + 1,
                previousCursor = pageCursor,
                pullFirst = next.pullFirst || (next.cursor != null && !next.fullResync),
                scanDirty = isMultiChunk,
                extensionsSeedInFlight = false,
            )
            changed = true
        } else if (wasNullCursor && current.scanDirty) {
            next = next.copy(
                generation = next.generation + 1,
                previousCursor = if (isMultiChunk || epochChanged) pageCursor else next.previousCursor,
                scanDirty = isMultiChunk,
            )
            changed = true
        } else if (wasNullCursor && (isMultiChunk || epochChanged)) {
            next = next.copy(
                previousCursor = pageCursor,
                scanDirty = isMultiChunk,
            )
            changed = true
        }
        if (changed) saveState(next)
        if (refused != null && session.enabled()) {
            // Section 5.4: forced full pull drops ONLY never-sent automatic writes (`onlyIfMissing = true`),
            // keeping all reader actions and never resetting an already-completed first upload.
            dropExtensionEdits(automaticOnly = true)
        }
        if (epochChanged) {
            // Drop pre-reset unfrozen unchanged requests before storing any record of the new snapshot.
            dropPreResetRequests(newEpoch?.toString())
            accountReset()
        }
    }

    private class Taken(
        val finished: Boolean,
        val anchor: MonotonicAnchor?,
        val lock: HiddenLockRecord?,
    )

    /** Stores an intermediate chunk of a large pull page without advancing the cursor. */
    private suspend fun SyncTransaction.takeChunk(records: List<SyncRecord>) {
        val current = checkNotNull(state())
        var floor = current.floor
        val seenChapters = ArrayList<String>()
        for (record in records) {
            floor = Hlc.newest(floor, record.hlc)
            keep(record, current.generation)
            if (record is SyncRecord.ChapterState) seenChapters += record.chapterId
            else if (record is SyncRecord.Deleted && record.ref.kind == RecordKind.CHAPTER_STATE) seenChapters += record.ref.id
        }
        if (seenChapters.isNotEmpty()) removePendingReconcile(seenChapters)
        if (floor != current.floor || !current.scanDirty) saveState(current.copy(floor = floor, scanDirty = true))
    }

    /** Stores the final (or only) part of a page together with its cursor and features. */
    private suspend fun SyncTransaction.takeFinal(page: PullResponse, records: List<SyncRecord>): Taken {
        val current = checkNotNull(state())
        var floor = current.floor
        val seenChapters = ArrayList<String>()
        for (record in records) {
            floor = Hlc.newest(floor, record.hlc)
            keep(record, current.generation)
            if (record is SyncRecord.ChapterState) seenChapters += record.chapterId
            else if (record is SyncRecord.Deleted && record.ref.kind == RecordKind.CHAPTER_STATE) seenChapters += record.ref.id
        }
        if (seenChapters.isNotEmpty()) removePendingReconcile(seenChapters)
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
                cursor = page.cursor,
                fullResync = current.fullResync && !page.upToDate,
                floor = floor,
                serverTime = page.serverTime,
                wallAtServerTime = wallAt,
                features = page.features,
                previousCursor = null,
                pullFirst = current.pullFirst && !page.upToDate,
                scanDirty = !page.upToDate,
            ),
        )
        return Taken(
            finished, monoAt?.let { MonotonicAnchor(page.serverTime, wallAt, it, genAt) }, lock,
        )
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
        private const val PULL_CHUNK_SIZE = 200
        private const val SCAN_PAGE = 200
        private const val MAX_ROUNDS = 4
        private const val MAX_RESTAMPS = 2
        /** Two waits this close, in seconds, are one: time passes between two answers. */
        private const val SAME_WAIT = 10L
    }
}
