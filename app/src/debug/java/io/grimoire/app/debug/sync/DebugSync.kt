package io.grimoire.app.debug.sync

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.data.sync.SyncConnection
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.app.data.sync.SyncStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sync for a developer, in a debug build only: started and steered over
 * `adb shell am broadcast` (see [DebugSyncReceiver] and docs/sync.md). It drives the
 * app's one [SyncRunner], the one account sign-in drives too: a command takes the
 * runner over from a signed-in account. While its connection is saved, sign-in does
 * not start the runner (see [holdsRunner]); after SYNC_STOP or SYNC_LEAVE, "Sync now"
 * in Settings hands it back to the signed-in account. The connection is kept in a private
 * file of the debug build, so sync comes back on when the app starts again, until it
 * is stopped.
 */
@Singleton
class DebugSync @Inject constructor(
    @ApplicationContext context: Context,
    private val runner: SyncRunner,
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val saved = DebugSyncSettings(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE))

    /** The saved connection starting again. A command waits for it, so that a broadcast that starts the app finds sync as it was left. */
    @Volatile private var resuming: Job? = null

    /** Whether a developer's connection is saved: sync is theirs until SYNC_STOP or SYNC_LEAVE. */
    fun holdsRunner(): Boolean = saved.load() != null

    /** At the start of the app: logs each status, and turns sync back on if it was on. */
    fun resume() {
        scope.launch { runner.status.collect { Log.i(TAG, describe(it)) } }
        val connection = saved.load() ?: return
        resuming = scope.launch {
            try {
                runner.start(connection.connection)
            } catch (failure: Exception) {
                Log.w(TAG, "Sync did not start again: ${failure.message}")
            }
        }
    }

    /** Carries out [command] and says what came of it. */
    internal suspend fun handle(command: DebugSyncCommand): String {
        resuming?.join()
        return runner.ownership.withLock { execute(command) }
    }

    private suspend fun execute(command: DebugSyncCommand): String =
        when (command) {
            is DebugSyncCommand.Start -> {
                // A start that is refused leaves sync off. The connection before it must not come back with the app.
                saved.clear()
                // A developer who names another account after SYNC_LEAVE means this library.
                runner.start(command.connection.connection, takeLibrary = true)
                saved.save(command.connection)
                "started: ${command.connection}"
            }
            DebugSyncCommand.Now -> if (runner.syncNow()) "sync requested" else "sync is off; send ${DebugSyncCommand.START} first"
            DebugSyncCommand.Stop -> {
                runner.stop()
                saved.clear()
                "stopped"
            }
            DebugSyncCommand.Leave -> {
                runner.leave(reset = true)
                saved.clear()
                "left: sync is off and forgotten on this device"
            }
            DebugSyncCommand.Status -> "${runner.connection ?: "no connection"}; ${describe(runner.status.value)}"
        }

    companion object {
        const val TAG = "GrimoireSync"
        private const val PREFERENCES = "debug_sync"

        internal fun describe(status: SyncStatus): String = when (status) {
            SyncStatus.Off -> "off"
            SyncStatus.Syncing -> "syncing"
            is SyncStatus.Offline -> if (status.waiting) "offline (changes waiting)" else "offline"
            is SyncStatus.Synced -> "synced at ${status.at}: ${status.report}; next at ${status.next}"
            is SyncStatus.Failed ->
                "failed at ${status.at} (${status.failure ?: "on the device"}${status.quotaCode?.let { ", $it" } ?: ""}): ${status.message}; " +
                    (status.next?.let { "next at $it" } ?: "waiting for ${DebugSyncCommand.NOW} or ${DebugSyncCommand.START}")
        }
    }
}
