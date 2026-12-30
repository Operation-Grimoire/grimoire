package io.grimoire.app.ui.screen.history

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.data.local.dao.BrowsingHistoryDao
import io.grimoire.app.data.reading.AndroidOpenedHistory
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.domain.auth.whileShelvesVisible
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.ZoneId
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class HistoryViewModel internal constructor(
    private val openedHistory: AndroidOpenedHistory,
    private val browsingHistoryDao: BrowsingHistoryDao,
    authManager: HiddenCategoriesAuthManager,
    grouping: CoroutineDispatcher,
) : ViewModel() {

    /** Rows are made away from the main thread: a history can have many thousands of entries. */
    @Inject constructor(
        openedHistory: AndroidOpenedHistory,
        browsingHistoryDao: BrowsingHistoryDao,
        authManager: HiddenCategoriesAuthManager,
    ) : this(openedHistory, browsingHistoryDao, authManager, Dispatchers.Default)

    private val excludeHidden = authManager.isUnlocked.map { !it }.distinctUntilChanged()

    // Dropped when the page closes, as behind the reader: entries from before hidden categories
    // were locked must not come back.
    private val whileOpen = whileShelvesVisible(
        authManager.isUnlocked, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0),
    )

    // Both are null until loaded, so the screen doesn't call them empty too early.
    internal val reading: StateFlow<ReadingList?> = excludeHidden
        .flatMapLatest { openedHistory.entries(it).distinctUntilChanged().conflate() }
        .map { readingByDay(it, ZoneId.systemDefault()) }
        .flowOn(grouping)
        .stateIn(viewModelScope, whileOpen, null)

    internal val browsing: StateFlow<BrowsingList?> = excludeHidden
        .flatMapLatest { browsingHistoryDao.getAll(it).distinctUntilChanged().conflate() }
        .map { browsingByDay(it, ZoneId.systemDefault()) }
        .flowOn(grouping)
        .stateIn(viewModelScope, whileOpen, null)

    fun deleteReading(ids: Set<Long>) { openedHistory.delete(ids) }

    /** Also erases what is left out while hidden categories are locked, and so does [clearBrowsing]. */
    fun clearReading() { openedHistory.clear() }

    fun deleteBrowsing(ids: Set<Long>) = viewModelScope.launch {
        ids.chunked(999).forEach { browsingHistoryDao.deleteByIds(it) }
    }

    fun clearBrowsing() = viewModelScope.launch { browsingHistoryDao.clearAll() }
}
