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
 * The service took no socket because the account holds as many as it may (HTTP 429).
 * Its slots are given back only when a device closes its socket or its lease ends, so
 * asking again soon gets the same answer.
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
 * - A socket the service refused for the account's limit ([NudgeRefusedException]) is asked
 *   for again much later, also when [run] is started again meanwhile, as an app does each
 *   time it comes to the front.
 * - While no socket is open, for whatever reason, [fetch] is asked every
 *   [NudgeTiming.fetch]. Give it something that only pulls.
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
    /** A clock that only goes forward, in milliseconds. */
    private val elapsed: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    @Volatile private var held = false

    /** Refusals in a row, and until when the last one holds. They outlive a [run]. */
    private var refusals = 0
    private var refusedUntil: Long? = null

    /** The highest sequence nudged since the last pull it asked for, or -1. */
    private val nudged = AtomicLong(-1)
    private val burst = Channel<Unit>(Channel.CONFLATED)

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
            while (true) {
                refusedUntil?.let { delay((it - elapsed()).coerceIn(0, timing.refusedMax)) }
                val socket = try {
                    open()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (refused: SyncRemoteException) {
                    if (refused.failure in STOPPING) return@coroutineScope refused.failure
                    null
                } catch (_: NudgeRefusedException) {
                    refusedUntil = elapsed() + jittered(timing.refusedBase, timing.refusedMax, refusals++)
                    continue
                } catch (_: Exception) {
                    // A ticket or socket that failed is no sync failure: try again later.
                    null
                }
                if (socket != null && hold(socket)) attempt = 0
                delay(backoff(attempt++))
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

    /** Reads [socket] until it closes. True when it stayed up long enough to count as stable. */
    private suspend fun hold(socket: NudgeSocket): Boolean {
        var stable = false
        refusals = 0
        refusedUntil = null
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
                val settle = launch {
                    delay(timing.stable)
                    stable = true
                }
                reader.join()
                keepalive.cancel()
                settle.cancel()
            }
        } finally {
            held = false
            withContext(NonCancellable) { socket.close() }
        }
        return stable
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
