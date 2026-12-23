package io.grimoire.app.ui.screen.browse

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.sync.BookFileView
import io.grimoire.app.data.sync.BookLockerSync
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.reading.sync.LocalBooks
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The Book Locker on Novel Detail: whether an imported book's file is here, in the
 * cloud or on its way, and the download, upload and remove actions. Null for a novel
 * that is not an imported book keyed by its file.
 */
@HiltViewModel
class BookLockerViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val books: BookLockerSync,
    private val account: AccountSync,
    runner: SyncRunner,
) : ViewModel() {
    private val novelUrl: String = savedStateHandle["url"] ?: ""
    private val keyed = savedStateHandle.get<String>("pkg") == LOCAL_PKG && LocalBooks.parse(novelUrl) != null

    @OptIn(ExperimentalCoroutinesApi::class)
    val view: StateFlow<BookFileView?> =
        (if (!keyed) flowOf(null) else combine(books.version, runner.status) { version, _ -> version }.mapLatest { books.view(novelUrl) })
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun download() {
        viewModelScope.launch { books.download(novelUrl) }
    }

    fun removeFromCloud() {
        viewModelScope.launch { books.removeFromCloud(novelUrl) }
    }

    fun uploadAgain() {
        viewModelScope.launch { books.uploadAgain(novelUrl) }
    }

    fun signIn() = account.signInAsync()
}
