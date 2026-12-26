package io.grimoire.reading.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.security.SecureRandom
import java.util.Random
import java.util.concurrent.atomic.AtomicLong

/** One open Sync Nudge WebSocket, as a platform's WebSocket client gives it. */
interface NudgeSocket {
    /** Text messages as they arrive. Closes when the socket closes, for whatever reason. */
    val incoming: ReceiveChannel<String>

    /** Queues [text] to send; false when the socket is closing or closed. */
    fun send(text: String): Boolean

    /** Closes the socket. Safe to call more than once. */
    fun close()
}

/**
 * The service took no socket because the account may hold no more (HTTP 429). Its slots
 * are given back when a device closes its socket or its lease ends, so asking again soon
 * mostly gets the same answer.
 */
class NudgeRefusedException : IOException("The account holds as many nudge sockets as it may")

/**
 * Opens sockets. [connect] returns once the socket is open and throws
 * [java.io.IOException] when it could not be, a [NudgeRefusedException] when the service
 * answered that the account holds too many. The URL carries a single-use ticket: an
 * implementation never logs it or puts it in an exception's message.
 */
fun interface NudgeConnector {
    suspend fun connect(url: String): NudgeSocket
}

/** The clocks of [SyncNudgeClient], in milliseconds. */
data class NudgeTiming(
    /** API Gateway closes a socket idle for 10 minutes: a ping goes out every 9. */
    val pingInterval: Long = 9 * 60_000L,
    /** How long a ping waits for its pong before the socket is taken for dead. */
    val pongTimeout: Long = 30_000L,
    /** Nudges within this window of the first one bring one pull. */
    val coalesce: Long = 250L,
    /** The first wait before reconnecting; it doubles with each failure, with jitter. */
    val backoffBase: Long = 1_000L,
    /** The longest wait before reconnecting. */
    val backoffMax: Long = 5 * 60_000L,
    /** A socket open this long, or that answered a ping, starts the backoff over. */
    val stable: Long = 60_000L,
    /** The first wait after the service refused a socket for the account's limit; it doubles, with jitter. */
    val refusedBase: Long = 60_000L,
    /** The longest of those waits: a socket's lease. */
    val refusedMax: Long = 15 * 60_000L,
    /** While no socket is open, how often what may have been missed is fetched. */
    val fetch: Long = 60_000L,
)

/**
 * Holds the account's Sync Nudge WebSocket while [run] runs, so a change made on another
 * device is pulled about a second later instead of at the next scheduled sync.
 *
 * - Every connect asks [ticket] for a new single-use ticket (`POST /v1/ws-ticket`) and
 *   opens its `wsUrl`, else [wsUrl], with `?ticket=`.
 * - Each socket that opens asks [pull] for one catch-up sync at once, since a nudge sent
 *   while there was no socket is lost.
 * - `{"type":"sync","seq":N}` asks [pull] for one sync per burst within
 *   [NudgeTiming.coalesce], and only when N is past [cursorSeq], the sequence the local
 *   cursor stands at.
 * - A ping every [NudgeTiming.pingInterval]; no pong within [NudgeTiming.pongTimeout]
 *   closes the socket.
 * - A socket that closes or fails to open is opened again after a jittered exponential
 *   backoff. None of that is a sync failure: the pull cadence goes on as before, and a
 *   lost nudge only delays a change to the next pull.
 * - `{"type":"reconnect"}` means that the service gave this socket up: what was missed is
 *   pulled and another socket opened, both at once.
 * - A socket the service refused for the account's limit ([NudgeRefusedException]) is asked
 *   for again much later, unless someone comes back to the app: a new [run], or [retry]
 *   where the app keeps one running, tries at once.
 * - While no socket is open, for whatever reason, [fetch] is asked at the first failure and
 *   every [NudgeTiming.fetch]. Give it something that only pulls.
 *
 * [run] returns only when the service refused the account or its plan limits (signed out,
 * not provisioned, being deleted, unavailable, quota exceeded): asking again would get the
 * same answer. Cancelling it closes the socket.
 */
class SyncNudgeClient(
    private val ticket: suspend () -> WsTicket,
    private val wsUrl: String?,
    private val connector: NudgeConnector,
    private val cursorSeq: suspend () -> Long?,
    private val pull: () -> Unit,
    private val random: Random = SecureRandom(),
    private val timing: NudgeTiming = NudgeTiming(),
    private val fetch: (() -> Unit)? = null,
) {
    @Volatile private var held = false

    /** True while waiting out a server-imposed socket refusal (HTTP 429). */
    @Volatile private var waitingRefused = false

    /** Reset reconnect backoff on the next wake after a network return. */
    @Volatile private var resetBackoff = false

    /** Force-renew an open (possibly half-open zombie) socket after a network change. */
    @Volatile private var renewing = false
    private val renew = Channel<Unit>(Channel.CONFLATED)

    /** Refusals in a row. They outlive a [run], so an app that comes and goes waits longer each time it stays. */
    private var refusals = 0

    /** Cuts the wait for the next try short. */
    private val again = Channel<Unit>(Channel.CONFLATED)

    /** The highest sequence nudged since the last pull it asked for, or -1. */
    private val nudged = AtomicLong(-1)
    private val burst = Channel<Unit>(Channel.CONFLATED)

    /**
     * Someone looks at the app again: while no socket is open, one is tried for at once, and
     * [fetch] asked if that fails. It does nothing while one is open. An app that ends [run]
     * when it is left and starts it again on coming back has no need of this.
     */
    fun retry() {
        if (!held) again.trySend(Unit)
    }

    /**
     * A usable network returned or the default network switched: resets normal reconnect backoff
     * and wakes immediately, and renews any currently held socket (which may be half-open after a
     * mobile/Wi-Fi switch). Respects HTTP 429 socket-limit refusal holds ([waitingRefused]).
     */
    fun networkReturned() {
        if (waitingRefused) return
        resetBackoff = true
        if (held) {
            renewing = true
            renew.trySend(Unit)
        } else {
            again.trySend(Unit)
        }
    }

    /** Holds the socket until cancelled. Returns the refusal that ended it. */
    suspend fun run(): RemoteFailure = coroutineScope {
        val coalescer = launch { coalesce() }
        val fallback = launch {
            while (fetch != null) {
                delay(timing.fetch)
                if (!held) fetch.invoke()
            }
        }
        try {
            var attempt = 0
            // What was missed is not fetched yet.
            var behind = true
            while (true) {
                again.tryReceive()
                var refused = false
                val socket = try {
                    open()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (refusal: SyncRemoteException) {
                    if (refusal.failure in STOPPING) return@coroutineScope refusal.failure
                    null
                } catch (_: NudgeRefusedException) {
                    refused = true
                    null
                } catch (_: Exception) {
                    // A ticket or socket that failed is no sync failure: try again later.
                    null
                }
                if (socket != null) {
                    val end = hold(socket)
                    behind = true
                    if (end.renewed) {
                        attempt = 0
                        resetBackoff = false
                        continue
                    }
                    if (end.stable) attempt = 0
                    // A service that gives each new socket up is not asked without a pause.
                    if (end.givenUp && end.stable) continue
                } else if (behind) {
                    behind = false
                    fetch?.invoke()
                }
                val wait = if (refused) jittered(timing.refusedBase, timing.refusedMax, refusals++) else backoff(attempt++)
                if (refused) {
                    // A network-return signal that arrived while open() was in flight must not bypass a 429 hold.
                    resetBackoff = false
                    again.tryReceive()
                }
                waitingRefused = refused
                val woken = try {
                    withTimeoutOrNull(wait) { again.receive() } != null
                } finally {
                    waitingRefused = false
                }
                if (woken) {
                    behind = true
                    if (resetBackoff) {
                        resetBackoff = false
                        attempt = 0
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        } finally {
            coalescer.cancel()
            fallback.cancel()
        }
    }

    private suspend fun open(): NudgeSocket {
        val url = ticket().connectUrl(wsUrl) ?: throw IOException("No safe address for the nudge socket")
        return connector.connect(url)
    }

    /** How a socket ended: [stable] when it stayed up long enough, [givenUp] when the service asked for another, [renewed] on network switch. */
    private class End(val stable: Boolean, val givenUp: Boolean, val renewed: Boolean = false)

    /** Reads [socket] until it closes, or the service gives it up, or a network change renews it. */
    private suspend fun hold(socket: NudgeSocket): End {
        var stable = false
        var givenUp = false
        var renewed = false
        refusals = 0
        renewing = false
        renew.tryReceive()
        held = true
        try {
            // A nudge sent while there was no socket is lost: pull once now.
            pull()
            coroutineScope {
                val pongs = Channel<Unit>(Channel.CONFLATED)
                val reader = launch {
                    for (text in socket.incoming) {
                        when (val frame = NudgeFrame.parse(text)) {
                            is NudgeFrame.Sync -> nudge(frame.seq)
                            NudgeFrame.Pong -> pongs.trySend(Unit)
                            NudgeFrame.Reconnect -> {
                                givenUp = true
                                pull()
                                return@launch
                            }
                            null -> Unit
                        }
                    }
                }
                val keepalive = launch {
                    while (true) {
                        delay(timing.pingInterval)
                        pongs.tryReceive()
                        if (!socket.send(NudgeFrame.PING)) break
                        withTimeoutOrNull(timing.pongTimeout) { pongs.receive() } ?: break
                        stable = true
                    }
                    reader.cancel()
                }
                val renewer = launch {
                    renew.receive()
                    renewed = true
                    reader.cancel()
                }
                val settle = launch {
                    delay(timing.stable)
                    stable = true
                }
                reader.join()
                keepalive.cancel()
                renewer.cancel()
                settle.cancel()
            }
        } finally {
            held = false
            renewing = false
            withContext(NonCancellable) { socket.close() }
        }
        return End(stable, givenUp, renewed)
    }

    private fun nudge(seq: Long) {
        nudged.accumulateAndGet(seq, ::maxOf)
        burst.trySend(Unit)
    }

    private suspend fun coalesce() {
        for (unit in burst) {
            delay(timing.coalesce)
            burst.tryReceive()
            val seq = nudged.getAndSet(-1)
            if (seq < 0) continue
            val local = try {
                cursorSeq()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (local == null || seq > local) pull()
        }
    }

    /** Full jitter in the upper half: between half and all of the doubled wait. */
    internal fun backoff(attempt: Int): Long = jittered(timing.backoffBase, timing.backoffMax, attempt)

    private fun jittered(base: Long, max: Long, attempt: Int): Long {
        val ceiling = (base shl attempt.coerceIn(0, 20)).coerceAtMost(max)
        val half = ceiling / 2
        return half + (random.nextDouble() * (ceiling - half)).toLong()
    }

    companion object {
        /** Refusals of the account or its plan limits: the client stops instead of asking again. */
        val STOPPING = setOf(
            RemoteFailure.SIGNED_OUT,
            RemoteFailure.ACCOUNT_NOT_PROVISIONED,
            RemoteFailure.ACCOUNT_DELETING,
            RemoteFailure.ACCOUNT_UNAVAILABLE,
            RemoteFailure.QUOTA_EXCEEDED,
        )
    }
}
