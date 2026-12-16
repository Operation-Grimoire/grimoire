package io.grimoire.app.auth.account

import com.operationleyline.cardea.android.BrowserResult
import io.grimoire.app.data.sync.LibraryOwnerException
import io.grimoire.app.data.sync.SyncConnection
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.reading.sync.SyncAccountException
import io.grimoire.reading.sync.SyncSessionProvider
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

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
    // An empty file survives process death without storing credentials or a browser URL.
    private val logoutMarker: File,
    private val intervalMillis: Long = SyncConnection.DEFAULT_INTERVAL,
    /**
     * True while something else steers the runner: a debug build's `adb` connection.
     * Sign-in then leaves the runner alone instead of racing it at start.
     */
    private val heldElsewhere: () -> Boolean = { false },
) {
    val sessions = AccountSessions(identity, endpoint)

    private val libraryChoice = MutableStateFlow<String?>(null)
    private val signingIn = MutableStateFlow(false)
    private val problem = MutableStateFlow<AccountProblem?>(null)
    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val started = AtomicBoolean(false)

    val state: StateFlow<AccountSyncState> = combine(
        identity.state, runner.status, libraryChoice, signingIn, problem,
    ) { account, sync, choice, busy, failure ->
        AccountSyncState(account, sync, account is AccountState.SignedIn && choice == account.account.subject, busy, failure)
    }.stateIn(scope, SharingStarted.Eagerly, AccountSyncState())

    init {
        scope.launch {
            for (command in commands) runner.ownership.withLock { run(command) }
        }
    }

    private sealed interface Command {
        data class Connect(val consentFor: String? = null) : Command
        data object Leave : Command
        data object Stop : Command
        data object SyncNow : Command
        class SignOut(val result: CompletableDeferred<String?>) : Command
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
                problem.value = if (failure.problem == AccountProblem.STORAGE) AccountProblem.RESTORE_FAILED else failure.problem
                return@launch
            }
            // Cardea can regenerate its hosted logout even after local credentials
            // are gone. Replay both idempotent steps before allowing a fresh sync.
            if (logoutMarker.exists()) {
                signOutAsync()
            } else if (restored is AccountState.SignedIn) {
                commands.send(Command.Connect())
            }
        }
    }

    private fun onEvent(event: AccountEvent) {
        when (event) {
            is AccountEvent.SignedIn -> if (clearLogout()) commands.trySend(Command.Connect())
            is AccountEvent.AccountChanged -> {
                commands.trySend(Command.Leave)
                commands.trySend(Command.Connect())
            }
            is AccountEvent.SignedOut -> commands.trySend(Command.Leave)
            is AccountEvent.Expired -> commands.trySend(Command.Stop)
        }
    }

    private suspend fun run(command: Command) {
        try {
            when (command) {
                is Command.Connect -> connect(command.consentFor)
                // A runner held elsewhere is not the account's to turn off.
                Command.Leave -> {
                    libraryChoice.value = null
                    if (!heldElsewhere()) runner.leave()
                }
                Command.Stop -> {
                    libraryChoice.value = null
                    if (!heldElsewhere()) runner.stop()
                }
                Command.SyncNow -> if (!logoutMarker.exists() && !heldElsewhere() && !runner.syncNow()) connect(null)
                is Command.SignOut -> {
                    // No start can run between leaving and clearing the session.
                    try {
                        check(logoutMarker.createNewFile() || logoutMarker.isFile)
                        libraryChoice.value = null
                        if (!heldElsewhere()) runner.leave()
                    } catch (cancelled: CancellationException) {
                        command.result.cancel(cancelled)
                        throw cancelled
                    } catch (_: Exception) {
                        // Keep the session so the user can retry sign-out before any fresh seed.
                        problem.value = AccountProblem.SYNC_NOT_STOPPED
                        command.result.complete(null)
                        return
                    }
                    try {
                        val url = identity.signOut()
                        if (url == null) clearLogout()
                        command.result.complete(url)
                    } catch (failure: AccountException) {
                        problem.value = if (failure.problem == AccountProblem.STORAGE) AccountProblem.CLEAR_FAILED else failure.problem
                        command.result.complete(null)
                    } catch (failure: Exception) {
                        command.result.completeExceptionally(failure)
                        throw failure
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Reported, never thrown: one failed change must not stop the ones after it.
            problem.value = if (command is Command.Connect || command is Command.SyncNow) {
                AccountProblem.SYNC_NOT_STARTED
            } else {
                AccountProblem.SYNC_NOT_STOPPED
            }
        }
    }

    private suspend fun connect(consentFor: String?) {
        val subject = (identity.current() as? AccountState.SignedIn)?.account?.subject ?: return
        if (logoutMarker.exists() || heldElsewhere() || (consentFor != null && consentFor != subject)) return
        // Recheck inside start, including the retry after clearing an expired session.
        val bound = SyncSessionProvider { sessions.current()?.takeIf { it.accountId == subject } }
        libraryChoice.value = null
        try {
            try {
                runner.start(bound, intervalMillis, takeLibrary = consentFor != null)
            } catch (_: SyncAccountException) {
                // The store holds the queue of an account that expired. It is never sent for this one.
                runner.leave()
                runner.start(bound, intervalMillis, takeLibrary = consentFor != null)
            }
        } catch (_: LibraryOwnerException) {
            libraryChoice.value = subject
        }
    }

    private val pendingSignIn = MutableStateFlow<String?>(null)
    val hostedSignIn: StateFlow<String?> get() = pendingSignIn

    fun signInAsync() {
        scope.launch { beginSignIn()?.let { pendingSignIn.value = it } }
    }

    fun claimSignIn(url: String): Boolean = pendingSignIn.compareAndSet(url, null)

    /** Begins a sign-in: the address to open in a Custom Tab, or null with [AccountSyncState.problem] set. */
    suspend fun beginSignIn(): String? {
        if (!signingIn.compareAndSet(false, true)) return null
        problem.value = null
        // Explicitly starting a new login supersedes any old browser logout.
        if (!clearLogout()) {
            signingIn.value = false
            return null
        }
        return try {
            identity.startSignIn()
        } catch (failure: AccountException) {
            signingIn.value = false
            problem.value = failure.problem
            null
        }
    }

    /** Finishes the sign-in with what the Custom Tab came back with. Sync starts on the event that follows. */
    suspend fun finishSignIn(result: BrowserResult) {
        try {
            // Never let a delayed redirect undo an interrupted sign-out.
            if (!logoutMarker.exists()) identity.completeSignIn(result)
        } catch (failure: AccountException) {
            // Closing the browser is the person's choice, not an error to show.
            problem.value = failure.problem.takeUnless { it == AccountProblem.CANCELLED }
        } finally {
            signingIn.value = false
        }
    }

    /** [finishSignIn] in the app's scope, so leaving the screen does not cut the token exchange short. */
    fun completeSignIn(result: BrowserResult): Job = scope.launch { finishSignIn(result) }

    private val pendingLogout = MutableStateFlow<String?>(null)
    val hostedLogout: StateFlow<String?> get() = pendingLogout

    /** Retain the hosted logout until a resumed activity can open it. */
    fun signOutAsync(): Job = scope.launch {
        try {
            signOut()?.let(::requestLogout)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The command loop reports the failure to the screen.
        }
    }

    private val launchedLogout = MutableStateFlow<String?>(null)

    private fun clearLogout(): Boolean {
        pendingLogout.value = null
        launchedLogout.value = null
        if (!logoutMarker.delete() && logoutMarker.exists()) {
            problem.value = AccountProblem.STORAGE
            return false
        }
        return true
    }

    internal fun requestLogout(url: String) {
        if (!signingIn.value && identity.current() !is AccountState.SignedIn) pendingLogout.value = url
    }

    fun claimLogout(url: String): Boolean {
        if (identity.current() is AccountState.SignedIn || !pendingLogout.compareAndSet(url, null)) return false
        launchedLogout.value = url
        return true
    }

    fun finishLogout(result: BrowserResult) {
        if (launchedLogout.value == null || identity.current() is AccountState.SignedIn) return
        if (result is BrowserResult.Redirect) {
            clearLogout()
        } else {
            problem.value = AccountProblem.LOGOUT_BROWSER_FAILED
        }
    }

    fun retryLogout() {
        val url = launchedLogout.value ?: return
        if (identity.current() is AccountState.SignedIn) return
        problem.value = null
        requestLogout(url)
    }

    /**
     * Signs out on this device: sync leaves (the queue goes, the library stays), then the
     * session goes. Returns the hosted sign-out address to open, or null.
     */
    suspend fun signOut(): String? {
        problem.value = null
        val result = CompletableDeferred<String?>()
        commands.send(Command.SignOut(result))
        return result.await()
    }

    /** Syncs now, also after a failure that halted the syncs; starts sync again when it is off. */
    fun syncNow() {
        problem.value = null
        commands.trySend(Command.SyncNow)
    }

    /** The person's answer to [AccountSyncState.libraryChoice]: this library goes to the signed-in account. */
    fun takeLibrary(subject: String) {
        if (libraryChoice.value == subject) commands.trySend(Command.Connect(subject))
    }

    fun dismissProblem() {
        if (problem.value == AccountProblem.LOGOUT_BROWSER_FAILED && !clearLogout()) return
        problem.value = null
    }
}
