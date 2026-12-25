package io.grimoire.app.ui.screen.settings.account

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.sync.AccountBookLocker
import io.grimoire.app.data.sync.BookLockerSync
import io.grimoire.app.data.sync.BookLockerUsage
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** What the account screen offers, for the state it is in. */
internal enum class AccountScreenMode {
    /** The saved session is still being read. */
    LOADING,

    /** The saved session could not be read: offer to read it again or to forget it. */
    RESTORE_FAILED,

    /** Nobody signed in: offer sign-in. */
    SIGNED_OUT,

    /** The session ended on its own: offer sign-in again. */
    EXPIRED,

    /** Signed in: the account, its sync, "Sync now" and sign-out. */
    SIGNED_IN,
}

internal fun AccountSyncState.mode(): AccountScreenMode = when (account) {
    AccountState.Loading -> if (restoreFailed) AccountScreenMode.RESTORE_FAILED else AccountScreenMode.LOADING
    AccountState.SignedOut -> AccountScreenMode.SIGNED_OUT
    AccountState.Expired -> AccountScreenMode.EXPIRED
    is AccountState.SignedIn -> AccountScreenMode.SIGNED_IN
}

/**
 * Book Locker storage usage to show on the account page, or null when hidden (signed out,
 * another account's cached figure, Book Locker disabled, or unknown while offline).
 */
internal fun bookLockerStorageLine(
    state: AccountSyncState,
    locker: AccountBookLocker?,
): BookLockerUsage? {
    val signedIn = state.account as? AccountState.SignedIn ?: return null
    val current = locker?.takeIf { it.account == signedIn.account.subject } ?: return null
    if (!current.enabled) return null
    val usage = current.usage ?: return null
    if (usage.usedBytes < 0 || usage.limitBytes <= 0) return null
    return usage
}

/**
 * The account screen and the settings row that leads to it. Sign-in and sign-out finish
 * in [AccountSync]'s own scope, so leaving the screen part way cuts neither short.
 */
@HiltViewModel
class AccountSettingsViewModel @Inject constructor(
    private val sync: AccountSync,
    private val bookLocker: BookLockerSync,
) : ViewModel() {
    val state: StateFlow<AccountSyncState> = sync.state

    val bookLockerUsage: StateFlow<BookLockerUsage?> = combine(
        sync.state,
        bookLocker.accountStorage,
        ::bookLockerStorageLine,
    ).stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun signIn() {
        sync.signInAsync()
    }

    fun signOut() {
        sync.signOutAsync()
    }

    fun syncNow() = sync.syncNow()

    fun refreshBookLocker() {
        viewModelScope.launch { bookLocker.refreshStatus() }
    }

    fun retryRestore() = sync.retryRestore()

    /** Signs out of the session that could not be read, so a fresh sign-in can begin. */
    fun forgetSavedSignIn() {
        sync.signOutAsync()
    }

    fun takeLibrary(subject: String) = sync.takeLibrary(subject)

    fun dismissProblem() = sync.dismissProblem()
}
