package io.grimoire.app.ui.screen.more.statistics

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.entity.LibraryStats
import io.grimoire.app.data.local.entity.ReadingStats
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

data class Statistics(val reading: ReadingStats, val library: LibraryStats)

@HiltViewModel
class StatisticsViewModel @Inject constructor(
    chapterDao: ChapterDao,
) : ViewModel() {

    /** Null until both have been counted. */
    val statistics: StateFlow<Statistics?> =
        combine(chapterDao.getReadingStats(), chapterDao.getLibraryStats(), ::Statistics)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
}
