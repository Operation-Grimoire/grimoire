package io.grimoire.app.ui.screen.browse

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.sync.BookFileView
import io.grimoire.app.data.sync.BookLockerSync
import io.grimoire.app.data.sync.BookFileProblem
import io.grimoire.app.data.sync.BookTransfer
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.api.source.sourceIdFor
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.reading.sync.SyncIds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** One identity for every action, even when there is no longer an installed source. */
@HiltViewModel
class BookLockerViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val books: BookLockerSync,
    private val runner: SyncRunner,
    hidden: HiddenCategoriesAuthManager,
) : ViewModel() {
    private val novelUrl: String = checkNotNull(savedStateHandle["url"])
    private val pkg: String = checkNotNull(savedStateHandle["pkg"])
    private val sourceId = if (pkg == LOCAL_PKG) LOCAL_SOURCE_ID else
        savedStateHandle.get<Long>("sourceId")?.takeIf { it > 0L } ?: sourceIdFor(pkg)
    private val key = if (sourceId == LOCAL_SOURCE_ID) novelUrl else SyncIds.novelId(sourceId, novelUrl)

    @OptIn(ExperimentalCoroutinesApi::class)
    val view: StateFlow<BookFileView?> = combine(books.version, runner.status, hidden.isUnlocked) { _, status, _ -> status }
        .mapLatest { status -> books.view(novelUrl, sourceId)?.withSyncStatus(status) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun download() {
        viewModelScope.launch { books.download(key) }
    }

    suspend fun fetchToRead(): Boolean = books.download(key)

    fun removeFromCloud(displayed: BookFileView) {
        viewModelScope.launch { books.removeFromCloud(novelUrl, sourceId, displayed) }
    }

    fun uploadAgain() {
        val displayed = view.value ?: return
        viewModelScope.launch {
            books.uploadAgain(novelUrl, sourceId, displayed)
            // Asked for by hand: no wait after a failure or a full account holds it back.
            runner.syncNow()
        }
    }
}

/** An account-wide refusal can stop a sync before the locker gets an answer for this book. */
internal fun BookFileView.withSyncStatus(status: SyncStatus): BookFileView {
    if (!uploadPending || transfer != null) return this
    val pause = (status as? SyncStatus.Failed)?.pause
    if (pause != null) {
        return copy(transfer = BookTransfer.Failed(BookFileProblem.paused(pause), upload = true), canUpload = false)
    }
    if (!source) return this
    val failure = when (status) {
        SyncStatus.Syncing -> return copy(transfer = BookTransfer.Uploading)
        is SyncStatus.Offline -> BookFileProblem.FAILED
        is SyncStatus.Failed -> when {
            status.quotaCode == "book_storage" -> BookFileProblem.STORAGE_FULL
            status.failure == RemoteFailure.ACCOUNT_UNAVAILABLE || status.failure == RemoteFailure.QUOTA_EXCEEDED ->
                BookFileProblem.UNAVAILABLE
            else -> BookFileProblem.FAILED
        }
        else -> return this
    }
    return copy(transfer = BookTransfer.Failed(failure, upload = true))
}
