package io.grimoire.app.auth.account

import com.operationleyline.cardea.android.BrowserResult
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.CopyOnWriteArrayList

/** An [AccountIdentity] the test steers: who is signed in, the token, and what each call does. */
internal class FakeIdentity(initial: AccountState = AccountState.SignedOut) : AccountIdentity {
    override val state = MutableStateFlow<AccountState>(AccountState.Loading)
    private var saved: AccountState = initial
    private val listeners = CopyOnWriteArrayList<(AccountEvent) -> Unit>()

    /** What each call did, in order. */
    val calls = CopyOnWriteArrayList<String>()

    var token: String? = "token-1"
    var tokenFailure: Exception? = null
    var signInFailure: AccountProblem? = null
    var signOutFailure: AccountProblem? = null

    /** Runs as sign-out begins, before the session goes. */
    var beforeSignOut: (() -> Unit)? = null

    /** Who the next sign-in signs in. */
    var next: AccountInfo? = null

    override fun addListener(listener: (AccountEvent) -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }

    override suspend fun restore(): AccountState {
        calls += "restore"
        if (state.value == AccountState.Loading) state.value = saved
        return state.value
    }

    override suspend fun idToken(): String? {
        calls += "idToken"
        tokenFailure?.let { throw it }
        return token.takeIf { state.value is AccountState.SignedIn }
    }

    override suspend fun startSignIn(): String {
        calls += "startSignIn"
        signInFailure?.let { throw AccountException(it) }
        return "https://auth.example/oauth2/authorize"
    }

    override suspend fun completeSignIn(result: BrowserResult) {
        calls += "completeSignIn"
        when (result) {
            BrowserResult.Cancelled -> throw AccountException(AccountProblem.CANCELLED)
            BrowserResult.NoBrowser -> throw AccountException(AccountProblem.NO_BROWSER)
            is BrowserResult.Redirect -> {
                signInFailure?.let { throw AccountException(it) }
                signIn(checkNotNull(next))
            }
        }
    }

    override suspend fun signOut(): String? {
        calls += "signOut"
        beforeSignOut?.invoke()
        val previous = (state.value as? AccountState.SignedIn)?.account
        state.value = AccountState.SignedOut
        if (previous != null) emit(AccountEvent.SignedOut(previous))
        signOutFailure?.let { throw AccountException(it) }
        return "https://auth.example/logout"
    }

    /** A sign-in that finished, as Cardea reports it. */
    fun signIn(account: AccountInfo) {
        val previous = (state.value as? AccountState.SignedIn)?.account
        state.value = AccountState.SignedIn(account)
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
        val previous = (state.value as AccountState.SignedIn).account
        state.value = AccountState.Expired
        emit(AccountEvent.Expired(previous))
    }

    private fun emit(event: AccountEvent) = listeners.forEach { it(event) }
}
