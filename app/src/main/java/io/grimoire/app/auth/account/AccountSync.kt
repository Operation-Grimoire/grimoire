package io.grimoire.app.auth.account

import com.operationleyline.cardea.android.BrowserResult
import io.grimoire.app.data.sync.LibraryOwnerException
import io.grimoire.app.data.sync.SyncConnection
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncAccountException
import io.grimoire.reading.sync.SyncSessionProvider
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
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
    /** The saved session could not be read: offer to read it again or to forget it. */
    val restoreFailed: Boolean = false,
    /** A sign-out began and has not finished: sync stays off until it does. */
    val signOutPending: Boolean = false,
    /** The last browser sign-in was closed by the user before finishing. */
    val signInCancelled: Boolean = false,
    /** Only while a request runs. A failed sign-out can still be pending and need a retry. */
    val signingOut: Boolean = false,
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
    /**
     * The account's home-region cell. Sign-in asks `GET /v1/bootstrap` for it, and so does
     * a start or a return to the app that finds none kept (a session saved before cells).
     */
    private val cells: AccountCells = AccountCells.fixed(endpoint),
) {
    val sessions = AccountSessions(identity, cells)

    private val libraryChoice = MutableStateFlow<String?>(null)
    private val signingIn = MutableStateFlow(false)
    private val problem = MutableStateFlow<AccountProblem?>(null)
    private val restoreFailed = MutableStateFlow(false)
    private val signOutPending = MutableStateFlow(logoutMarker.exists())
    private val signingOut = MutableStateFlow<Command.SignOut?>(null)
    private val signInCancelled = MutableStateFlow(false)
    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val started = AtomicBoolean(false)
    private val restoring = AtomicBoolean(false)

    val state: StateFlow<AccountSyncState> = combine(
        identity.state,
        runner.status,
        combine(libraryChoice, signingIn, signInCancelled, ::Triple),
        combine(problem, restoreFailed, signOutPending, ::Triple),
        signingOut,
    ) { account, sync, (choice, busy, cancelled), (failure, unread, leaving), request ->
        AccountSyncState(
            account, sync, account is AccountState.SignedIn && choice == account.account.subject, busy, failure,
            restoreFailed = unread && account == AccountState.Loading,
            signOutPending = leaving || request != null,
            signingOut = request != null,
            signInCancelled = cancelled && account !is AccountState.SignedIn,
        )
    }.stateIn(scope, SharingStarted.Eagerly, AccountSyncState())

    init {
        scope.launch {
            for (command in commands) runner.ownership.withLock { run(command) }
        }
        // Each sync that goes through is a sign the device is online: a cell not known yet is asked for.
        // A bootstrap that failed is tried again after the next one, and the one after.
        scope.launch {
            runner.synced.collect {
                val subject = (identity.current() as? AccountState.SignedIn)?.account?.subject ?: return@collect
                if (cells.stored(subject) == null) commands.trySend(Command.Recell)
            }
        }
    }

    private sealed interface Command {
        data class Connect(val consentFor: String? = null, val refreshCell: Boolean = false) : Command
        data object Recell : Command
        data object Leave : Command
        data object Stop : Command
        data object SyncNow : Command
        class SignOut(val replay: Boolean) : Command {
            val result = CompletableDeferred<Unit>()
            val markerReady = CompletableDeferred<Unit>()
        }
    }

    /**
     * Reads the saved session and syncs if someone is signed in. Once, when the app starts,
     * in its main process only: a second runner on the same database would sync alongside.
     */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        identity.addListener(::onEvent)
        restoreAsync()
    }

    /** Reads the saved session again after [AccountSyncState.restoreFailed]. */
    fun retryRestore() {
        if (started.get() && identity.current() == AccountState.Loading) restoreAsync()
    }

    private fun restoreAsync() {
        if (!restoring.compareAndSet(false, true)) return
        // The screen shows the read under way until it fails again.
        restoreFailed.value = false
        scope.launch {
            val restored = try {
                identity.restore()
            } catch (failure: AccountException) {
                problem.value = if (failure.problem == AccountProblem.STORAGE) AccountProblem.RESTORE_FAILED else failure.problem
                restoreFailed.value = true
                return@launch
            } finally {
                restoring.set(false)
            }
            restoreFailed.value = false
            if (problem.value == AccountProblem.RESTORE_FAILED) problem.value = null
            if (logoutMarker.exists()) {
                signOutAsync(replay = true)
            } else if (restored is AccountState.SignedIn) {
                runner.restoredSubject = restored.account.subject
                commands.send(Command.Connect())
            }
        }
    }

    private fun onEvent(event: AccountEvent) {
        when (event) {
            is AccountEvent.SignedIn -> {
                signInCancelled.value = false
                if (clearLogout()) commands.trySend(Command.Connect(refreshCell = true))
            }
            is AccountEvent.AccountChanged -> {
                signInCancelled.value = false
                commands.trySend(Command.Leave)
                commands.trySend(Command.Connect(refreshCell = true))
            }
            is AccountEvent.SignedOut -> {
                signInCancelled.value = false
                commands.trySend(Command.Leave)
            }
            is AccountEvent.Expired -> commands.trySend(Command.Stop)
        }
    }

    private suspend fun run(command: Command) {
        try {
            when (command) {
                is Command.Connect -> connect(command.consentFor, command.refreshCell)
                Command.Recell -> recell()
                // A runner held elsewhere is not the account's to turn off.
                Command.Leave -> {
                    libraryChoice.value = null
                    cells.forget()
                    if (!heldElsewhere()) runner.leave()
                }
                Command.Stop -> {
                    libraryChoice.value = null
                    if (!heldElsewhere()) runner.stop()
                }
                Command.SyncNow -> if (!logoutMarker.exists() && !heldElsewhere() && !runner.syncNow()) connect(null)
                is Command.SignOut -> {
                    if (command.replay && !logoutMarker.exists()) {
                        signOutPending.value = false
                        command.result.complete(Unit)
                        return
                    }
                    // No start can run between leaving and clearing the session.
                    try {
                        problem.value = null
                        libraryChoice.value = null
                        cells.forget()
                        if (!heldElsewhere()) runner.leave()
                    } catch (cancelled: CancellationException) {
                        command.result.cancel(cancelled)
                        throw cancelled
                    } catch (_: Exception) {
                        // Keep the session so the user can retry sign-out before any fresh seed.
                        problem.value = AccountProblem.SYNC_NOT_STOPPED
                        command.result.complete(Unit)
                        return
                    }
                    try {
                        identity.signOut()
                        restoreFailed.value = false
                        clearLogout()
                        command.result.complete(Unit)
                    } catch (failure: AccountException) {
                        problem.value = if (failure.problem == AccountProblem.STORAGE) AccountProblem.CLEAR_FAILED else failure.problem
                        command.result.complete(Unit)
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

    /** The account is known before cell discovery finishes. Never rely on a lagging UI snapshot. */
    internal fun downloadAccount(): String? {
        if (signingOut.value != null || signOutPending.value || libraryChoice.value != null) return null
        val subject = (identity.current() as? AccountState.SignedIn)?.account?.subject ?: return null
        if (runner.connection?.account == subject) {
            when ((runner.status.value as? SyncStatus.Failed)?.failure) {
                RemoteFailure.ACCOUNT_DELETING, RemoteFailure.SIGNED_OUT -> return null
                else -> Unit
            }
        }
        return subject
    }

    private suspend fun connect(consentFor: String?, refreshCell: Boolean = false) {
        val account = (identity.current() as? AccountState.SignedIn)?.account ?: return
        val subject = account.subject
        if (logoutMarker.exists() || heldElsewhere() || (consentFor != null && consentFor != subject)) return
        if (consentFor == null && runner.needsLibraryChoice(subject, clearExpired = true)) {
            libraryChoice.value = subject
            return
        }
        // After sign-in, or for a session saved before cells were kept. Offline, sync goes to
        // the default API meanwhile, and the cell is asked for again later (see recell).
        if (refreshCell || cells.stored(subject) == null) cells.refresh(sessions.atDefault(account))
        // A confirmation can race discovery. Wait for the write alone, never the leave
        // command (which needs our lock). A failed write lets this same start continue.
        signingOut.value?.markerReady?.await()
        if (signOutPending.value) return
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

    /**
     * Asks for the cell of a signed-in account that has none kept, and moves sync to it.
     * Runs when the app comes back and when a sync went through, so a session that started
     * offline finds its cell on the next cycle online.
     */
    private suspend fun recell() {
        val account = (identity.current() as? AccountState.SignedIn)?.account ?: return
        if (logoutMarker.exists() || heldElsewhere() || cells.stored(account.subject) != null) return
        if ((runner.status.value as? SyncStatus.Failed)?.failure in SyncRunner.HALTING) return
        if (libraryChoice.value != null || runner.needsLibraryChoice(account.subject)) return
        cells.refresh(sessions.atDefault(account)) ?: return
        // The running session still names the default API: start it again at the cell.
        if (runner.connection?.account == account.subject && libraryChoice.value == null) connect(null)
    }

    /** The app came to the foreground. */
    fun onForeground() {
        if (started.get()) commands.trySend(Command.Recell)
    }

    private var signInTimeout: Job? = null
    private val pendingSignIn = MutableStateFlow<String?>(null)
    val hostedSignIn: StateFlow<String?> get() = pendingSignIn

    fun signInAsync() {
        scope.launch { beginSignIn()?.let { pendingSignIn.value = it } }
    }

    fun claimSignIn(url: String): Boolean = pendingSignIn.compareAndSet(url, null)

    /** Begins a sign-in: the address to open in a Custom Tab, or null with [AccountSyncState.problem] set. */
    suspend fun beginSignIn(): String? = runner.ownership.withLock {
        if (!signingIn.compareAndSet(false, true)) return null
        problem.value = null
        signInCancelled.value = false
        // Supersede a queued replay only after the local session has gone.
        if (logoutMarker.exists() && identity.current() is AccountState.SignedIn) {
            signingIn.value = false
            problem.value = AccountProblem.SYNC_NOT_STOPPED
            return null
        }
        if (!clearLogout()) {
            signingIn.value = false
            return null
        }
        try {
            identity.startSignIn().also {
                signInTimeout = scope.launch {
                    delay(SIGN_IN_TIMEOUT_MS)
                    runner.ownership.withLock {
                        pendingSignIn.value = null
                        signingIn.value = false
                        problem.value = AccountProblem.INVALID_GRANT
                    }
                }
            }
        } catch (failure: AccountException) {
            signingIn.value = false
            problem.value = failure.problem
            null
        }
    }

    /** Finishes the sign-in with what the Custom Tab came back with. Sync starts on the event that follows. */
    suspend fun finishSignIn(result: BrowserResult): Unit = runner.ownership.withLock {
        // A redirect of an old or superseded trip leaves the current attempt open.
        var ended = true
        try {
            // Never let a delayed redirect undo an interrupted sign-out.
            if (!logoutMarker.exists()) ended = identity.completeSignIn(result)
        } catch (failure: AccountException) {
            // Closing the browser is the person's choice, not an error to show on the account page.
            if (failure.problem == AccountProblem.CANCELLED) {
                signInCancelled.value = true
            } else {
                problem.value = failure.problem
            }
        } finally {
            if (ended) {
                signInTimeout?.cancel()
                pendingSignIn.value = null
                signingIn.value = false
            }
        }
    }

    /** [finishSignIn] in the app's scope, so leaving the screen does not cut the token exchange short. */
    fun completeSignIn(result: BrowserResult): Job = scope.launch { finishSignIn(result) }

    /** Stop assigning downloads immediately, even if discovery still holds the runner lock. */
    fun signOutAsync(replay: Boolean = false): Job {
        val result = requestSignOut(replay)
        return scope.launch { result.join() }
    }

    @Synchronized
    private fun requestSignOut(replay: Boolean): CompletableDeferred<Unit> {
        signingOut.value?.let { return it.result }
        val request = Command.SignOut(replay)
        signingOut.value = request
        signOutPending.value = true
        problem.value = null
        request.result.invokeOnCompletion { signingOut.compareAndSet(request, null) }
        scope.launch {
            // Persist on the account's IO scope before waiting behind other commands.
            try {
                if (!replay) check(logoutMarker.createNewFile() || logoutMarker.isFile)
            } catch (_: Exception) {
                // Nothing was cleared. Keep the session and allow another attempt.
                signOutPending.value = logoutMarker.isFile
                problem.value = AccountProblem.CLEAR_FAILED
                request.result.complete(Unit)
                return@launch
            } finally {
                request.markerReady.complete(Unit)
            }
            commands.send(request)
        }
        return request.result
    }

    private fun clearLogout(): Boolean {
        if (!logoutMarker.delete() && logoutMarker.exists()) {
            problem.value = AccountProblem.STORAGE
            return false
        }
        signOutPending.value = false
        return true
    }

    suspend fun signOut(replay: Boolean = false) = requestSignOut(replay).await()

    /** Syncs now, also after a failure that halted the syncs; starts sync again when it is off. */
    fun syncNow() {
        // An unfinished sign-out keeps sync off; keep its error until sign-out is retried.
        if (problem.value == AccountProblem.SYNC_NOT_STOPPED || logoutMarker.exists()) return
        problem.value = null
        commands.trySend(Command.SyncNow)
    }

    /** The person's answer to [AccountSyncState.libraryChoice]: this library goes to the signed-in account. */
    fun takeLibrary(subject: String) {
        if (libraryChoice.value == subject) commands.trySend(Command.Connect(subject))
    }

    fun dismissProblem() {
        signInCancelled.value = false
        if (problem.value == AccountProblem.SYNC_NOT_STOPPED) return
        problem.value = null
    }
}
