package io.grimoire.app.ui.screen.more.statistics

import kotlinx.coroutines.ExperimentalCoroutinesApi
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.entity.LibraryStats
import io.grimoire.app.data.local.entity.ReadingStats
import io.grimoire.app.data.preferences.LibraryPreferences
import io.grimoire.app.data.reading.ReadingWeeks
import io.grimoire.app.data.reading.readTimesSince
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.domain.auth.whileShelvesVisible
import io.grimoire.app.util.currentDay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/** How many weeks the chart shows. */
internal const val STATISTICS_WEEKS = 12

/** [weeks] is how many chapters were read in each of the last weeks, oldest first and this week last. */
data class Statistics(val reading: ReadingStats, val library: LibraryStats, val weeks: List<Int>, val firstWeek: Long)

@HiltViewModel
class StatisticsViewModel @Inject constructor(
    chapterDao: ChapterDao,
    authManager: HiddenCategoriesAuthManager,
    libraryPreferences: LibraryPreferences,
) : ViewModel() {

    /** Null until everything has been counted. Hidden categories only count while they are unlocked. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val statistics: StateFlow<Statistics?> = combine(
        authManager.isUnlocked,
        currentDay(),
        libraryPreferences.readingHistoryClearedAt.changes(),
        ::Triple,
    ).flatMapLatest { (unlocked, today, clearedAt) ->
        val calendar = ReadingWeeks(today)
        val firstWeek = calendar.start(STATISTICS_WEEKS)
        combine(
            chapterDao.getReadingStats(excludeHidden = !unlocked),
            chapterDao.getLibraryStats(excludeHidden = !unlocked),
            chapterDao.getChapterReadTimes(excludeHidden = !unlocked, since = readTimesSince(firstWeek, clearedAt)),
        ) { reading, library, times ->
            Statistics(reading, library, calendar.count(times, STATISTICS_WEEKS), firstWeek)
        }
    }.stateIn(viewModelScope, whileShelvesVisible(authManager.isUnlocked), null)
}
