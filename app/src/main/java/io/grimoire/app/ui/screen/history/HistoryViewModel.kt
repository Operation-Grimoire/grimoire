package io.grimoire.app.ui.screen.history

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.data.local.dao.BrowsingHistoryDao
import io.grimoire.app.data.local.entity.BrowsingHistoryEntity
import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import io.grimoire.app.data.reading.AndroidOpenedHistory
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class HistoryViewModel @Inject constructor(
    private val openedHistory: AndroidOpenedHistory,
    private val browsingHistoryDao: BrowsingHistoryDao,
    authManager: HiddenCategoriesAuthManager,
) : ViewModel() {

    private val excludeHidden = authManager.isUnlocked.map { !it }.distinctUntilChanged()

    // Dropped when the page closes, as behind the reader: entries from before hidden categories
    // were locked must not come back.
    private val whileOpen = SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0)

    // Both are null until loaded, so the screen doesn't call them empty too early.
    val readingEntries: StateFlow<List<ReadingHistoryEntity>?> = excludeHidden
        .flatMapLatest(openedHistory::entries)
        .stateIn<List<ReadingHistoryEntity>?>(viewModelScope, whileOpen, null)

    val browsingEntries: StateFlow<List<BrowsingHistoryEntity>?> = excludeHidden
        .flatMapLatest(browsingHistoryDao::getAll)
        .stateIn<List<BrowsingHistoryEntity>?>(viewModelScope, whileOpen, null)

    fun deleteReading(ids: Set<Long>) { openedHistory.delete(ids) }

    /** Also erases what is left out while hidden categories are locked, and so does [clearBrowsing]. */
    fun clearReading() { openedHistory.clear() }

    fun deleteBrowsing(ids: Set<Long>) = viewModelScope.launch {
        if (ids.isNotEmpty()) browsingHistoryDao.deleteByIds(ids.toList())
    }

    fun clearBrowsing() = viewModelScope.launch { browsingHistoryDao.clearAll() }
}
