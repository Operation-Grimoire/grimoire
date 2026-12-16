package io.grimoire.app.ui.screen.settings.account

import androidx.lifecycle.ViewModel
import com.operationleyline.cardea.android.BrowserResult
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.auth.account.AccountSyncState
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/** What the account screen offers, for the state it is in. */
internal enum class AccountScreenMode {
    /** The saved session is still being read. */
    LOADING,

    /** Nobody signed in: offer sign-in. */
    SIGNED_OUT,

    /** The session ended on its own: offer sign-in again. */
    EXPIRED,

    /** Signed in: the account, its sync, "Sync now" and sign-out. */
    SIGNED_IN,
}

internal fun AccountSyncState.mode(): AccountScreenMode = when (account) {
    AccountState.Loading -> AccountScreenMode.LOADING
    AccountState.SignedOut -> AccountScreenMode.SIGNED_OUT
    AccountState.Expired -> AccountScreenMode.EXPIRED
    is AccountState.SignedIn -> AccountScreenMode.SIGNED_IN
}

/**
 * The account screen and the settings row that leads to it. Sign-in and sign-out finish
 * in [AccountSync]'s own scope, so leaving the screen part way cuts neither short.
 */
@HiltViewModel
class AccountSettingsViewModel @Inject constructor(private val sync: AccountSync) : ViewModel() {
    val state: StateFlow<AccountSyncState> = sync.state

    /** The address to open for sign-in, or null with the problem in [state]. */
    suspend fun beginSignIn(): String? = sync.beginSignIn()

    fun finishSignIn(result: BrowserResult) {
        sync.completeSignIn(result)
    }

    /** Signs out and returns the hosted sign-out address to open, or null. */
    suspend fun signOut(): String? = sync.signOutAsync().await()

    fun syncNow() = sync.syncNow()

    fun takeLibrary() = sync.takeLibrary()

    fun dismissProblem() = sync.dismissProblem()
}
