package io.grimoire.app.auth.account

import com.operationleyline.cardea.android.BrowserResult
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.CopyOnWriteArrayList

/**
 * An [AccountIdentity] the test steers: who is signed in, the token, and what each call does.
 * With [lagging], [state] stays behind [current] until [catchUp], as a collected copy can.
 */
internal class FakeIdentity(initial: AccountState = AccountState.SignedOut, var lagging: Boolean = false) : AccountIdentity {
    override val state = MutableStateFlow<AccountState>(AccountState.Loading)
    private var saved: AccountState = initial

    @Volatile private var truth: AccountState = AccountState.Loading

    override fun current(): AccountState = truth

    private fun set(next: AccountState) {
        truth = next
        if (!lagging) state.value = next
    }

    fun catchUp() {
        state.value = truth
    }

    var restoreFailure: AccountProblem? = null
    private val listeners = CopyOnWriteArrayList<(AccountEvent) -> Unit>()

    /** What each call did, in order. */
    val calls = CopyOnWriteArrayList<String>()

    var token: String? = "token-1"
    var tokenFailure: Exception? = null
    var signInFailure: AccountProblem? = null
    var signOutFailure: AccountProblem? = null

    /** Fails sign-out before the session goes, as a saved session that cannot be cleared. */
    var clearFailure: AccountProblem? = null

    /** The next redirects belong to another trip, so the pending attempt goes on. */
    var ignoreRedirects = false

    /** Runs as sign-out begins, before the session goes. */
    var beforeSignOut: (suspend () -> Unit)? = null

    /** Who the next sign-in signs in. */
    var next: AccountInfo? = null

    override fun addListener(listener: (AccountEvent) -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }

    override suspend fun restore(): AccountState {
        calls += "restore"
        restoreFailure?.let { throw AccountException(it) }
        if (truth == AccountState.Loading) set(saved)
        return truth
    }

    override suspend fun idToken(subject: String, refused: String?): String? {
        calls += if (refused != null) "idToken(refused=$refused)" else "idToken"
        tokenFailure?.let { throw it }
        return token.takeIf { (truth as? AccountState.SignedIn)?.account?.subject == subject }
    }

    override suspend fun startSignIn(): String {
        calls += "startSignIn"
        signInFailure?.let { throw AccountException(it) }
        return "https://cloud.grimoireapp.org/connect"
    }

    override suspend fun completeSignIn(result: BrowserResult): Boolean {
        calls += "completeSignIn"
        when (result) {
            BrowserResult.Cancelled -> throw AccountException(AccountProblem.CANCELLED)
            BrowserResult.NoBrowser -> throw AccountException(AccountProblem.NO_BROWSER)
            is BrowserResult.Redirect -> {
                if (ignoreRedirects) return false
                signInFailure?.let { throw AccountException(it) }
                signIn(checkNotNull(next))
            }
        }
        return true
    }

    override suspend fun signOut() {
        calls += "signOut"
        beforeSignOut?.invoke()
        clearFailure?.let { throw AccountException(it) }
        val previous = (truth as? AccountState.SignedIn)?.account
        set(AccountState.SignedOut)
        if (previous != null) emit(AccountEvent.SignedOut(previous))
        signOutFailure?.let { throw AccountException(it) }
    }

    /** A sign-in that finished, as Cardea reports it. */
    fun signIn(account: AccountInfo) {
        val previous = (truth as? AccountState.SignedIn)?.account
        set(AccountState.SignedIn(account))
        emit(
            when {
                previous == null -> AccountEvent.SignedIn(account)
                previous.subject != account.subject -> AccountEvent.AccountChanged(account, previous)
                else -> return
            },
        )
    }

    /** The refresh token stopped working. */
    fun expire() {
        val previous = (truth as AccountState.SignedIn).account
        set(AccountState.Expired)
        emit(AccountEvent.Expired(previous))
    }

    private fun emit(event: AccountEvent) = listeners.forEach { it(event) }
}
