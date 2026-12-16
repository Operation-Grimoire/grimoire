package io.grimoire.app.auth.account

import com.operationleyline.cardea.CardeaClient
import com.operationleyline.cardea.CardeaErrorCode
import com.operationleyline.cardea.CardeaException
import com.operationleyline.cardea.android.BrowserResult
import com.operationleyline.cardea.android.completeSignIn
import com.operationleyline.cardea.session.Session
import com.operationleyline.cardea.session.SessionEvent
import com.operationleyline.cardea.session.SessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * [AccountIdentity] on Cardea: sign-in on the pool's hosted pages in a Custom Tab,
 * the session in the Android Keystore (`KeystoreSessionStore`). Nothing here logs:
 * Cardea's exceptions and `toString`s carry no token, code or address, and neither
 * do this class's.
 */
class CardeaAccountIdentity(private val client: CardeaClient, scope: CoroutineScope) : AccountIdentity {
    // Keep the subject check and token read atomic with respect to session changes.
    private val sessionLock = Mutex()

    override val state: StateFlow<AccountState> =
        client.state.map(::stateOf).stateIn(scope, SharingStarted.Eagerly, stateOf(client.state.value))

    override fun current(): AccountState = stateOf(client.state.value)

    override fun addListener(listener: (AccountEvent) -> Unit): AutoCloseable =
        client.addListener { event -> listener(eventOf(event)) }

    override suspend fun restore(): AccountState = sessionLock.withLock { stateOf(accountCall { client.restore() }) }

    override suspend fun idToken(subject: String): String? = try {
        sessionLock.withLock {
            if ((current() as? AccountState.SignedIn)?.account?.subject == subject) client.idToken() else null
        }
    } catch (failure: CardeaException) {
        // A refused refresh token is no failure here: Cardea ends the session (Expired) and answers null.
        if (failure.errorCode == CardeaErrorCode.RefreshFailed) throw AccountRefreshException()
        throw failure
    }

    override suspend fun startSignIn(): String = accountCall { client.startSignIn().url }

    override suspend fun completeSignIn(result: BrowserResult) {
        sessionLock.withLock { accountCall { client.completeSignIn(result) } }
    }

    override suspend fun signOut(): String? = sessionLock.withLock { accountCall { client.signOut() } }

    companion object {
        internal fun stateOf(state: SessionState): AccountState = when (state) {
            SessionState.Loading -> AccountState.Loading
            SessionState.SignedOut -> AccountState.SignedOut
            SessionState.Expired -> AccountState.Expired
            is SessionState.SignedIn -> AccountState.SignedIn(infoOf(state.session))
        }

        internal fun eventOf(event: SessionEvent): AccountEvent = when (event) {
            is SessionEvent.SignedIn -> AccountEvent.SignedIn(infoOf(event.session))
            is SessionEvent.AccountChanged -> AccountEvent.AccountChanged(infoOf(event.session), infoOf(event.previous))
            is SessionEvent.SignedOut -> AccountEvent.SignedOut(infoOf(event.previous))
            is SessionEvent.Expired -> AccountEvent.Expired(infoOf(event.previous))
        }

        internal fun infoOf(session: Session) = AccountInfo(
            subject = session.subject,
            email = session.email?.takeIf { it.isNotBlank() },
            displayName = (session.claims["name"] as? String)?.takeIf { it.isNotBlank() },
        )

        internal fun problemOf(code: CardeaErrorCode): AccountProblem = when (code) {
            CardeaErrorCode.SignInCancelled -> AccountProblem.CANCELLED
            CardeaErrorCode.BrowserUnavailable -> AccountProblem.NO_BROWSER
            CardeaErrorCode.StorageUnavailable -> AccountProblem.STORAGE
            else -> AccountProblem.SIGN_IN_FAILED
        }

        private inline fun <T> accountCall(block: () -> T): T = try {
            block()
        } catch (failure: CardeaException) {
            throw AccountException(problemOf(failure.errorCode))
        }
    }
}
