package io.grimoire.app.data.sync

import io.grimoire.reading.sync.HttpCellRemote
import io.grimoire.reading.sync.NudgeConnector
import io.grimoire.reading.sync.SyncNudgeClient
import io.grimoire.reading.sync.SyncTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Holds the Sync Nudge WebSocket while, and only while, the app is in the foreground and
 * [SyncRunner.live] names a session: signed in, a registered device, and a sync that is
 * not halted on the account. A session without a [wsUrl][io.grimoire.reading.sync.SyncSession.wsUrl]
 * (a debug build's local connection, or an account whose cell is not known yet) holds none.
 *
 * Leaving the foreground, signing out or a halt closes the socket at once. A socket or ticket
 * that fails changes nothing of [SyncRunner.status]. While there is none, the app asks for
 * news once a minute instead ([SyncRunner.nudge], which sends nothing).
 */
class SyncNudges(
    private val runner: SyncRunner,
    private val scope: CoroutineScope,
    private val clientFor: (LiveSync) -> SyncNudgeClient,
) {
    @Volatile private var client: Pair<LiveSync, SyncNudgeClient>? = null
    private val foreground = MutableStateFlow(false)
    private var job: Job? = null

    /** Whether the app is in the foreground, as the process lifecycle says. */
    val inForeground: StateFlow<Boolean> = foreground.asStateFlow()

    fun foreground() {
        foreground.value = true
    }

    fun background() {
        foreground.value = false
    }

    /** Starts following the app and the runner. Once. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Synchronized
    fun start() {
        if (job != null) return
        job = scope.launch {
            launch {
                runner.reconnected.collect {
                    if (foreground.value) client?.second?.networkReturned()
                }
            }
            combine(foreground, runner.live) { shown, live -> live?.takeIf { shown && it.session.wsUrl != null } }
                .distinctUntilChanged()
                .collectLatest { live ->
                    if (live == null) return@collectLatest
                    // The same client for the same session: it remembers that the service refused a socket.
                    val held = client?.takeIf { it.first == live }?.second ?: clientFor(live).also { client = live to it }
                    held.run()
                    // The account may hold no socket at all.
                    while (true) {
                        delay(FETCH)
                        runner.nudge()
                    }
                }
        }
    }

    companion object {
        /** How often an account that may hold no socket is asked for news. */
        private const val FETCH = 60_000L

        /** The client of the app's runner: tickets from the session's cell, sockets from [connector]. */
        fun client(runner: SyncRunner, transport: SyncTransport, connector: NudgeConnector): (LiveSync) -> SyncNudgeClient = { live ->
            val cell = HttpCellRemote(live.session, transport)
            SyncNudgeClient(
                ticket = { cell.wsTicket(live.deviceId) },
                wsUrl = live.session.wsUrl,
                connector = connector,
                cursorSeq = runner::cursorSeq,
                pull = runner::nudge,
                fetch = runner::nudge,
            )
        }
    }
}
