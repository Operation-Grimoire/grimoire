package io.grimoire.app.ui.screen.search

import android.content.Context
import android.os.Build
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.ui.screen.extensions.extensionSubject
import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.preferences.LibraryPreferences
import io.grimoire.app.data.sync.BookLockerSync
import io.grimoire.app.ui.screen.settings.account.hasBookLocker
import io.grimoire.app.ui.screen.settings.account.showSaveSourceBooks
import io.grimoire.app.auth.github.GitHubAuthRepository
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.ui.settings.SettingEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
internal class SettingsSearchViewModel @Inject constructor(
    private val saved: SavedStateHandle,
    accountSync: AccountSync,
    gitHub: GitHubAuthRepository,
    hiddenCategories: HiddenCategoriesAuthManager,
    bookLocker: BookLockerSync,
    library: LibraryPreferences,
) : ViewModel() {
    /** Kept while the user looks at a result, and when the system ends the app. */
    val query: StateFlow<String> = saved.getStateFlow(QUERY, "")

    private val index = MutableStateFlow<List<SearchableSetting>?>(null)

    private val extensionAccount = MutableStateFlow<String?>(null)

    fun setExtensionAccount(subject: String?) {
        extensionAccount.value = subject
    }

    private val met = combine(
        accountSync.state, hiddenCategories.hasPin, hiddenCategories.isUnlocked, extensionAccount,
        combine(showSaveSourceBooks(accountSync.state, bookLocker, library.autoUploadSourceBooks.changes()), bookLocker.accountStorage, ::Pair),
    ) { sync, hasPin, unlocked, account, (sourceBooks, locker) ->
        val signedIn = sync.account as? AccountState.SignedIn
        metNeeds(
            dynamicColor = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
            gitHub = gitHub.isClientConfigured(),
            signedIn = signedIn != null,
            extensionSyncAvailable = extensionSearchAvailable(account, sync),
            sourceBooks = sourceBooks,
            lockerBooks = hasBookLocker(sync, locker),
            hasPin = hasPin,
            unlocked = unlocked,
        )
    }

    /** Null while there is nothing to look for. */
    @OptIn(FlowPreview::class)
    val results: StateFlow<List<SettingEntry>?> =
        combine(index.filterNotNull(), query.debounce { if (it.isBlank()) 0L else 120L }, met, ::searchSettings)
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    fun search(text: String) {
        saved[QUERY] = text
    }

    /** Reads the names of the settings in the language [context] shows now. */
    suspend fun readNames(context: Context) {
        index.value = withContext(Dispatchers.Default) { settingsIndex(context) }
    }

    private companion object {
        const val QUERY = "query"
    }
}

internal fun extensionSearchAvailable(account: String?, sync: AccountSyncState): Boolean =
    account != null && account == sync.extensionSubject()
