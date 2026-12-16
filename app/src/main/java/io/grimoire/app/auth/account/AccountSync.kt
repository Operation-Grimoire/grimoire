package io.grimoire.app.auth.account

import com.operationleyline.cardea.android.BrowserResult
import io.grimoire.app.data.sync.LibraryOwnerException
import io.grimoire.app.data.sync.SyncConnection
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.reading.sync.SyncAccountException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** What the account screen shows. */
data class AccountSyncState(
    val account: AccountState = AccountState.Loading,
    val sync: SyncStatus = SyncStatus.Off,
    /**
     * Signed in, but this device's library was synced for another account before. Sync
     * stays off until the person says the library goes to this account.
     */
    val libraryChoice: Boolean = false,
    /** A browser sign-in is open. */
    val signingIn: Boolean = false,
    /** The last account or sync operation that failed, until it is dismissed. */
    val problem: AccountProblem? = null,
)

/**
 * Ties the signed-in account to the [runner]: sync runs for whoever is signed in, and
 * stops for an account that is not any more. The order of the account's events is kept,
 * and one change of the runner runs at a time:
 *
 * | Event | Runner |
 * | --- | --- |
 * | Signed in, or the saved session at start | [SyncRunner.start] for the account |
 * | Another account signed in | [SyncRunner.leave], then start for the new one |
 * | Signed out | [SyncRunner.leave]: the queue goes, the library stays |
 * | Expired | [SyncRunner.stop]: the queue stays for when the same account signs in again |
 *
 * A start that finds the store of another account (which expired, and someone else
 * signed in) leaves it first: its queue can never be sent for this one. A start that
 * finds the library was another account's waits for [takeLibrary].
 */
class AccountSync(
    private val identity: AccountIdentity,
    private val runner: SyncRunner,
    endpoint: String,
    private val scope: CoroutineScope,
    private val intervalMillis: Long = SyncConnection.DEFAULT_INTERVAL,
    /**
     * True while something else steers the runner: a debug build's `adb` connection.
     * Sign-in then leaves the runner alone instead of racing it at start.
     */
    private val heldElsewhere: () -> Boolean = { false },
) {
    val sessions = AccountSessions(identity, endpoint)

    private val libraryChoice = MutableStateFlow(false)
    private val signingIn = MutableStateFlow(false)
    private val problem = MutableStateFlow<AccountProblem?>(null)
    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val started = AtomicBoolean(false)

    val state: StateFlow<AccountSyncState> = combine(
        identity.state, runner.status, libraryChoice, signingIn, problem,
    ) { account, sync, choice, busy, failure ->
        AccountSyncState(account, sync, choice && account is AccountState.SignedIn, busy, failure)
    }.stateIn(scope, SharingStarted.Eagerly, AccountSyncState())

    init {
        scope.launch {
            for (command in commands) run(command)
        }
    }

    private sealed interface Command {
        data class Connect(val takeLibrary: Boolean) : Command
        data object Leave : Command
        data object Stop : Command
        class Done(val done: CompletableDeferred<Unit>) : Command
    }

    /**
     * Reads the saved session and syncs if someone is signed in. Once, when the app starts,
     * in its main process only: a second runner on the same database would sync alongside.
     */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        identity.addListener(::onEvent)
        scope.launch {
            val restored = try {
                identity.restore()
            } catch (failure: AccountException) {
                problem.value = failure.problem
                return@launch
            }
            if (restored is AccountState.SignedIn) commands.send(Command.Connect(takeLibrary = false))
        }
    }

    private fun onEvent(event: AccountEvent) {
        when (event) {
            is AccountEvent.SignedIn -> commands.trySend(Command.Connect(takeLibrary = false))
            is AccountEvent.AccountChanged -> {
                commands.trySend(Command.Leave)
                commands.trySend(Command.Connect(takeLibrary = false))
            }
            is AccountEvent.SignedOut -> commands.trySend(Command.Leave)
            is AccountEvent.Expired -> commands.trySend(Command.Stop)
        }
    }

    private suspend fun run(command: Command) {
        try {
            when (command) {
                is Command.Connect -> connect(command.takeLibrary)
                // A runner held elsewhere is not the account's to turn off.
                Command.Leave -> {
                    libraryChoice.value = false
                    if (!heldElsewhere()) runner.leave()
                }
                Command.Stop -> {
                    libraryChoice.value = false
                    if (!heldElsewhere()) runner.stop()
                }
                is Command.Done -> command.done.complete(Unit)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Reported, never thrown: one failed change must not stop the ones after it.
            problem.value = if (command is Command.Connect) {
                AccountProblem.SYNC_NOT_STARTED
            } else {
                AccountProblem.SYNC_NOT_STOPPED
            }
        }
    }

    private suspend fun connect(takeLibrary: Boolean) {
        if (identity.current() !is AccountState.SignedIn || heldElsewhere()) return
        libraryChoice.value = false
        try {
            try {
                runner.start(sessions, intervalMillis, takeLibrary)
            } catch (_: SyncAccountException) {
                // The store holds the queue of an account that expired. It is never sent for this one.
                runner.leave()
                runner.start(sessions, intervalMillis, takeLibrary)
            }
        } catch (_: LibraryOwnerException) {
            libraryChoice.value = true
        }
    }

    /** Waits until every change asked for so far has been made. For tests and sign-out. */
    suspend fun settle() {
        val done = CompletableDeferred<Unit>()
        commands.send(Command.Done(done))
        done.await()
    }

    /** Begins a sign-in: the address to open in a Custom Tab, or null with [AccountSyncState.problem] set. */
    suspend fun beginSignIn(): String? {
        problem.value = null
        return try {
            identity.startSignIn().also { signingIn.value = true }
        } catch (failure: AccountException) {
            problem.value = failure.problem
            null
        }
    }

    /** Finishes the sign-in with what the Custom Tab came back with. Sync starts on the event that follows. */
    suspend fun finishSignIn(result: BrowserResult) {
        try {
            identity.completeSignIn(result)
        } catch (failure: AccountException) {
            // Closing the browser is the person's choice, not an error to show.
            problem.value = failure.problem.takeUnless { it == AccountProblem.CANCELLED }
        } finally {
            signingIn.value = false
        }
    }

    /** [finishSignIn] in the app's scope, so leaving the screen does not cut the token exchange short. */
    fun completeSignIn(result: BrowserResult): Job = scope.launch { finishSignIn(result) }

    /** [signOut] in the app's scope, so leaving the screen does not leave it half done. */
    fun signOutAsync(): Deferred<String?> = scope.async { signOut() }

    /**
     * Signs out on this device: sync leaves (the queue goes, the library stays), then the
     * session goes. Returns the hosted sign-out address to open, or null.
     */
    suspend fun signOut(): String? {
        problem.value = null
        // Leave first and wait for it, so nothing more is sent for this account.
        commands.send(Command.Leave)
        settle()
        // A leave that failed stays shown: the sign-out goes ahead and that is reported.
        return try {
            identity.signOut()
        } catch (failure: AccountException) {
            problem.value = failure.problem
            null
        }
    }

    /** Syncs now, also after a failure that halted the syncs; starts sync again when it is off. */
    fun syncNow() {
        problem.value = null
        if (!heldElsewhere() && !runner.syncNow()) commands.trySend(Command.Connect(takeLibrary = false))
    }

    /** The person's answer to [AccountSyncState.libraryChoice]: this library goes to the signed-in account. */
    fun takeLibrary() {
        commands.trySend(Command.Connect(takeLibrary = true))
    }

    fun dismissProblem() {
        problem.value = null
    }
}
