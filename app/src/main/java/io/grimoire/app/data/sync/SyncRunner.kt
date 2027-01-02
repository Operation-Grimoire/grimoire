package io.grimoire.app.data.sync

import io.grimoire.app.data.book.syncedChapterUrl
import io.grimoire.app.data.local.dao.HISTORY_LISTED
import io.grimoire.app.data.reading.DeferredChapterRelease
import io.grimoire.reading.sync.AccountRemote
import io.grimoire.reading.sync.BookStorageExceededException
import io.grimoire.reading.sync.SyncPause
import io.grimoire.reading.sync.HiddenLock
import io.grimoire.reading.sync.HiddenLockView
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SourceFileConsent
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncAccountException
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncLimits
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncSchema
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSessionProvider
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.reading.sync.cursorSeq as seqOf
import io.grimoire.reading.sync.hasActionableExtensionEdits
import io.grimoire.reading.sync.resetExtensionLane
import io.grimoire.reading.sync.hiddenLockView
import io.grimoire.reading.sync.queueHiddenLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean

/** Where a device syncs, as whom, and how often. [session] gives the ID token of each request. */
class SyncConnection(val session: SyncSession, val intervalMillis: Long = DEFAULT_INTERVAL) {
    val endpoint: String get() = session.endpoint

    /** The account on this device. The store refuses to sync for another one until the device [left][SyncRunner.leave] sync. */
    val account: String get() = session.accountId

    init {
        require(account.isNotBlank()) { "The account has a name" }
        require(intervalMillis >= MIN_INTERVAL) { "A sync interval is at least $MIN_INTERVAL ms" }
    }

    /** Who the account is stays out of logs, but for its id. */
    override fun toString() = "SyncConnection(endpoint=$endpoint, account=$account, intervalMillis=$intervalMillis)"

    companion object {
        const val DEFAULT_INTERVAL = 15 * 60_000L
        const val MIN_INTERVAL = 10_000L
    }
}

/**
 * A session whose last sync succeeded, so its device is registered: what the Sync Nudge
 * WebSocket needs to ask for a ticket. See [SyncRunner.live].
 */
class LiveSync(val session: SyncSession, val deviceId: String) {
    override fun equals(other: Any?) = other is LiveSync && other.session === session && other.deviceId == deviceId
    override fun hashCode() = System.identityHashCode(session) * 31 + deviceId.hashCode()
    override fun toString() = "LiveSync(account=${session.accountId}, deviceId=$deviceId)"
}

/**
 * This device's library was last synced for another account, which has since left. To
 * send it to this one is for the user to say: see [SyncRunner.start].
 */
class LibraryOwnerException : IllegalStateException("The library on this device was synced for another account")

/** What the runner is doing. Times are epoch milliseconds of the runner's clock. */
sealed interface SyncStatus {
    /** Not started, or stopped. Nothing is sent; the app's changes are still noted if sync was ever set up. */
    data object Off : SyncStatus

    data object Syncing : SyncStatus

    /** Waiting for a usable network connection. Sync runs as soon as one returns. */
    data class Offline(val waiting: Boolean = false) : SyncStatus

    /** The last sync finished. The next runs at [next], or sooner on a change or a request. */
    data class Synced(
        val report: SyncReport,
        val at: Long,
        val next: Long,
        /** Includes edits still set aside from earlier attempts. */
        val rejected: Int = report.rejected,
        /**
         * Changes of this device wait to be sent, and are tried again at this time: the
         * service takes no more of them for now. What other devices changed still arrives.
         */
        val sendsAt: Long? = null,
    ) : SyncStatus

    /**
     * The last sync failed. [failure] is the service's answer, or null for a failure of
     * the device. With a [next] time it runs again then. Without one it waits for
     * [SyncRunner.syncNow] or a new [SyncRunner.start]: nothing changes until someone
     * acts. [quotaCode] names the limit the account is at, with [RemoteFailure.QUOTA_EXCEEDED].
     */
    data class Failed(
        val failure: RemoteFailure?,
        val message: String,
        val at: Long,
        val next: Long?,
        val quotaCode: String? = null,
        val pause: SyncPause? = SyncPause.forQuota(quotaCode),
    ) : SyncStatus
}

/**
 * Runs [SyncEngine.sync] for the app's library while sync is on: once when it starts,
 * a while after the library changes, every [SyncConnection.intervalMillis], and on
 * [syncNow]. One sync runs at a time; a request during a sync runs one more after it.
 * [refresh] asks for one when someone is about to look at the library.
 *
 * It decides when to sync and nothing else. A failure loses nothing (see
 * [SyncEngine.sync]), so a failed sync is simply run again later:
 * - The service or the network failed ([RemoteFailure.UNAVAILABLE],
 *   [RemoteFailure.REQUEST_IN_FLIGHT]): again after [RETRY_BASE], doubling up to the
 *   interval. [syncNow] cuts that wait short, and so does coming back to the app
 *   ([returned]); a change of the library does not. A wait the service asked for
 *   ([SyncRemoteException.retryAfterSeconds]) is kept, but never trusted for longer than
 *   [MAX_HELD], and a person who asks is always tried for once.
 * - The service takes no more changes for now ([SyncRemoteException.throttled]), as at the
 *   account's daily limit: nothing is lost, and the changes stay queued. Until they are
 *   tried again, after the wait it asked for or [MAX_HELD], the runner only fetches.
 * - Nobody is signed in, the service refused the sign-in, or the account takes no sync
 *   ([HALTING]), or the store belongs to another account: no more syncs until
 *   [syncNow] or [start]. The queue stays as it is.
 * - Anything else: again after the interval.
 *
 * [changes] emits when a table the library syncs may have changed. The runner then
 * waits [settleMillis] for the user to finish, and syncs if the mirror noted a change.
 * The reader saves its place at every stop, so that wait is also how long a reader has
 * to rest before the place is sent. Someone who never rests is not waited for longer than
 * [READING], which is also the least time from the last sync that sent to one that has
 * only a place to send. Leaving the app sends at once ([sendNow], [sendWaiting]).
 *
 * A sync that only has to bring news ([nudge], [latest]) sends nothing, so that news from
 * one device does not make another send its place sooner.
 *
 * Nothing runs until [start]: an app that never starts it never touches the sync
 * tables and has no triggers.
 */
class SyncRunner(
    private val database: SyncSqlDatabase,
    private val scope: CoroutineScope,
    private val device: SyncDevice,
    private val remoteFor: (SyncSession) -> SyncRemote,
    private val changes: Flow<Any?> = emptyFlow(),
    private val clock: SyncClock = SyncClock.SYSTEM,
    private val anchors: AnchorStore = AnchorStore.None,
    private val random: Random = SecureRandom(),
    private val settleMillis: Long = SETTLE,
    /** Imported books' files in the Book Locker, moved after each sync. None: only the library syncs. */
    private val books: SyncedBookFiles? = null,
    /** Package name for a synced novel's source id, used when applying synced resumes to reading history. */
    private val sourcePackageFor: (Long) -> String? = LibraryMirror::defaultSourcePackageFor,
    /** Human-readable name of an installed source, sent in a novel's snapshot when known. */
    private val sourceNameFor: (Long) -> String? = { null },
    /**
     * Atomically checks whether a chapter row is currently open in the active reader and, if so,
     * defers remote progress reconciliation (`reset = true` when a tombstone removed the record).
     */
    private val deferIfChapterActive: (Long, Boolean) -> Boolean = { _, _ -> false },
    /** Whether a chapter row is open in the reader. */
    private val isChapterOpen: (Long) -> Boolean = { false },
    /** Emits what the open reader put off, once it closes. */
    private val deferredReleases: Flow<DeferredChapterRelease> = emptyFlow(),
    /** Formats a fallback display name when a synced resume's chapter has no local or remote title. */
    private val fallbackChapterName: (Double?) -> String = LibraryMirror::defaultFallbackChapterName,
    /** Diagnostic hook invoked when background reconciliation of a deferred chapter fails. */
    private val onDeferredReconcileFailure: (Exception) -> Unit = {},
    /** Network availability, observed without polling. */
    private val network: SyncNetwork = SyncNetwork.AlwaysUsable,
    /** Called when something to send waits for a network, so the system can wake a killed process on reconnect. */
    private val onOfflineWait: () -> Unit = {},
    /** Waits briefly (with a time limit) for initial source names before the first sync collects edits. */
    private val awaitSourceNames: suspend () -> Unit = {},
    /** How long a returned network must stay up before triggering a reconnect sync. */
    private val reconnectSettleMillis: Long = RECONNECT_SETTLE,
    /** How long an unvalidated network is given to validate before trying once. */
    private val unvalidatedWaitMillis: Long = UNVALIDATED_WAIT,
    /**
     * Per-device switch deciding whether extension repositories and installed extensions
     * are uploaded. Off: unsent extension edits are discarded and library sync continues.
     */
    private val extensionLane: AndroidExtensionLane? = null,
    private val extensionsEnabled: () -> Boolean = { false },
    /** Lists the devices of the account, to know which app made a record. None: records that need it stay in doubt. */
    private val accountFor: ((SyncSession) -> AccountRemote)? = null,
    /**
     * This install, from storage that backups and device transfers leave out. A saved
     * device id is reused only on the install that saved it, so a restored copy of the
     * database never registers as the device it came from.
     */
    private val installation: () -> String = { "" },
) {
    /** Serializes account commands with changes to the saved debug connection. */
    internal val ownership = Mutex()
    private val control = Mutex()
    @Volatile private var session: Session? = null
    private val _status = MutableStateFlow<SyncStatus>(SyncStatus.Off)
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    private val _live = MutableStateFlow<LiveSync?>(null)

    /**
     * The running session once a sync of it succeeded, and so its device is registered.
     * Null when off, and while the sync is halted on the account ([HALTING]) or on a store
     * of another account. A failure of the network leaves it as it is.
     */
    val live: StateFlow<LiveSync?> = _live.asStateFlow()

    private val _synced = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Emits after each sync that went through, also one whose [status] equals the last. */
    internal val synced: SharedFlow<Unit> = _synced.asSharedFlow()

    private val _reconnected = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Emits after a usable network returns and settles, so live connections can resume. */
    internal val reconnected: SharedFlow<Unit> = _reconnected.asSharedFlow()

    /** The connection of the running session, or null when off. */
    val connection: SyncConnection? get() = session?.connection

    /** What a sync left in the store. */
    private data class Left(val rejected: Long, val waiting: Boolean, val asked: Boolean, val deviceId: String?)

    /** The service takes no more changes, since [since] and until they are tried again at [until]. */
    private class Full(val since: Long, val until: Long)

    private inner class Session(
        val connection: SyncConnection,
        val engine: SyncEngine,
        private val store: SqlSyncStore,
        private val mirror: LibraryMirror,
        private var first: Boolean,
    ) {
        val wake = Channel<Unit>(Channel.CONFLATED)

        /** A person asked: whatever wait runs is over. */
        val asked = AtomicBoolean(false)

        /** The app came back. */
        val returned = AtomicBoolean(false)

        /** A usable network returned after being offline or unvalidated. */
        val reconnected = AtomicBoolean(false)

        /** Background WorkManager reconnect/leave worker asked to wake backoff (still respects server holds/halts). */
        val workerWake = AtomicBoolean(false)

        /** Whoever woke the runner has something to send. Without it a wake only fetches. */
        val sends = AtomicBoolean(false)
        lateinit var job: Job

        /** When the last sync or fetch ended, finished or failed, by [elapsed]. Null before the first. */
        @Volatile var ended: Long? = null

        /** When the last sync that could send ended, by [elapsed]. */
        @Volatile var sent: Long? = null

        /** Chapter id opened without sending a place for it yet; lets its first place go after [SETTLE]. */
        @Volatile var firstPlaceChapterId: String? = null

        /** When the first change not sent yet was heard of, by [elapsed]. */
        @Volatile var changed: Long? = null

        /** A request would be answered now: the runner is not waiting out a failure, nor halted, nor offline. */
        @Volatile var ready = false

        /** While the service takes no more changes: when it said so, and when they are tried again, by [elapsed]. */
        @Volatile var full: Full? = null

        /** Elapsed time until a server-requested Retry-After hold expires, or null. */
        @Volatile var heldUntil: Long? = null

        /** Elapsed time of the last failure while online (used to avoid flapping bursts when the service is down). */
        @Volatile var lastOnlineFailure: Long? = null

        /** True while [watch] is actively waiting out its settle or reading-pace delay. */
        @Volatile var watchPending = false

        /** The latest network generation that stayed up through its settle window. */
        @Volatile var settledGeneration: Long =
            if (network.current == NetworkState.USABLE) network.snapshot.value.generation else -1L

        /** The latest network generation on which a sending sync started or completed cleanly. */
        @Volatile var lastAttemptedGeneration: Long = -1L
        @Volatile var lastSyncedGeneration: Long = -1L

        /** True when the device went offline or failed mid-switch and has not completed a sync since. */
        @Volatile var needsReconnectSync = network.current == NetworkState.OFFLINE

        /** True if the network dropped to offline during an in-flight sync call. */
        @Volatile var offlineDuringCall = false

        /** How many syncs and fetches began, and the number of the last one that ended. */
        @Volatile var began = 0L
        val done = MutableStateFlow(0L)
        val busy get() = began != done.value

        /** What is left of [span] since [from]. */
        fun left(span: Long, from: Long?): Long {
            val since = elapsed() - (from ?: return 0)
            // A clock without a monotonic reading can be set back: that is no reason to wait longer.
            return if (since in 0 until span) span - since else 0
        }

        fun request(send: Boolean) {
            if (send) sends.set(true)
            wake.trySend(Unit)
        }

        /** Something of this device waits to be sent. What only waits for the account's own records does not count. */
        suspend fun waits(): Boolean {
            val libraryWaits = database.transaction { sql ->
                sql.query(
                    "SELECT EXISTS (SELECT 1 FROM sync_changes WHERE field != '${LibraryMirror.BACKFILL}') " +
                        "OR (EXISTS (SELECT 1 FROM sync_state WHERE ',' || COALESCE(features, '') || ',' LIKE '%,chapterMarks,%') " +
                        "AND EXISTS (SELECT 1 FROM sync_mark_actions)) " +
                        "OR EXISTS (SELECT 1 FROM sync_pending_reconcile) " +
                        "OR EXISTS (SELECT 1 FROM sync_outbox WHERE rejection IS NULL) " +
                        "OR EXISTS (SELECT 1 FROM sync_hidden_lock_outbox WHERE rejection IS NULL)",
                ) { it.long(0) == 1L }.single()
            }
            if (libraryWaits) return true
            if (!extensionsEnabled()) return false
            return SqlSyncStore(database).transaction { hasActionableExtensionEdits(clock.wallMillis()) }
        }

        fun onReconnect() {
            reconnected.set(true)
            request(send = true)
        }

        /**
         * Waits for [syncNow], for the app to come back once [untilReturn] has passed since
         * the last try, for a reconnect or worker wake when [allowReconnect] is set, or for
         * going offline when [allowOfflineBreak] is set. Lets ordinary library changes pass.
         */
        suspend fun awaitRequest(
            untilReturn: Long?,
            allowReconnect: Boolean = false,
            allowOfflineBreak: Boolean = false,
        ) {
            while (true) {
                wake.receive()
                if (asked.get()) return
                if (allowOfflineBreak && isOffline()) return
                if (untilReturn != null && returned.getAndSet(false) && left(untilReturn, ended) == 0L) return
                if (allowReconnect && (workerWake.get() || reconnected.get())) return
            }
        }

        suspend fun applyChapterNotes() = mirror.seed(store)

        private var offered = false
        private val pendingDeferredLock = Any()
        private val pendingDeferred = LinkedHashMap<Long, Boolean>()
        private val deferredMutex = Mutex()

        fun rememberDeferred(release: DeferredChapterRelease) {
            synchronized(pendingDeferredLock) {
                pendingDeferred[release.chapterId] = release.reset
            }
        }

        suspend fun reconcilePendingDeferred() = deferredMutex.withLock {
            while (true) {
                val snapshot = synchronized(pendingDeferredLock) {
                    if (pendingDeferred.isEmpty()) return@withLock
                    pendingDeferred.entries.map { DeferredChapterRelease(it.key, it.value) }
                }
                for (release in snapshot) {
                    mirror.reconcileDeferredChapter(store, release.chapterId, release.reset)
                    synchronized(pendingDeferredLock) {
                        if (pendingDeferred[release.chapterId] == release.reset) {
                            pendingDeferred.remove(release.chapterId)
                        }
                    }
                }
            }
        }

        /**
         * Pulls and sends nothing. Null when it cannot: before the first sync, or while a library push or lock
         * waits for its answer, which only a [sync] settles.
         */
        suspend fun fetch(): SyncReport? {
            if (first) return null
            reconcilePendingDeferred()
            return try {
                val report = engine.fetch() ?: return null
                reconcilePendingDeferred()
                books?.synced(report)
                report
            } finally {
                anchors.save(engine.monotonicAnchor)
            }
        }

        /**
         * Old chapter numbers of an EPUB mean something else on Desktop than here. When a record needs that said, the
         * account's list of devices says who made it, and the next sync reads those records once more.
         */
        private suspend fun learnWriters() {
            val account = accountFor?.invoke(connection.session) ?: return
            val asked = database.transaction { NumberWriters.asked(it) }.ifEmpty { return }
            val listed = try {
                buildMap<String, SyncDevice.Platform?> {
                    var next: String? = null
                    val pages = HashSet<String>()
                    do {
                        val page = account.listDevices(next)
                        page.devices.forEach { put(it.id, it.platform) }
                        next = page.nextToken
                    } while (next != null && pages.add(next))
                }
            } catch (_: SyncRemoteException) {
                return // They stay in doubt until the next sync asks again.
            }
            database.transaction { sql ->
                NumberWriters.remember(sql, asked.associateWith { null } + listed)
                sql.query("SELECT novelId FROM epub_numbers") { it.long(0)!! }.forEach { LibraryMirror.numbersToRead(sql, it) }
            }
            request(send = true)
        }

        /** One sync. The library's changes are queued first, in short transactions. */
        suspend fun sync(): SyncReport {
            if (first) {
                // Makes the sync state. Without one the mirror leaves its notes alone.
                engine.queueChunked(emptyList())
                first = false
            }
            reconcilePendingDeferred()
            mirror.seed(store)
            val queued = store.transaction { sendable(1_000).map { it.edit } }
            val openedChapterId = queued.filterIsInstance<SyncEdit.PutResume>().lastOrNull()?.chapterId
            val progressChapterIds = queued.mapNotNullTo(HashSet()) {
                (it as? SyncEdit.PutChapterState)?.takeIf { edit -> edit.progress != null }?.chapterId
            }
            if (!offered) engine.retryRejected()
            offered = true
            return try {
                val report = try {
                    engine.sync()
                } catch (failure: SyncRemoteException) {
                    // Nothing more is taken, but the pull has run: what it brought is brought.
                    failure.report?.let {
                        reconcilePendingDeferred()
                        books?.synced(it)
                    }
                    throw failure
                }
                val pending = openedChapterId ?: firstPlaceChapterId
                firstPlaceChapterId = pending?.takeUnless { it in progressChapterIds }
                reconcilePendingDeferred()
                learnWriters()
                val files = books ?: return report
                files.synced(report)
                var total = report
                // A missing object can be re-uploaded once. BookLockerSync remembers the attempt
                // across restarts, and the bounded second pass settles it immediately.
                repeat(2) {
                    val queued = try {
                        files.upload(connection.session) { engine.queue(it) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (full: BookStorageExceededException) {
                        if (full.pause != null) throw full
                        false
                    } catch (failure: SyncRemoteException) {
                        if (failure.pause != null) throw failure
                        false
                    } catch (_: Exception) {
                        false
                    }
                    if (!queued) return total
                    val kept = try {
                        engine.sync()
                    } catch (failure: SyncRemoteException) {
                        failure.report?.let { files.synced(it) }
                        throw failure
                    }
                    files.synced(kept)
                    total = kept.copy(
                        pushed = total.pushed + kept.pushed,
                        pulled = total.pulled + kept.pulled,
                        completedPull = total.completedPull || kept.completedPull,
                        rejected = total.rejected + kept.rejected,
                        fullResync = total.fullResync || kept.fullResync,
                        hiddenLock = kept.hiddenLock ?: total.hiddenLock,
                        fileRefusals = total.fileRefusals + kept.fileRefusals,
                        fileConflicts = total.fileConflicts + kept.fileConflicts,
                        extensionLimitRefusals = total.extensionLimitRefusals + kept.extensionLimitRefusals,
                        extensionRejected = total.extensionRejected + kept.extensionRejected,
                    )
                    if (kept.fileRefusals.none { it.source && it.reason == io.grimoire.reading.sync.BookFileRefusal.Reason.FILE_MISSING }) return total
                }
                total
            } finally {
                anchors.save(engine.monotonicAnchor)
            }
        }
    }

    /**
     * Turns sync on with [connection], in place of any connection before it, and
     * syncs at once. The first start on a device notes the whole library, so the first
     * sync sends it.
     *
     * Sync stays off, and nothing is installed or sent, when this throws:
     * - [IllegalArgumentException] for an address the remote refuses.
     * - [SyncAccountException] when this device syncs for another account: it has to
     *   [leave] first.
     * - [LibraryOwnerException] when it left one, and the library it kept was that
     *   account's. With [takeLibrary], which is the user's choice, the library is sent
     *   to this account as it is now. What was queued for the other account is gone.
     *
     * Edits the service refused before are offered again.
     */
    suspend fun start(connection: SyncConnection, takeLibrary: Boolean = false) = control.withLock {
        replaceConnection(connection, takeLibrary)
    }

    /**
     * Turns sync on for whoever is signed in, as the other [start] does. False, with
     * sync off, when nobody is. When [sessions] later names another account or none,
     * no token is sent any more: the sync halts as signed out, with its queue kept.
     */
    suspend fun start(
        sessions: SyncSessionProvider,
        intervalMillis: Long = SyncConnection.DEFAULT_INTERVAL,
        takeLibrary: Boolean = false,
    ): Boolean = control.withLock {
        val session = sessions.current() ?: run {
            stopSession()
            return@withLock false
        }
        replaceConnection(SyncConnection(BoundSession(session, sessions), intervalMillis), takeLibrary)
        true
    }

    /** [session] for as long as [sessions] still names its account at its service. */
    private class BoundSession(private val session: SyncSession, private val sessions: SyncSessionProvider) : SyncSession by session {
        override suspend fun idToken(forceRefresh: Boolean): String? =
            sessions.current()?.takeIf { it.accountId == session.accountId && it.endpoint == session.endpoint }?.idToken(forceRefresh)
    }

    internal var restoredSubject: String? = null

    /** Check before endpoint discovery, including accounts with an empty library. */
    internal suspend fun needsLibraryChoice(subject: String, clearExpired: Boolean = false): Boolean {
        val (owner, active) = database.transaction { sql ->
            sql.execute(LibrarySyncSchema.OWNER)
            sql.query("SELECT account FROM sync_owner") { it.text(0) }.firstOrNull() to
                sql.query("SELECT account FROM sync_state") { it.text(0) }.firstOrNull()
        }
        // Expiry stops the old session and preserves its queue for the same reader. A different
        // reader must leave that account before the library-choice dialog, even after a restart.
        val previous = active != null && active != subject
        if (previous && clearExpired) leave()
        return previous || (owner != null && owner != subject)
    }

    /** Join the old transport first. The same reader can still commit a local install
     * during discovery or if opening the replacement connection fails. */
    private suspend fun replaceConnection(connection: SyncConnection, takeLibrary: Boolean) {
        stopSession(reconnectingTo = connection.account)
        val remote = remoteFor(connection.session)
        lateinit var engine: SyncEngine
        val mirror = LibraryMirror(
            random = random,
            clock = clock,
            sourcePackageFor = sourcePackageFor,
            sourceNameFor = sourceNameFor,
            deferIfChapterActive = deferIfChapterActive,
            isChapterOpen = isChapterOpen,
            fallbackChapterName = fallbackChapterName,
            anchor = { engine.monotonicAnchor },
        )
        val store = SqlSyncStore(database, mirror)
        engine = SyncEngine(
            connection.account, device, store, remote, clock, random, anchors.load(), extensionsEnabled,
            sourceFileConsent = { books?.sourceFileConsent(connection.account, it) ?: SourceFileConsent(emptySet()) },
        )
        val first = database.transaction { sql ->
            // The account checks come first, so a device of another account installs nothing.
            val account = sql.query("SELECT account FROM sync_state") { it.text(0)!! }.firstOrNull()
            if (account != null && account != connection.account) {
                throw SyncAccountException("The sync state on this device belongs to another account")
            }
            sql.execute(LibrarySyncSchema.OWNER)
            val owner = sql.query("SELECT account FROM sync_owner") { it.text(0)!! }.firstOrNull()
            if (account == null && owner != null && owner != connection.account && !takeLibrary) throw LibraryOwnerException()
            // Keep signed-out baselines outside the active tables. Older debug builds
            // must see a clean first sync if installed over a signed-out build.
            if (account == null) {
                val returning = sql.query(
                    "SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'saved_sync_state'",
                ) { it.text(0) }.isNotEmpty()
                if (returning) {
                    val savedColumns = SyncSchema.columns(sql, "saved_sync_state")
                    // Another install (a restored backup) starts a first sync as a new device.
                    if (owner == connection.account && "installation" in savedColumns) {
                        // A reused device must not issue a second edit with an old corrected tick.
                        val floor = if ("extensionsAccepted" in savedColumns) "extensionsAccepted" else "NULL"
                        sql.execute(
                            "INSERT INTO sync_state (id, account, deviceId, fullResync, generation, extensionsAccepted, pullFirst) " +
                                "SELECT 1, account, deviceId, 1, 1, $floor, 1 FROM saved_sync_state WHERE account = ? AND installation = ?",
                            listOf(connection.account, installation()),
                        )
                        if (sql.query("SELECT account FROM sync_state") { it.text(0) }.isNotEmpty()) {
                            BASELINES.forEach {
                                // An older version saved fewer columns, and not every table.
                                val columns = SyncSchema.columns(sql, "saved_$it").joinToString()
                                if (columns.isNotEmpty()) sql.execute("INSERT INTO $it ($columns) SELECT $columns FROM saved_$it")
                            }
                            LibraryMirror.rememberRemovedNovels(sql)
                        }
                    }
                    SAVED.forEach { sql.execute("DROP TABLE IF EXISTS saved_$it") }
                }
            }
            // Category IDs and server records belong to the previous owner until a transfer is confirmed.
            if (owner != null && owner != connection.account) {
                sql.execute("DELETE FROM sync_category_rows")
                BASELINES.forEach { sql.execute("DELETE FROM $it") }
                LibraryMirror.forgetAccount(sql)
            }
            sql.execute("INSERT OR REPLACE INTO sync_owner (id, account) VALUES (1, ?)", listOf(connection.account))
            mirror.install(sql)
            if (account == null) {
                sql.execute("DELETE FROM sync_categories WHERE id NOT IN (SELECT id FROM sync_category_rows)")
            }
            account == null
        }
        val started = Session(connection, engine, store, mirror, first)
        extensionLane?.open(connection.account, engine, !first || restoredSubject == connection.account) {
            started.request(send = true)
        }
        restoredSubject = null
        started.job = scope.launch { run(started) }
        session = started
    }

    /**
     * Turns sync off. A sync under way is cancelled, which loses nothing. The app's
     * changes are still noted, so the next [start] sends them.
     */
    suspend fun stop() = control.withLock { stopSession() }

    /**
     * Turns sync off and forgets it on this device, for a sign-out: the triggers, the
     * notes, queue and cursor go in one transaction. The app's library
     * stays as it is, with the name of the account it was synced for. The next [start]
     * is a first sync, and nothing queued before is ever sent.
     */
    suspend fun leave(reset: Boolean = false) = control.withLock {
        stopSession()
        database.transaction { sql ->
            LibraryMirror(random).uninstall(sql)
            LockerMarks.signedOut(sql)
            sql.execute("DELETE FROM extension_pending")
            val active = sql.query("SELECT account FROM sync_state") { it.text(0) }.isNotEmpty()
            // A repeated leave after process death must preserve the first snapshot.
            if (active || reset) SAVED.forEach { sql.execute("DROP TABLE IF EXISTS saved_$it") }
            if (active && !reset) {
                sql.execute(
                    "CREATE TABLE saved_sync_state (account TEXT NOT NULL, deviceId TEXT NOT NULL, " +
                        "installation TEXT NOT NULL, extensionsAccepted TEXT)",
                )
                sql.execute(
                    "INSERT INTO saved_sync_state SELECT account, deviceId, ?, extensionsAccepted FROM sync_state",
                    listOf(installation()),
                )
                BASELINES.forEach {
                    sql.execute("CREATE TABLE saved_$it AS SELECT * FROM $it")
                    sql.execute("UPDATE saved_$it SET generation = 0")
                }
            }
            SyncSchema.TABLES.forEach { sql.execute("DELETE FROM $it") }
            // What this device kept of the account's other devices, and for them.
            sql.execute("DELETE FROM ${LibraryMirror.KEPT_PLACES}")
            if (sql.query(
                    "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?",
                    listOf(LibraryMirror.MIRRORED_RESUMES),
                ) { it }.isNotEmpty()
            ) {
                sql.execute("DELETE FROM ${LibraryMirror.MIRRORED_RESUMES}")
            }
            // A mark for this device alone stays one, or the next sign-in would send it.
            sql.execute("DELETE FROM ${LibraryMirror.READ_REQUESTS} WHERE onlyHere = 0")
        }
        restoredSubject = null
        extensionLane?.clearChoices()
        anchors.save(null)
        books?.reset()
    }

    /**
     * Asks for a sync now, also after a failure that stopped the syncs, and also while a
     * wait the service asked for runs: a person who asks is tried for once. False when sync
     * is off.
     */
    fun syncNow(): Boolean {
        val running = session ?: return false
        if ((_status.value as? SyncStatus.Failed)?.failure == RemoteFailure.SIGNED_OUT) {
            // Restart the halted transport only on an explicit retry. The identity provider
            // still fences an expired or signed-out account independently of this response.
            scope.launch {
                control.withLock {
                    if (session !== running) return@withLock
                    try {
                        replaceConnection(running.connection, takeLibrary = false)
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        _status.value = SyncStatus.Failed(null, failure.syncDiagnostic(), clock.wallMillis(), null)
                    }
                }
            }
            return true
        }
        running.asked.set(true)
        running.request(send = true)
        return true
    }

    /**
     * Asks for a sync because the app has something to send, or changed the service's records. Offline the system is
     * asked too: a book file to upload is in no queue of the library, so nothing else would wake the app for it.
     */
    fun changed() {
        val running = session ?: return
        running.request(send = true)
        if (isOffline() && !running.halted) onOfflineWait()
    }

    /**
     * Asks for what other devices changed, because a novel was opened. It may be called at
     * any time and as often as that happens: it does nothing while a sync runs, for
     * [SPACING] after one ended, or while the runner backs off or is halted.
     */
    fun refresh() {
        val running = session ?: return
        if (running.busy || running.ended == null || running.left(SPACING, running.ended) > 0) return
        running.request(send = true)
    }

    /**
     * The app came to the foreground: as [refresh], and it cuts the wait after a failure
     * short. The network may be back since, or may only have been closed to an app nobody
     * looks at. A wait the service asked for is cut short only after [RETRY_ON_RETURN], and
     * a halt not at all.
     */
    fun returned() {
        val running = session ?: return
        if (running.busy || running.ended == null || running.left(SPACING, running.ended) > 0) return
        running.returned.set(true)
        running.request(send = true)
    }

    /**
     * Asks for what another device changed, because the service said it did, or because
     * nudges may have been missed. Unlike [refresh] it does not wait for [SPACING], and it
     * sends nothing; like it, it does nothing while the runner backs off or is halted, and
     * one asked for during a sync runs after it.
     */
    fun nudge() {
        session?.request(send = false)
    }

    /** Whether [latest] would get an answer: sync is on, and neither waits out a failure nor is halted. */
    val canFetch: Boolean get() = session?.ready == true

    /** How many milliseconds ago the last sync or fetch ended, or null when none did. */
    val sinceFetch: Long? get() = session?.let { running -> running.ended?.let { elapsed() - it } }

    /**
     * Brings what other devices changed until now, and returns once it is in the library:
     * for something that is about to be shown. True when it worked. The caller sets the time
     * limit; cancelled, the fetch goes on by itself.
     */
    suspend fun latest(): Boolean {
        val running = session?.takeIf { it.ready } ?: return false
        await(running) { request(send = false) }
        return session === running && running.ready
    }

    /** Runs [ask], and waits for a sync or fetch that began after it. */
    private suspend fun await(running: Session, ask: Session.() -> Unit) {
        val next = running.began + 1
        running.ask()
        running.done.first { it >= next }
    }

    /**
     * Sends at once what waits, without the usual rest, because the app is being left. True
     * when something waits: the app may be stopped before it is sent, so the caller makes
     * sure of it with [sendWaiting]. Nothing is asked while the runner waits out a failure.
     */
    suspend fun sendNow(): Boolean {
        val running = session ?: return false
        if (running.halted || !running.waits()) return false
        if (running.ready && running.full == null) running.request(send = true)
        return true
    }

    /** What became of what waited to be sent. */
    enum class Sending {
        /** Nothing waits: it was sent, or there was nothing. */
        DONE,

        /** The network or the service failed, or takes no more for now: worth another try. */
        LATER,

        /** Sync is off, or halted until a person does something. */
        STOPPED,
    }

    /**
     * Sends what waits and says what became of it, for work the system runs once there is a
     * network. A limit the service named is respected.
     */
    suspend fun sendWaiting(): Sending {
        val running = session ?: return Sending.STOPPED
        if (running.halted) return Sending.STOPPED
        if (isOffline()) return Sending.LATER
        if (running.busy) {
            val current = running.began
            running.done.first { it >= current }
        }
        // A sync that was under way may have begun before the last change: one more covers it.
        repeat(2) {
            if (!running.waits() && !running.needsReconnectSync) return Sending.DONE
            if (session !== running || running.halted) return Sending.STOPPED
            if (isOffline()) return Sending.LATER
            running.full?.let { if (elapsed() < it.until && !running.needsReconnectSync) return Sending.LATER }
            running.heldUntil?.let { if (elapsed() < it) return Sending.LATER }
            await(running) {
                workerWake.set(true)
                request(send = true)
            }
        }
        return when {
            !running.waits() && !running.needsReconnectSync -> Sending.DONE
            running.halted -> Sending.STOPPED
            else -> Sending.LATER
        }
    }

    private fun isOffline(): Boolean = network.current == NetworkState.OFFLINE

    private val Session.halted get() = (_status.value as? SyncStatus.Failed)?.let { it.next == null } == true

    /**
     * What sync knows of the account's hidden-categories lock, or null when this device
     * does not sync (never set up, or it [left][leave]). Read whether sync runs or not.
     */
    suspend fun hiddenLockView(): HiddenLockView? = SqlSyncStore(database).transaction { hiddenLockView() }

    /**
     * Makes [lock] this device's pending lock, sent with the next sync. False, and nothing
     * kept, when this device does not sync. Throws [IllegalArgumentException] for a lock the
     * service would refuse. It does not ask for a sync: see [syncNow].
     */
    suspend fun queueHiddenLock(lock: HiddenLock): Boolean {
        val running = session
        val queued = SqlSyncStore(database).transaction {
            if (running !== session) return@transaction false
            queueHiddenLock(lock, clock, running?.engine?.monotonicAnchor ?: anchors.load()) != null
        }
        if (queued) running?.engine?.signalLibraryWork()
        return queued
    }

    /** Removes the pending lock if the service refused it and it was set aside; one on its way stays. */
    suspend fun discardSetAsideHiddenLock() = SqlSyncStore(database).transaction {
        if (pendingHiddenLock()?.rejection != null) savePendingHiddenLock(null)
    }

    /** The sequence the saved sync cursor stands at ([io.grimoire.reading.sync.cursorSeq]), or null. */
    suspend fun cursorSeq(): Long? = seqOf(
        database.transaction { sql -> sql.query("SELECT cursor FROM sync_state") { it.text(0) }.firstOrNull() },
    )

    /**
     * A settled synced resume for a novel, plus whether this device adopted it over a newer local
     * history row (Case 1 of [io.grimoire.reading.place.ResumeRule]) so Continue follows it while
     * leaving reading history intact.
     */
    data class SyncedResume(
        val resume: SyncRecord.Resume,
        val preferOverHistory: Boolean = false,
        /** Adopted chapter URL to fall back to when [resume]'s chapter is not yet in this device's chapter list. */
        val fallbackChapterUrl: String? = null,
        /** Timestamp of [fallbackChapterUrl], when present. */
        val fallbackOpenedAt: Long? = null,
    )

    /**
     * The latest settled resume for the novel at ([sourceId], [novelUrl]) — either a stored
     * remote resume or an adopted marker when a chapter was finished elsewhere without a newer
     * remote resume — or null when sync is not set up on this device, none is recorded, or a
     * local resume edit is still queued or uncollected (so the device's pending open wins).
     */
    suspend fun resumeFor(sourceId: Long, novelUrl: String): SyncRecord.Resume? =
        resumeTargetFor(sourceId, novelUrl)?.resume

    /**
     * Whether the account's place stands over what History says was opened here. Not before a full pull has
     * ended, when the account's place may be old; not before what was read here while signed out has had its
     * say; not for a book outside the library, whose openings are not sent, or one that just came in and whose
     * opening from outside is not weighed yet; and not over a chapter that could
     * not be sent, such as one of a shared link.
     */
    private fun followsAccount(sql: SyncSql, sourceId: Long, novelUrl: String, guard: ExchangeBook?): Boolean {
        if (sql.query("SELECT fullResync FROM sync_state LIMIT 1") { it.long(0) }.firstOrNull() != 0L) return false
        val novel = sql.query(
            "SELECT id FROM novels WHERE sourceId = ? AND url = ? AND favorite = 1", listOf(sourceId, novelUrl),
        ) { it.long(0)!! }.firstOrNull() ?: return false
        if (sql.query(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'sync_changes'",
            ) { it }.isNotEmpty() && sql.query(
                "SELECT 1 FROM sync_changes WHERE localId = ? AND (kind = '${LibraryMirror.RESUME}' AND field = '${LibraryMirror.BACKFILL}' " +
                    "OR kind = '${LibraryMirror.NOVEL}' AND field IN ('${LibraryMirror.MEMBERSHIP}', '${LibraryMirror.ENTERED}')) LIMIT 1",
                listOf(novel),
            ) { it }.isNotEmpty()
        ) {
            return false
        }
        val opened = sql.query(
            "SELECT chapterUrl FROM reading_history WHERE novelId = ? AND $HISTORY_LISTED ORDER BY openedAt DESC, id DESC LIMIT 1",
            listOf(novel),
        ) { it.text(0)!! }.firstOrNull() ?: return false // Nothing here to stand over.
        return syncedChapterUrl(opened) != null && guard?.blocked(opened) == null
    }

    /** The chapters the account knows of a book, for a device that has no list of it. */
    internal suspend fun knownChapters(sourceId: Long, novelUrl: String): List<KnownChapter> {
        val wireSource = LibraryMirror.wireSource(sourceId, novelUrl) ?: return emptyList()
        if (SyncLimits.url(novelUrl) == null) return emptyList()
        return database.read { sql -> knownChapters(sql, SyncIds.novelId(wireSource, novelUrl)) }
    }

    /** Like [resumeFor], also reporting when an adopted remote resume takes precedence over local history. */
    suspend fun resumeTargetFor(sourceId: Long, novelUrl: String): SyncedResume? {
        val wireSource = LibraryMirror.wireSource(sourceId, novelUrl) ?: return null
        if (SyncLimits.url(novelUrl) == null) return null
        val novelId = SyncIds.novelId(wireSource, novelUrl)
        return database.transaction { sql ->
            val tables = sql.query(
                "SELECT name FROM sqlite_master WHERE type = 'table' AND name IN ('sync_state', 'sync_resumes', 'sync_outbox', 'sync_changes', '${LibraryMirror.MIRRORED_RESUMES}')",
            ) { it.text(0)!! }.toSet()
            if ("sync_state" !in tables || "sync_resumes" !in tables) return@transaction null
            val here = sql.query("SELECT deviceId FROM sync_state LIMIT 1") { it.text(0) }.firstOrNull()
                ?: return@transaction null
            if ("sync_outbox" in tables && sql.query(
                    "SELECT 1 FROM sync_outbox WHERE kind = ? AND record = ? LIMIT 1",
                    listOf(RecordKind.RESUME.name, novelId),
                ) { it }.isNotEmpty()
            ) {
                return@transaction null
            }
            if ("sync_changes" in tables && sql.query(
                    "SELECT 1 FROM sync_changes sc JOIN novels n ON n.id = sc.localId " +
                        "WHERE sc.kind = '${LibraryMirror.RESUME}' AND sc.field = '${LibraryMirror.OPENED}' " +
                        "AND n.sourceId = ? AND n.url = ? LIMIT 1",
                    listOf(sourceId, novelUrl),
                ) { it }.isNotEmpty()
            ) {
                return@transaction null
            }
            val marker = if (LibraryMirror.MIRRORED_RESUMES in tables) {
                sql.query(
                    "SELECT m.chapterUrl, m.openedAt FROM ${LibraryMirror.MIRRORED_RESUMES} m " +
                        "JOIN novels n ON n.id = m.novelId WHERE n.sourceId = ? AND n.url = ? " +
                        "AND m.historyRowId = ${LibraryMirror.ADOPTED_HISTORY_ROW_ID} LIMIT 1",
                    listOf(sourceId, novelUrl),
                ) { it.text(0)!! to it.long(1)!! }.firstOrNull()
            } else null
            val local = novelRow(sql, sourceId, novelUrl)
            val guard = if (sql.hasChapterProtection()) {
                ExchangeBook.read(sql, local ?: return@transaction null) ?: return@transaction null
            } else null
            val stored = resumeOf(sql, novelId, local)?.takeUnless { guard?.accepts(it) == false }
                ?.let { forContinue(sql, local, it) }
            val adopted = marker?.takeIf { guard?.blocked(it.first) == null }
            val adoptedChapterId = adopted?.first?.let(::syncedChapterUrl)?.let { SyncIds.chapterId(novelId, it) }
            when {
                // Prefer a remote stored resume over newer local history when it matches the
                // adopted marker, or is at least as new as the marker (for instance when the
                // marker could not move because the resume arrived in Incognito or before the
                // chapter was added to this device's chapter list).
                stored != null && adopted != null &&
                    stored.hlc.deviceId != here &&
                    (stored.chapterId == adoptedChapterId || stored.hlc.wallMillis >= adopted.second) ->
                    SyncedResume(
                        resume = stored,
                        preferOverHistory = true,
                        fallbackChapterUrl = adopted.first.takeIf { stored.chapterId != adoptedChapterId },
                        fallbackOpenedAt = adopted.second.takeIf { stored.chapterId != adoptedChapterId },
                    )
                // An adopted marker that does not match a remote stored resume (for example, when
                // another device only marked a chapter read without sending a resume while this
                // device still holds its own older resume) must resolve to the adopted chapter
                // itself so Continue advances past it instead of falling back to the older resume.
                adopted != null && adoptedChapterId != null -> SyncedResume(
                    SyncRecord.Resume(
                        novelId = novelId,
                        chapterId = adoptedChapterId,
                        seq = 0L,
                        hlc = io.grimoire.reading.sync.Hlc(adopted.second, 0, ""),
                    ),
                    preferOverHistory = true,
                )
                // With nothing of this device's own waiting, Continue follows the account, whatever the clocks say.
                stored != null -> SyncedResume(stored, preferOverHistory = followsAccount(sql, sourceId, novelUrl, guard))
                else -> null
            }
        }
    }

    /**
     * The chapter another device opened last in the novel, as this device last heard of it.
     * Null when none is known, when this device opened the last one, or without sync. Unlike
     * [resumeFor] it does not look at what this device has yet to send.
     */
    suspend fun openedElsewhere(sourceId: Long, novelUrl: String): SyncRecord.Resume? {
        if (session == null) return null
        val wireSource = LibraryMirror.wireSource(sourceId, novelUrl) ?: return null
        if (SyncLimits.url(novelUrl) == null) return null
        return database.transaction { sql ->
            val here = sql.query("SELECT deviceId FROM sync_state") { it.text(0) }.firstOrNull()
            val local = novelRow(sql, sourceId, novelUrl) ?: return@transaction null
            val guard = if (sql.hasChapterProtection()) ExchangeBook.read(sql, local) else null
            resumeOf(sql, SyncIds.novelId(wireSource, novelUrl), local)
                ?.takeIf { it.hlc.deviceId != here && guard?.accepts(it) != false && !isOfAnother(sql, local, it) }
        }
    }

    /** Where the account resumes the novel in row [local], as a chapter here. */
    private fun resumeOf(sql: SyncSql, novelId: String, local: Long?): SyncRecord.Resume? =
        SyncRecords(sql).resume(novelId)?.let { if (local == null) it else SourceChapters(sql).here(local, it) }

    /** Whether [resume] is about a chapter of another edition of a source EPUB. See [SourceChapters]. */
    private fun isOfAnother(sql: SyncSql, novel: Long?, resume: SyncRecord.Resume): Boolean =
        novel != null && SourceChapters(sql).isOfAnother(novel, resume.novelId, resume.chapterId, resume.chapterTitle, resume.hlc)

    /** What Continue makes of such a [resume]: the one chapter here that has its title, if there is one. */
    private fun forContinue(sql: SyncSql, novel: Long?, resume: SyncRecord.Resume): SyncRecord.Resume? {
        if (novel == null || !isOfAnother(sql, novel, resume)) return resume
        val named = SourceChapters(sql).named(novel, resume.chapterTitle) ?: return null
        return resume.copy(chapterId = SyncIds.chapterId(resume.novelId, named), anchor = null, chapterNumber = null)
    }

    private fun novelRow(sql: SyncSql, sourceId: Long, novelUrl: String): Long? =
        sql.query("SELECT id FROM novels WHERE sourceId = ? AND url = ?", listOf(sourceId, novelUrl)) { it.long(0)!! }.firstOrNull()

    /** Reconcile a newly parsed chapter list with stored marks before opening the reader, even offline. */
    internal suspend fun chaptersArrived() {
        session?.applyChapterNotes()
    }

    /** Waits until what is being written of other devices' changes, if anything, is in the library. */
    suspend fun applied() {
        if (session != null) database.transaction { }
    }

    private fun elapsed(): Long = clock.monotonicMillis() ?: clock.wallMillis()

    /** Notifies the running session (if any) when the reader toggles extension sync. */
    suspend fun onExtensionsSwitchChanged(enabled: Boolean): Unit = control.withLock {
        val running = session
        if (running != null) {
            running.engine.onExtensionsSwitchChanged(enabled)
        } else if (!enabled) {
            SqlSyncStore(database).transaction {
                resetExtensionLane()
            }
        }
    }

    /** Runs to its end even when the caller is cancelled, so that [status] is never left behind. */
    private suspend fun stopSession(reconnectingTo: String? = null) = withContext(NonCancellable) {
        val running = session
        session = null
        _live.value = null
        running?.ready = false
        // The lane may still own the previous local engine after a failed reconnect.
        val local = extensionLane?.state?.value
        if (local != null && local.owner.account != reconnectingTo) {
            extensionLane?.close(local.engine)
            local.engine.invalidateExtensionSession(dropEdits = false)
        }
        if (running == null) return@withContext
        if (running.engine !== local?.engine) running.engine.invalidateExtensionSession(dropEdits = false)
        running.job.cancelAndJoin()
        // Nobody waits for a sync that will not come.
        running.done.value = Long.MAX_VALUE
        _live.value = null
        _status.value = SyncStatus.Off
    }

    private suspend fun run(session: Session): Unit = coroutineScope {
        launch { watch(session) }
        launch { watchDeferred(session) }
        launch { watchNetwork(session) }
        val interval = session.connection.intervalMillis
        var failures = 0
        // Milliseconds to the next sync of its own; null waits for a request.
        var wait: Long? = 0
        // The service did not answer: a change of the library would fail the same way and lengthen the wait.
        var backingOff = false
        // The part of the wait the service asked for: nothing cuts it short.
        var held = 0L
        var heldFailure: SyncStatus.Failed? = null
        var lastBackoffFailure: SyncStatus.Failed? = null
        var pendingReconnectReset = false
        var awaitedSources = false
        while (true) {
            val needsSettle = !isOffline() && session.needsReconnectSync &&
                session.settledGeneration != network.snapshot.value.generation &&
                !session.workerWake.get()
            if (wait != null && (isOffline() || needsSettle) && !session.asked.get()) {
                awaitNetwork(session)
                val remainingHeld = session.heldUntil?.let { (it - elapsed()).coerceAtLeast(0) } ?: 0L
                if (session.asked.get()) {
                    held = 0L
                    wait = 0L
                } else if (remainingHeld > 0L) {
                    held = remainingHeld
                    wait = maxOf(session.left(wait, session.ended), remainingHeld)
                    heldFailure?.let { _status.value = it.copy(next = clock.wallMillis() + wait) }
                } else {
                    held = 0L
                    session.heldUntil = null
                    heldFailure = null
                    if (session.reconnected.get() || session.workerWake.get() || session.needsReconnectSync) {
                        val gap = if (backingOff && !session.workerWake.get()) session.left(SPACING, session.lastOnlineFailure) else 0L
                        if (gap == 0L) {
                            failures = 0
                            backingOff = false
                            lastBackoffFailure = null
                            wait = 0L
                        } else {
                            wait = gap
                            lastBackoffFailure?.let { _status.value = it.copy(next = clock.wallMillis() + gap) }
                        }
                    }
                }
            }
            // A wait the service asked for is the person's to cut short, or that of someone who comes back much later.
            val early = held > 0 && withTimeoutOrNull(held) {
                session.awaitRequest(RETRY_ON_RETURN, allowOfflineBreak = true)
            } != null
            if (wait != null && isOffline() && !session.asked.get()) continue
            val woken = early || when (val time = wait?.minus(held)?.coerceAtLeast(0)) {
                // A halted runner hears only a person, for the same reason.
                null -> { session.awaitRequest(null); true }
                0L -> false
                else -> withTimeoutOrNull(time) {
                    if (backingOff) session.awaitRequest(SPACING, allowReconnect = true, allowOfflineBreak = true)
                    else session.wake.receive()
                } != null
            }
            if (wait != null && isOffline() && !session.asked.get()) continue
            // Whoever asked while the service's own wait ran is answered by this sync.
            session.wake.tryReceive()
            val asked = session.asked.getAndSet(false)
            val returned = session.returned.getAndSet(false)
            val reconnected = session.reconnected.getAndSet(false)
            val workerWake = session.workerWake.getAndSet(false)
            if (reconnected && backingOff && held == 0L && !asked && !workerWake) {
                val gap = session.left(SPACING, session.lastOnlineFailure)
                if (gap > 0L) {
                    // A make-before-break network switch within SPACING of a failure shortens
                    // the backoff to the remaining SPACING window instead of sleeping minutes.
                    wait = gap
                    pendingReconnectReset = true
                    lastBackoffFailure?.let { _status.value = it.copy(next = clock.wallMillis() + gap) }
                    continue
                }
            }
            val resetAfterSpacing = pendingReconnectReset && session.left(SPACING, session.lastOnlineFailure) == 0L
            pendingReconnectReset = false
            val sends = session.sends.getAndSet(false) || !woken || reconnected || workerWake || resetAfterSpacing
            if ((reconnected || workerWake || resetAfterSpacing) && backingOff && held == 0L) {
                if (workerWake || session.left(SPACING, session.lastOnlineFailure) == 0L) {
                    failures = 0
                    backingOff = false
                    lastBackoffFailure = null
                }
            }
            session.full?.let { full ->
                val opened = returned && session.left(RETRY_ON_RETURN, full.since) == 0L
                if (asked || opened || elapsed() >= full.until) session.full = null
            }
            val fetches = !asked && (!sends || session.full != null)
            val callStartGen = network.snapshot.value.generation
            session.began++
            session.offlineDuringCall = isOffline()
            // Fetching is no news to the person: only what it brings is.
            if (!fetches) {
                session.changed = null
                if (!isOffline()) session.lastAttemptedGeneration = callStartGen
                _status.value = SyncStatus.Syncing
            }
            var sent = !fetches
            val outcome = try {
                if (!awaitedSources) {
                    awaitedSources = true
                    awaitSourceNames()
                }
                val report = try {
                    (if (fetches) session.fetch() else null) ?: run { sent = true; session.sync() }
                } catch (limit: SyncRemoteException) {
                    if (!limit.throttled) throw limit
                    // The changes stay queued, and what other devices changed has been brought.
                    val at = elapsed()
                    session.full = Full(at, at + maxOf(heldFor(limit.retryAfterSeconds), RETRY_BASE))
                    limit.report ?: SyncReport()
                }
                extensionLane?.afterSync(session.engine, report)
                val (rejected, waiting, asked, deviceId) = database.transaction { sql ->
                    sql.query(
                        "SELECT (SELECT COUNT(*) FROM sync_outbox WHERE rejection IS NOT NULL), " +
                            "EXISTS (SELECT 1 FROM sync_changes WHERE field = '${LibraryMirror.BACKFILL}'), " +
                            "EXISTS (SELECT 1 FROM sync_changes WHERE field = '${LibraryMirror.ASKED}'), " +
                            "(SELECT deviceId FROM sync_state)",
                    ) { Left(it.long(0)!!, it.long(1) == 1L, it.long(2) == 1L, it.text(3)) }.single()
                }
                // A full pull brought what the mirror waited for to fill the gaps: they go in one more sync.
                if (report.fullResync && waiting) session.request(send = true)
                // A pull brought marks older than what the user asked for here: that is said now, not at the next change.
                if (asked && session.full == null) session.request(send = true)
                // A fetch may have drained pending edits from sync_changes into sync_outbox; if watch() is not
                // currently waiting to push them (e.g. edits made offline), send them now instead of showing "Last synced".
                // A clock-paused extension is still visible as waiting. A second pull cannot send it.
                val followUpSend = !sent && report.unsent && session.full == null && !session.watchPending &&
                    (!extensionsEnabled() || session.waits())
                if (followUpSend) session.request(send = true)
                if (deviceId != null && this@SyncRunner.session === session) _live.value = LiveSync(session.connection.session, deviceId)
                Result.success(Triple(report, rejected.toInt(), (session.full != null && session.waits()) to followUpSend))
            } catch (failure: Exception) {
                // A cancellation that is not this session's, such as a timeout inside the remote, is a failure like any other.
                currentCoroutineContext().ensureActive()
                Result.failure(failure)
            }
            val now = clock.wallMillis()
            val ended = elapsed()
            session.ended = ended
            if (sent) session.sent = ended
            held = 0
            session.heldUntil = null
            heldFailure = null
            val synced = outcome.getOrNull()
            if (synced != null) {
                val (report, rejected, flags) = synced
                val (sending, followUpSend) = flags
                failures = 0
                backingOff = false
                lastBackoffFailure = null
                session.lastOnlineFailure = null
                val nowOffline = isOffline()
                if (!nowOffline) session.lastSyncedGeneration = network.snapshot.value.generation
                session.needsReconnectSync = nowOffline
                val untilSending = session.full?.let { (it.until - ended).coerceAtLeast(0) }
                // Fetching does not put off the next sync that sends.
                val ordinary = untilSending?.let { minOf(interval, it) } ?: session.left(interval, session.sent)
                // The extension retry is just another wake. New library changes can always cut it short.
                val retry = report.extensionRetryAtMillis?.takeIf { untilSending == null && extensionsEnabled() }
                wait = if (retry == null) ordinary else minOf(ordinary, (retry - now).coerceAtLeast(0))
                if (!followUpSend) {
                    _status.value = SyncStatus.Synced(
                        report, now, now + wait, maxOf(report.rejected, rejected),
                        sendsAt = untilSending?.takeIf { sending }?.let { now + it },
                    )
                }
                session.ready = !nowOffline
                session.done.value = session.began
                if (!followUpSend) _synced.tryEmit(Unit)
                continue
            }
            val failure = outcome.exceptionOrNull()!!
            val refusal = failure as? SyncRemoteException
            val lockerPause = (failure as? BookStorageExceededException)?.pause
            val remote = if (lockerPause != null) RemoteFailure.QUOTA_EXCEEDED else refusal?.failure
            // A failure caused by going offline or switching networks does not grow backoff.
            val lostOrSwitched = session.offlineDuringCall || isOffline() || network.snapshot.value.generation != callStartGen
            if (remote == RemoteFailure.UNAVAILABLE && refusal?.retryAfterSeconds == null && lostOrSwitched) {
                backingOff = false
                lastBackoffFailure = null
                session.needsReconnectSync = true
                wait = 0L
                if (isOffline()) {
                    session.ready = false
                    wentOffline(session)
                }
                session.done.value = session.began
                continue
            }
            backingOff = remote == RemoteFailure.UNAVAILABLE || remote == RemoteFailure.REQUEST_IN_FLIGHT
            // Another kind of failure ends the row: the next backoff starts from the beginning.
            if (!backingOff) {
                failures = 0
                lastBackoffFailure = null
            }
            if (failure is SyncAccountException || remote in HALTING) {
                _live.value = null
                // A token rejection halts transport. Account expiry, sign-out and account
                // replacement end the owner through stop/leave, even without another sync.
                if (failure is SyncAccountException) {
                    extensionLane?.close(session.engine)
                    session.engine.invalidateExtensionSession(dropEdits = false)
                }
            }
            wait = when {
                failure is SyncAccountException -> null
                remote in HALTING -> null
                backingOff -> {
                    session.lastOnlineFailure = ended
                    held = heldFor(refusal?.retryAfterSeconds)
                    if (held > 0) session.heldUntil = ended + held
                    maxOf(held, retryAfter(failures++, interval))
                }
                else -> interval
            }
            val failedStatus = SyncStatus.Failed(
                remote, failure.syncDiagnostic(), now, wait?.let { now + it },
                quotaCode = if (lockerPause != null) "book_storage" else refusal?.quotaCode,
                pause = lockerPause ?: refusal?.pause,
            )
            if (held > 0) heldFailure = failedStatus
            if (backingOff) lastBackoffFailure = failedStatus
            _status.value = failedStatus
            session.ready = !backingOff && wait != null && !isOffline()
            session.done.value = session.began
        }
    }

    /**
     * Says that there is no network, and has the system wake the app for what waits to be sent. With nothing to send
     * it asks for nothing: Android closes the network to an app in the background and opens it for the app's work, so
     * each work would end with the network closed again and lead to the next.
     */
    private suspend fun wentOffline(session: Session, isShown: Boolean = true) {
        val waiting = runCatching { session.waits() }.getOrDefault(false)
        if (isShown) _status.value = SyncStatus.Offline(waiting)
        if (waiting) onOfflineWait()
    }

    /**
     * Waits while the current network is offline, or until a newly returned network has stayed up
     * through its settle window. Depends directly on [SyncNetwork.snapshot] so it can never stay
     * blocked while the network is usable and settled.
     */
    private suspend fun awaitNetwork(session: Session) {
        val current = network.snapshot.value
        if (current.state == NetworkState.USABLE && session.settledGeneration == current.generation) return
        if (!isOffline() && (session.asked.get() || session.workerWake.get())) return
        if (isOffline()) {
            session.ready = false
            session.needsReconnectSync = true
            wentOffline(session)
        }
        coroutineScope {
            val done = Channel<Unit>(Channel.CONFLATED)
            val netJob = launch {
                network.snapshot.collectLatest { snap ->
                    when (snap.state) {
                        NetworkState.OFFLINE -> {
                            session.ready = false
                            session.needsReconnectSync = true
                            wentOffline(session)
                        }
                        NetworkState.UNVALIDATED -> {
                            if (session.settledGeneration != snap.generation) {
                                delay(unvalidatedWaitMillis)
                                session.settledGeneration = snap.generation
                            }
                            done.trySend(Unit)
                        }
                        NetworkState.USABLE -> {
                            if (session.settledGeneration != snap.generation) {
                                delay(reconnectSettleMillis)
                                session.settledGeneration = snap.generation
                            }
                            done.trySend(Unit)
                        }
                    }
                }
            }
            val wakeJob = launch {
                while (true) {
                    session.wake.receive()
                    if (session.asked.get() || (session.workerWake.get() && !isOffline())) {
                        done.trySend(Unit)
                        break
                    }
                    if (isOffline()) {
                        val waiting = runCatching { session.waits() }.getOrDefault(false)
                        if ((_status.value as? SyncStatus.Offline)?.waiting != waiting) {
                            _status.value = SyncStatus.Offline(waiting = waiting)
                        }
                        if (waiting) onOfflineWait()
                    }
                }
            }
            try {
                done.receive()
            } finally {
                netJob.cancel()
                wakeJob.cancel()
            }
        }
    }

    /** Watches usable network transitions and default-network switches without polling. */
    private suspend fun watchNetwork(session: Session) {
        val initial = network.snapshot.value
        var sawOffline = initial.state == NetworkState.OFFLINE
        var sawUnvalidated = initial.state == NetworkState.UNVALIDATED
        var lastGeneration = initial.generation
        network.snapshot.collectLatest { snap ->
            val switched = snap.generation != lastGeneration
            when (snap.state) {
                NetworkState.OFFLINE -> {
                    sawOffline = true
                    sawUnvalidated = false
                    lastGeneration = snap.generation
                    session.offlineDuringCall = true
                    session.needsReconnectSync = true
                    session.ready = false
                    if (!session.halted) {
                        wentOffline(session, isShown = _status.value != SyncStatus.Syncing)
                        session.wake.trySend(Unit)
                    }
                }
                NetworkState.UNVALIDATED -> {
                    sawUnvalidated = true
                    if (sawOffline || switched) {
                        delay(unvalidatedWaitMillis)
                        sawOffline = false
                        lastGeneration = snap.generation
                        session.settledGeneration = snap.generation
                        if (!session.halted) {
                            _reconnected.tryEmit(Unit)
                            if (session.lastAttemptedGeneration != snap.generation && session.lastSyncedGeneration != snap.generation) {
                                session.onReconnect()
                            }
                        }
                    }
                }
                NetworkState.USABLE -> {
                    val validatedNow = sawUnvalidated
                    if (sawOffline || validatedNow || switched) {
                        delay(reconnectSettleMillis)
                        sawOffline = false
                        sawUnvalidated = false
                        lastGeneration = snap.generation
                        session.settledGeneration = snap.generation
                        if (!session.halted) {
                            _reconnected.tryEmit(Unit)
                            if (session.lastSyncedGeneration != snap.generation &&
                                (validatedNow || session.lastAttemptedGeneration != snap.generation)
                            ) {
                                session.onReconnect()
                            }
                        }
                    }
                }
            }
        }
    }

    /** Reconciles stored remote progress once an active reader closes without writing newer local progress. */
    private suspend fun watchDeferred(session: Session) {
        deferredReleases.collect { release ->
            session.rememberDeferred(release)
            try {
                session.reconcilePendingDeferred()
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                onDeferredReconcileFailure(failure)
                if (this@SyncRunner.session === session && !session.halted && _status.value != SyncStatus.Syncing) {
                    val now = clock.wallMillis()
                    _status.value = SyncStatus.Failed(
                        failure = null,
                        message = failure.syncDiagnostic(),
                        at = now,
                        next = now + session.connection.intervalMillis,
                    )
                }
            }
        }
    }

    /** Wakes the session when the mirror noted a change and the user has had time to finish. */
    private suspend fun watch(session: Session) {
        changes.collectLatest {
            session.watchPending = true
            try {
                val first = session.changed ?: elapsed().also { session.changed = it }
                // Each change starts the rest over, so someone who never rests is not waited for for ever.
                delay(minOf(settleMillis, session.left(READING, first)))
                val (noted, beyondProgress) = try {
                    val (notes, more) = database.transaction { sql ->
                        sql.query(
                            "SELECT EXISTS (SELECT 1 FROM sync_changes) " +
                                "OR (EXISTS (SELECT 1 FROM sync_state WHERE ',' || COALESCE(features, '') || ',' LIKE '%,chapterMarks,%') " +
                                "AND EXISTS (SELECT 1 FROM sync_mark_actions)) " +
                                "OR EXISTS (SELECT 1 FROM sync_pending_reconcile), " +
                                "EXISTS (SELECT 1 FROM sync_changes WHERE field != '${LibraryMirror.PROGRESS}') " +
                                "OR (EXISTS (SELECT 1 FROM sync_state WHERE ',' || COALESCE(features, '') || ',' LIKE '%,chapterMarks,%') " +
                                "AND EXISTS (SELECT 1 FROM sync_mark_actions)) " +
                                "OR EXISTS (SELECT 1 FROM sync_pending_reconcile)",
                        ) { (it.long(0) == 1L) to (it.long(1) == 1L) }
                    }.single()
                    // A fetch meanwhile made edits of the notes, and sent none.
                    val (edits, hasExt) = SqlSyncStore(database).transaction {
                        val lib = sendable(SOME_EDITS)
                        val ext = !notes && lib.isEmpty() && extensionsEnabled() && hasActionableExtensionEdits(clock.wallMillis())
                        lib.map { it.edit } to ext
                    }
                    if (notes || edits.isNotEmpty()) session.engine.signalLibraryWork()
                    (notes || edits.isNotEmpty() || hasExt) to (more || hasExt || edits.size == SOME_EDITS || edits.any { !it.isProgress() })
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The sync that follows reports what is wrong with the database.
                    true to true
                }
                if (!noted) {
                    session.changed = null
                    return@collectLatest
                }
                if (!beyondProgress && session.firstPlaceChapterId == null) delay(session.left(READING, session.sent))
                // While the service takes no changes there is nothing to ask it for. They go once it does.
                val full = session.full ?: return@collectLatest session.request(send = true)
                _status.update {
                    if (it is SyncStatus.Synced && it.sendsAt == null) it.copy(sendsAt = clock.wallMillis() + (full.until - elapsed()).coerceAtLeast(0)) else it
                }
            } finally {
                session.watchPending = false
            }
        }
    }

    companion object {
        private fun Throwable.syncDiagnostic(): String =
            message?.takeUnless { it.contains("https:", ignoreCase = true) || it.contains("http:", ignoreCase = true) }
                ?: javaClass.simpleName

        private val BASELINES = setOf(
            "sync_categories", "sync_novels", "sync_chapter_states", "sync_resumes", "sync_repos", "sync_sources", "sync_extension_tombstones",
        )
        private val SAVED = BASELINES + "sync_state"

        /** With this many edits waiting, one of them is surely more than a place. */
        private const val SOME_EDITS = 20

        /** An edit the reader makes by moving in a chapter. */
        private fun SyncEdit.isProgress() = this is SyncEdit.PutChapterState && progress != null && read == null && firstReadAt == null

        /** How long a change settles before it is synced. */
        const val SETTLE = 5_000L

        /** How long a returned usable network settles before triggering a sync, to avoid flap bursts. */
        const val RECONNECT_SETTLE = 2_000L

        /** How long an unvalidated network is given to validate before trying once. */
        const val UNVALIDATED_WAIT = 4_000L

        /** The least time from one sync to the next that a [refresh] asks for. */
        const val SPACING = 30_000L

        /** The least time from one sync that sends to the next that has only a place in a chapter to send. */
        const val READING = 60_000L

        /** How soon after the service named a limit coming back to the app tries again. */
        const val RETRY_ON_RETURN = 15 * 60_000L

        /** The first wait after the service or the network failed. */
        const val RETRY_BASE = 30_000L

        internal fun retryAfter(failures: Int, interval: Long): Long =
            (RETRY_BASE shl failures.coerceAtMost(20)).coerceAtMost(interval)

        /**
         * The longest wait the service can ask for. It names the end of its day at the daily
         * limit, but a plan can change and a clock can be wrong: asking once an hour costs little.
         */
        const val MAX_HELD = 60 * 60_000L

        internal fun heldFor(seconds: Long?): Long = (seconds ?: 0).coerceIn(0, MAX_HELD / 1000) * 1000

        /** What only a person can change: asking again by itself would get the same answer. */
        val HALTING = setOf(
            RemoteFailure.SIGNED_OUT, RemoteFailure.ACCOUNT_NOT_PROVISIONED, RemoteFailure.ACCOUNT_DELETING,
            RemoteFailure.ACCOUNT_UNAVAILABLE, RemoteFailure.QUOTA_EXCEEDED,
        )
    }
}
