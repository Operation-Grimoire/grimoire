package io.grimoire.app.data.sync

import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncAccountException
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncSqlDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Where a device syncs, and as whom. [account] names the account on this device: the
 * store refuses to sync for another one until the device [left][SyncRunner.leave]
 * sync. [token] is the bearer token the service takes.
 */
data class SyncConnection(
    val endpoint: String,
    val token: String,
    val account: String,
    val intervalMillis: Long = DEFAULT_INTERVAL,
) {
    init {
        require(account.isNotBlank()) { "The account has a name" }
        require(intervalMillis >= MIN_INTERVAL) { "A sync interval is at least $MIN_INTERVAL ms" }
    }

    /** The token stays out of logs. */
    override fun toString() = "SyncConnection(endpoint=$endpoint, account=$account, intervalMillis=$intervalMillis)"

    companion object {
        const val DEFAULT_INTERVAL = 15 * 60_000L
        const val MIN_INTERVAL = 10_000L
    }
}

/** What the runner is doing. Times are epoch milliseconds of the runner's clock. */
sealed interface SyncStatus {
    /** Not started, or stopped. Nothing is sent; the app's changes are still noted if sync was ever set up. */
    data object Off : SyncStatus

    data object Syncing : SyncStatus

    /** The last sync finished. The next runs at [next], or sooner on a change or a request. */
    data class Synced(val report: SyncReport, val at: Long, val next: Long) : SyncStatus

    /**
     * The last sync failed. [failure] is the service's answer, or null for a failure of
     * the device. With a [next] time it runs again then. Without one it waits for
     * [SyncRunner.syncNow] or a new [SyncRunner.start]: nothing changes until someone
     * acts.
     */
    data class Failed(val failure: RemoteFailure?, val message: String, val at: Long, val next: Long?) : SyncStatus
}

/**
 * Runs [SyncEngine.sync] for the app's library while sync is on: once when it starts,
 * a while after the library changes, every [SyncConnection.intervalMillis], and on
 * [syncNow]. One sync runs at a time; a request during a sync runs one more after it.
 *
 * It decides when to sync and nothing else. A failure loses nothing (see
 * [SyncEngine.sync]), so a failed sync is simply run again later:
 * - The service or the network failed ([RemoteFailure.UNAVAILABLE],
 *   [RemoteFailure.REQUEST_IN_FLIGHT]): again after [RETRY_BASE], doubling up to the
 *   interval. Only [syncNow] cuts that wait short; a change of the library does not.
 * - Nobody is signed in, the service refused the sign-in, or the account is not
 *   available ([RemoteFailure.SIGNED_OUT], [RemoteFailure.ACCOUNT_UNAVAILABLE]), or the
 *   store belongs to another account: no more syncs until [syncNow] or [start].
 * - Anything else: again after the interval.
 *
 * [changes] emits when a table the library syncs may have changed. The runner then
 * waits [settleMillis] for the user to finish, and syncs if the mirror noted a change.
 *
 * Nothing runs until [start]: an app that never starts it never touches the sync
 * tables and has no triggers.
 */
class SyncRunner(
    private val database: SyncSqlDatabase,
    private val scope: CoroutineScope,
    private val device: SyncDevice,
    private val remoteFor: (SyncConnection) -> SyncRemote,
    private val changes: Flow<Any?> = emptyFlow(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: Random = SecureRandom(),
    private val settleMillis: Long = SETTLE,
) {
    private val control = Mutex()
    @Volatile private var session: Session? = null
    private val _status = MutableStateFlow<SyncStatus>(SyncStatus.Off)
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    /** The connection of the running session, or null when off. */
    val connection: SyncConnection? get() = session?.connection

    private inner class Session(val connection: SyncConnection, val engine: SyncEngine) {
        val wake = Channel<Unit>(Channel.CONFLATED)
        val asked = AtomicBoolean(false)
        lateinit var job: Job

        /** Waits for [syncNow], and lets changes of the library pass. */
        suspend fun awaitRequest() {
            do wake.receive() while (!asked.get())
        }
    }

    /**
     * Turns sync on with [connection], in place of any connection before it, and
     * syncs at once. The first start on a device notes the whole library, so the first
     * sync sends it.
     *
     * Throws [IllegalArgumentException] for an address the remote refuses and
     * [SyncAccountException] when this device syncs for another account; sync is then
     * off. Edits the service refused before are offered again.
     */
    suspend fun start(connection: SyncConnection) = control.withLock {
        stopSession()
        val remote = remoteFor(connection)
        val mirror = LibraryMirror(random)
        val engine = SyncEngine(connection.account, device, SqlSyncStore(database, mirror), remote, clock, random)
        // The account check comes first, so a device of another account installs nothing.
        engine.retryRejected()
        database.transaction { mirror.install(it) }
        val started = Session(connection, engine)
        started.job = scope.launch { run(started) }
        session = started
    }

    /**
     * Turns sync off. A sync under way is cancelled, which loses nothing. The app's
     * changes are still noted, so the next [start] sends them.
     */
    suspend fun stop() = control.withLock { stopSession() }

    /**
     * Turns sync off and forgets it on this device: the triggers, the notes, the queue
     * and every stored record. The app's library stays as it is. The next [start],
     * for any account, is a first sync.
     */
    suspend fun leave() = control.withLock {
        stopSession()
        val mirror = LibraryMirror(random)
        database.transaction { sql ->
            mirror.uninstall(sql)
            STORE_TABLES.forEach { sql.execute("DELETE FROM $it") }
        }
    }

    /** Asks for a sync now, also after a failure that stopped the syncs. False when sync is off. */
    fun syncNow(): Boolean {
        val running = session ?: return false
        running.asked.set(true)
        running.wake.trySend(Unit)
        return true
    }

    /** Runs to its end even when the caller is cancelled, so that [status] is never left behind. */
    private suspend fun stopSession() = withContext(NonCancellable) {
        val running = session ?: return@withContext
        session = null
        running.job.cancelAndJoin()
        _status.value = SyncStatus.Off
    }

    private suspend fun run(session: Session): Unit = coroutineScope {
        launch { watch(session) }
        val interval = session.connection.intervalMillis
        var failures = 0
        // Milliseconds to the next sync of its own; null waits for a request.
        var wait: Long? = 0
        // The service did not answer: a change of the library would fail the same way and lengthen the wait.
        var backingOff = false
        while (true) {
            when (val time = wait) {
                // A halted runner hears only a person, for the same reason.
                null -> session.awaitRequest()
                0L -> Unit
                else -> withTimeoutOrNull(time) { if (backingOff) session.awaitRequest() else session.wake.receive() }
            }
            session.asked.set(false)
            _status.value = SyncStatus.Syncing
            val outcome = try {
                Result.success(session.engine.sync())
            } catch (failure: Exception) {
                // A cancellation that is not this session's, such as a timeout inside the remote, is a failure like any other.
                currentCoroutineContext().ensureActive()
                Result.failure(failure)
            }
            val now = clock()
            val report = outcome.getOrNull()
            if (report != null) {
                failures = 0
                backingOff = false
                wait = interval
                _status.value = SyncStatus.Synced(report, now, now + interval)
                continue
            }
            val failure = outcome.exceptionOrNull()!!
            val remote = (failure as? SyncRemoteException)?.failure
            backingOff = remote == RemoteFailure.UNAVAILABLE || remote == RemoteFailure.REQUEST_IN_FLIGHT
            // Another kind of failure ends the row: the next backoff starts from the beginning.
            if (!backingOff) failures = 0
            wait = when {
                failure is SyncAccountException -> null
                remote == RemoteFailure.SIGNED_OUT || remote == RemoteFailure.ACCOUNT_UNAVAILABLE -> null
                backingOff -> retryAfter(failures++, interval)
                else -> interval
            }
            _status.value = SyncStatus.Failed(remote, failure.message ?: failure.javaClass.simpleName, now, wait?.let { now + it })
        }
    }

    /** Wakes the session when the mirror noted a change and the user has had time to finish. */
    private suspend fun watch(session: Session) {
        changes.collectLatest {
            delay(settleMillis)
            val noted = try {
                database.transaction { sql -> sql.query("SELECT EXISTS (SELECT 1 FROM sync_changes)") { it.long(0) } }
                    .single() == 1L
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The sync that follows reports what is wrong with the database.
                true
            }
            if (noted) session.wake.trySend(Unit)
        }
    }

    companion object {
        /** How long a change settles before it is synced. */
        const val SETTLE = 5_000L

        /** The first wait after the service or the network failed. */
        const val RETRY_BASE = 30_000L

        internal fun retryAfter(failures: Int, interval: Long): Long =
            (RETRY_BASE shl failures.coerceAtMost(20)).coerceAtMost(interval)

        /** The tables of the store, emptied when the device leaves sync. */
        private val STORE_TABLES = listOf("sync_outbox", "sync_novels", "sync_categories", "sync_chapter_states", "sync_state")
    }
}
