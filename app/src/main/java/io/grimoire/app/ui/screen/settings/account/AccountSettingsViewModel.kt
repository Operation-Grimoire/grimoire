package io.grimoire.app.ui.screen.settings.account

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.preferences.LibraryPreferences
import io.grimoire.app.data.sync.AccountBookLocker
import io.grimoire.app.data.sync.BookLockerSync
import io.grimoire.app.data.sync.BookLockerUsage
import io.grimoire.app.data.sync.LockerDownloads
import io.grimoire.app.data.sync.NetworkState
import io.grimoire.app.data.sync.SyncNetwork
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.app.ui.screen.extensions.ExtensionOfferAccess
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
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
    if ((state.sync as? SyncStatus.Failed)?.pause != null) return null
    val current = locker?.takeIf { it.account == signedIn.account.subject } ?: return null
    if (!current.enabled) return null
    val usage = current.usage ?: return null
    if (usage.usedBytes < 0 || usage.limitBytes <= 0) return null
    return usage
}

/** "Save books from sources automatically" is shown when the service takes such files, and always while it is on. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun showSaveSourceBooks(
    state: Flow<AccountSyncState>, locker: BookLockerSync, autoUpload: Flow<Boolean>,
): Flow<Boolean> = combine(
    state.map { (it.account as? AccountState.SignedIn)?.account?.subject }.distinctUntilChanged(), locker.version, autoUpload,
) { account, _, on -> account to on }
    .mapLatest { (account, on) -> account != null && (on || locker.takesSourceBooks(account)) }

/** Whether the signed-in account has a Book Locker. Until the service says that it has none, it has. */
internal fun hasBookLocker(state: AccountSyncState, locker: AccountBookLocker?): Boolean {
    val subject = (state.account as? AccountState.SignedIn)?.account?.subject ?: return false
    return locker == null || locker.account != subject || locker.enabled || locker.paused
}

/** Turning it off needs nothing. Turning it on needs a Book Locker and a library that syncs. */
internal fun canSwitchSaveSourceBooks(on: Boolean, usage: BookLockerUsage?, state: AccountSyncState): Boolean =
    on || usage != null && !state.libraryChoice

/**
 * The account screen and the settings row that leads to it. Sign-in and sign-out finish
 * in [AccountSync]'s own scope, so leaving the screen part way cuts neither short.
 */
@HiltViewModel
class AccountSettingsViewModel @Inject constructor(
    private val sync: AccountSync,
    private val bookLocker: BookLockerSync,
    private val syncNetwork: SyncNetwork,
    private val library: LibraryPreferences,
    offers: ExtensionOfferAccess,
    downloads: dagger.Lazy<LockerDownloads>,
) : ViewModel() {
    internal val offerAccess = offers.state
    val state: StateFlow<AccountSyncState> = sync.state

    val autoUploadSourceBooks = library.autoUploadSourceBooks.changes()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val showSaveSourceBooks: StateFlow<Boolean> =
        showSaveSourceBooks(sync.state, bookLocker, library.autoUploadSourceBooks.changes())
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun setAutoUpload(value: Boolean) {
        viewModelScope.launch { library.autoUploadSourceBooks.set(value) }
    }

    /** "Download Book Locker books automatically". Null where there is no Book Locker to download from. */
    val autoDownload: StateFlow<Boolean?> =
        combine(sync.state, bookLocker.accountStorage, library.autoDownloadLockerBooks.changes()) { state, locker, on ->
            on.takeIf { hasBookLocker(state, locker) }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Automatic downloads stopped, because this device is almost full. */
    val isAlmostFull: StateFlow<Boolean> = flow { emitAll(downloads.get().isAlmostFull) }
        // What an open lock showed does not come back with the page.
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000, replayExpirationMillis = 0), false)

    fun setAutoDownload(value: Boolean) {
        viewModelScope.launch { library.autoDownloadLockerBooks.set(value) }
    }

    val bookLockerUsage: StateFlow<BookLockerUsage?> = combine(
        sync.state,
        bookLocker.accountStorage,
        ::bookLockerStorageLine,
    ).stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private var refreshedSubject: String? = null
    private var storageWatchJob: Job? = null

    /**
     * Called when [AccountSettingsScreen] enters composition. Starts watching online/account
     * state once per ViewModel instance so opening Settings alone fetches nothing, opening
     * Account & sync fetches once (and again on offline->online reconnect), and rotation does
     * not re-fetch.
     */
    fun onAccountScreenEntered() {
        if (storageWatchJob != null) return
        storageWatchJob = viewModelScope.launch {
            combine(
                sync.state
                    .map {
                        val paused = (it.sync as? SyncStatus.Failed)?.pause != null
                        val subject = (it.account as? AccountState.SignedIn)?.account?.subject
                        subject.takeUnless { paused } to (it.sync != SyncStatus.Off && it.sync != SyncStatus.Syncing)
                    }
                    .distinctUntilChanged(),
                syncNetwork.snapshot
                    .map { it.state == NetworkState.USABLE }
                    .distinctUntilChanged(),
            ) { (subject, connected), online ->
                Triple(subject, connected, online)
            }.collect { (subject, connected, online) ->
                if (subject == null) {
                    refreshedSubject = null
                    return@collect
                }
                if (connected && online && refreshedSubject != subject) {
                    if (bookLocker.refreshStatus()) {
                        refreshedSubject = subject
                    }
                }
            }
        }
    }

    fun signIn() {
        sync.signInAsync()
    }

    fun signOut() {
        sync.signOutAsync()
    }

    fun syncNow() {
        val paused = (state.value.sync as? SyncStatus.Failed)?.pause != null
        sync.syncNow()
        if (!paused && syncNetwork.current == NetworkState.USABLE && bookLockerUsage.value == null) {
            refreshBookLocker()
        }
    }

    fun refreshBookLocker() {
        viewModelScope.launch {
            val subject = (sync.state.value.account as? AccountState.SignedIn)?.account?.subject
            if (bookLocker.refreshStatus() && subject != null) {
                refreshedSubject = subject
            }
        }
    }

    fun retryRestore() = sync.retryRestore()

    /** Signs out of the session that could not be read, so a fresh sign-in can begin. */
    fun forgetSavedSignIn() {
        sync.signOutAsync()
    }

    fun takeLibrary(subject: String) = sync.takeLibrary(subject)

    fun dismissProblem() = sync.dismissProblem()
}
