package io.grimoire.app.auth.account

import com.operationleyline.cardea.android.BrowserResult
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException

/** Who is signed in, as the app shows it. Never carries a token. */
data class AccountInfo(
    /** The token's `sub`: the account's id at the sync service. */
    val subject: String,
    val email: String?,
    val displayName: String?,
) {
    override fun toString() = "AccountInfo(subject=$subject)"
}

sealed interface AccountState {
    /** The saved session has not been read yet. */
    data object Loading : AccountState

    data object SignedOut : AccountState

    /** The session ended on its own (its refresh token stopped working): sign in again. */
    data object Expired : AccountState

    data class SignedIn(val account: AccountInfo) : AccountState
}

/**
 * A change of who is signed in. A token refresh is not one, and neither is reading
 * the saved session when the app starts.
 */
sealed interface AccountEvent {
    data class SignedIn(val account: AccountInfo) : AccountEvent
    data class AccountChanged(val account: AccountInfo, val previous: AccountInfo) : AccountEvent
    data class SignedOut(val previous: AccountInfo) : AccountEvent
    data class Expired(val previous: AccountInfo) : AccountEvent
}

/** Why a sign-in or sign-out did not finish, as the screen tells it. */
enum class AccountProblem {
    /** The person closed the browser. Not shown as an error. */
    CANCELLED,

    /** No browser on the device could open the sign-in page. */
    NO_BROWSER,

    /** The sign-in pages or the token exchange failed, or the answer did not check out. */
    SIGN_IN_FAILED,

    /** The session could not be read or saved on this device. */
    STORAGE,
    RESTORE_FAILED,
    CLEAR_FAILED,
    INVALID_REQUEST, INVALID_GRANT, ACCESS_DENIED, RATE_LIMITED, UNAVAILABLE, NETWORK,

    /** Signed in, but sync could not be turned on. */
    SYNC_NOT_STARTED,

    /** Sync could not be turned off (a sign-out, an account change or an expiry). */
    SYNC_NOT_STOPPED,
}

/** A sign-in or sign-out failure, as [AccountProblem]. */
class AccountException(val problem: AccountProblem, cause: Throwable? = null) : Exception(problem.name, cause)

/**
 * The token provider could not refresh the session right now (an outage, no
 * network). The session is kept. An [IOException], so the sync service client
 * reads it as `UNAVAILABLE` and the runner backs off and tries again.
 */
class AccountRefreshException : IOException("The sign-in could not be refreshed now")

/**
 * The sign-in the app uses: browser sign-in and the saved session. [CardeaAccountIdentity]
 * is the one on a device; tests give a stand-in.
 */
interface AccountIdentity {
    /** For screens: it may follow a change a moment late. Decisions read [current]. */
    val state: StateFlow<AccountState>

    /**
     * Who is signed in right now, read from the sign-in itself, never behind an
     * [AccountEvent] that has been delivered.
     */
    fun current(): AccountState

    /** Hears every [AccountEvent], in order, until the result is closed. */
    fun addListener(listener: (AccountEvent) -> Unit): AutoCloseable

    /** Reads the saved session, without a network request. */
    suspend fun restore(): AccountState

    /**
     * The current ID token, refreshed first when it is about to expire or is [refused]
     * (the service just turned it away); null when the session does not belong to
     * [subject]. Throws [AccountRefreshException] when a refresh failed for a reason
     * that may pass.
     */
    suspend fun idToken(subject: String, refused: String? = null): String?

    /** Begins a sign-in and returns the address to open in a Custom Tab. Throws [AccountException]. */
    suspend fun startSignIn(): String

    /**
     * Finishes a sign-in with what the browser trip came to. False when the result was
     * not for the pending attempt (an old or foreign redirect) and the attempt goes on.
     * Throws [AccountException].
     */
    suspend fun completeSignIn(result: BrowserResult): Boolean

    /**
     * Clears credentials locally and attempts to revoke this device’s refresh token.
     */
    suspend fun signOut()
}
