package io.grimoire.reading.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Random
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** A captured action no longer belongs to the current session. Abort the whole app transaction. */
class SessionAbortedException internal constructor() : IllegalStateException("Sync session ended")

/** One binding per engine. A cleared or replaced device never rebinds an old engine. */
internal class SyncRunSession(
    private val raw: SyncStore,
    private val account: String,
    private val preference: () -> Boolean,
    private val random: Random,
    private val checksAtTransport: Boolean,
) {
    private val epoch = AtomicLong()
    private val librarySignals = AtomicLong()
    private val changes = Mutex()
    private val lock = Any()
    private val calling = ThreadLocal<SyncDispatch?>()
    @Volatile private var active: Pair<SyncDispatch, Job>? = null
    @Volatile private var ended = false
    @Volatile private var switchedOff = false
    @Volatile private var device: String? = null

    val generation get() = epoch.get()
    val libraryGeneration get() = librarySignals.get()
    fun enabled() = !ended && !switchedOff && preference()
    fun preferenceOff() = !preference()
    fun allows(start: Long) = generation == start && enabled()

    fun requireDevice(state: SyncState?, expected: String): SyncState {
        if (ended) throw SessionAbortedException()
        if (state == null || state.account != account || state.deviceId != expected) throw ownerChanged()
        return state
    }

    // A deliberate stop is silent. Unexpected store replacement must halt the runner and clear its live identity.
    private fun ownerChanged() = SyncAccountException("The sync account or device changed")

    fun initialState(): SyncState = SyncState(account, SyncIds.newDeviceId(random))

    fun bind(state: SyncState): Unit = synchronized(lock) {
        if (ended) throw SessionAbortedException()
        val expected = device
        if (expected == null) {
            if (state.account != account) throw SyncAccountException("The sync state on this device belongs to another account")
            device = state.deviceId
        } else requireDevice(state, expected)
    }

    fun commitActionDevice(created: String): Unit = synchronized(lock) {
        if (!ended && device == null) device = created
    }

    suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T {
        var created: SyncState? = null
        val result = raw.transaction {
            if (ended) throw SessionAbortedException()
            val current = state()
            if (current != null) bind(current) else if (device != null) throw ownerChanged()
            block().also {
                if (ended) throw SessionAbortedException()
                if (current == null) created = state()
            }
        }
        // A mirror can still fail in settle(), and the database can reject the commit itself.
        created?.let(::bind)
        return result
    }

    suspend fun prepareAction(transaction: SyncTransaction) {
        val current = transaction.state()
        // Every ticket in a compound action must see the same uncommitted device,
        // including when the engine is still bound to an unexpectedly cleared store.
        val created = transaction.pendingActionDevice
        if (created != null) {
            if (created.session !== this) throw ownerChanged()
            requireDevice(current, created.deviceId)
        } else if (current != null) {
            bind(current)
        } else {
            // An authorized action can precede the first network call. Commit the new
            // identity with the action, without rebinding an old engine after a wipe.
            val fresh = initialState()
            transaction.saveState(fresh)
            transaction.pendingActionDevice = PendingActionDevice(this, fresh.deviceId)
        }
    }

    suspend fun <T> extensionTransaction(start: Long, block: suspend SyncTransaction.() -> T): T? = try {
        transaction {
            if (!allows(start)) return@transaction null
            block().also { if (!allows(start)) throw SessionAbortedException() }
        }
    } catch (_: SessionAbortedException) {
        null
    }

    /** Replace ends the last automatic attempt, even if the transport lost its reply. */
    suspend fun suppressAutomaticUploads(block: suspend () -> Unit) = changes.withLock {
        if (ended) throw SessionAbortedException()
        val wasOff = switchedOff
        try {
            drain(signOut = false)
            block()
        } finally {
            switchedOff = wasOff
        }
    }

    /** Invalidate before cancelling. Join the request outside the database lock. */
    private suspend fun drain(signOut: Boolean) {
        val request = synchronized(lock) {
            if (signOut) ended = true
            switchedOff = true
            epoch.incrementAndGet()
            active?.takeIf { signOut || it.first.extension }
        }
        // A token provider can itself sign out. Its enclosing send is fenced again after it returns.
        if (request != null && calling.get() !== request.first) request.second.cancelAndJoin()
    }

    suspend fun change(signOut: Boolean, enabled: Boolean, discard: Boolean) = changes.withLock {
        if (ended) return@withLock
        drain(signOut)
        if (discard && (!signOut || device != null)) raw.transaction {
            val current = state()?.takeIf { it.account == account && (device == null || device == it.deviceId) }
                ?: return@transaction
            resetExtensionLane(current)
        }
        switchedOff = !enabled
    }

    /** New library work can release a stalled optional transport without discarding its frozen token. */
    fun yieldToLibrary() {
        // The batch may be frozen but the request job not registered yet. A dispatch in that
        // gap must also yield, including registration and token refresh.
        librarySignals.getAndIncrement()
        val request = active ?: return
        if (!request.first.extension || calling.get() === request.first) return
        request.first.yielded = true
        request.second.cancel()
    }

    /** All remote entry points, including registration, and the HTTP layer after every token lookup. */
    suspend fun <T> request(
        expected: String, guard: (() -> Boolean)?, beforeSend: (suspend () -> Unit)? = null, send: suspend () -> T,
    ): T = supervisorScope {
        val dispatch = SyncDispatch(guard != null, once = beforeSend != null) { prepare ->
            if (ended || guard?.invoke() == false) throw SessionAbortedException()
            val matches = raw.matchesSession(account, expected)
            if (ended || guard?.invoke() == false) throw SessionAbortedException()
            if (!matches) throw ownerChanged()
            if (prepare) beforeSend?.invoke()
            if (ended) throw SessionAbortedException()
        }
        val job = async(dispatch + calling.asContextElement(dispatch), start = CoroutineStart.LAZY) {
            // HttpSyncRemote checks the owner immediately before each actual transport send,
            // including forced refresh. Other remotes have only this dispatch boundary.
            if (ended || guard?.invoke() == false) throw SessionAbortedException()
            if (!checksAtTransport) dispatch.check(true)
            send()
        }
        synchronized(lock) { active = dispatch to job }
        try {
            job.await()
        } catch (failure: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (dispatch.yielded || ended || guard?.invoke() == false) throw SessionAbortedException()
            throw failure
        } finally {
            synchronized(lock) { active = null }
        }
    }
}

internal class SyncDispatch(
    val extension: Boolean,
    /** Somebody was asked for this one request: see [SyncHttpRequest.once]. */
    val once: Boolean = false,
    /** The follow-up account read checks ownership without preparing the original push again. */
    val check: suspend (prepare: Boolean) -> Unit,
) : AbstractCoroutineContextElement(Key) {
    @Volatile var yielded = false
    companion object Key : CoroutineContext.Key<SyncDispatch>
}

/**
 * Capture before waiting for a local repository/install transaction. Use [queue] inside that
 * transaction so an action cannot follow an account change or an OFF/ON cycle into a new queue.
 * Obtain a fresh ticket for every action. The first local write initializes the signed-in
 * store offline. If a bound store was cleared, the old engine must be replaced before sending.
 * Allow [SessionAbortedException] and [SyncAccountException] to escape
 * the transaction. A null result is a normal local-only skip.
 */
class ExtensionAction internal constructor(
    private val session: SyncRunSession,
    private val start: Long,
) {
    suspend fun queue(
        transaction: SyncTransaction,
        write: suspend SyncTransaction.() -> QueuedEdit?,
    ): QueuedEdit? {
        if (!session.allows(start)) throw SessionAbortedException()
        session.prepareAction(transaction)
        if (!session.allows(start)) throw SessionAbortedException()
        val queued = transaction.write()
        if (!session.allows(start)) throw SessionAbortedException()
        return queued
    }
}
