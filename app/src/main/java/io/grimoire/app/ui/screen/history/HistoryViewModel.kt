package io.grimoire.app.ui.screen.history

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.data.local.dao.BrowsingHistoryDao
import io.grimoire.app.data.local.entity.BrowsingHistoryEntity
import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import io.grimoire.app.data.reading.AndroidOpenedHistory
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class HistoryViewModel @Inject constructor(
    private val openedHistory: AndroidOpenedHistory,
    private val browsingHistoryDao: BrowsingHistoryDao,
) : ViewModel() {

    // Both are null until loaded, so the screen doesn't call them empty too early.
    val readingEntries: StateFlow<List<ReadingHistoryEntity>?> = openedHistory.entries
        .stateIn<List<ReadingHistoryEntity>?>(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val browsingEntries: StateFlow<List<BrowsingHistoryEntity>?> = browsingHistoryDao.getAll()
        .stateIn<List<BrowsingHistoryEntity>?>(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun deleteReading(ids: Set<Long>) { openedHistory.delete(ids) }

    fun clearReading() { openedHistory.clear() }

    fun deleteBrowsing(ids: Set<Long>) = viewModelScope.launch {
        if (ids.isNotEmpty()) browsingHistoryDao.deleteByIds(ids.toList())
    }

    fun clearBrowsing() = viewModelScope.launch { browsingHistoryDao.clearAll() }
}
