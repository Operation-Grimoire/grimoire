package io.grimoire.app.ui.screen.more

import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.R
import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.ui.screen.settings.account.pauseHeadline
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.libraryupdate.UpdateProblems
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.LibraryUpdateDao
import io.grimoire.app.data.local.dao.ReadingHistoryDao
import io.grimoire.app.data.preferences.IncognitoManager
import io.grimoire.app.data.preferences.LibraryPreferences
import io.grimoire.app.data.reading.ReadingWeeks
import io.grimoire.app.data.reading.readTimesSince
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.domain.auth.whileShelvesVisible
import io.grimoire.app.extension.repo.ExtensionRepository
import io.grimoire.app.util.currentDay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject

/** The line under the name of a tile. */
internal sealed interface TileStatus {
    /** [spoken] is what a screen reader says when [text] is too short to make sense alone. */
    data class Count(@param:PluralsRes val text: Int, val count: Int, @param:PluralsRes val spoken: Int? = null) : TileStatus
    data class Words(@param:StringRes val text: Int) : TileStatus
    data class ReadOn(val time: Long) : TileStatus
}

/** What the tiles say. A null line stays blank: there is nothing to report. */
internal data class MoreTiles(
    val updates: TileStatus?,
    /** Novels that can't be updated until the user does something. */
    val failingNovels: Int,
    val history: TileStatus?,
    val downloads: TileStatus?,
    val statistics: TileStatus?,
)

internal fun updatesStatus(newChapters: Int): TileStatus? =
    count(R.plurals.more_updates_new, newChapters, spoken = R.plurals.more_updates_summary)

internal fun historyStatus(lastOpenedAt: Long?, today: LocalDate, zone: ZoneId = ZoneId.systemDefault()): TileStatus? {
    val day = Instant.ofEpochMilli(lastOpenedAt ?: return null).atZone(zone).toLocalDate()
    return when {
        // A later day only comes from a clock that was changed.
        day >= today -> TileStatus.Words(R.string.more_history_today)
        day == today.minusDays(1) -> TileStatus.Words(R.string.more_history_yesterday)
        else -> TileStatus.ReadOn(lastOpenedAt)
    }
}

internal fun downloadsStatus(downloading: Int, downloaded: Int): TileStatus? =
    count(R.plurals.downloads_count_downloading, downloading) ?: count(R.plurals.history_chapter_count, downloaded)

internal fun statisticsStatus(readThisWeek: Int): TileStatus? =
    count(R.plurals.more_statistics_week, readThisWeek, spoken = R.plurals.more_statistics_week_spoken)

private fun count(@PluralsRes text: Int, count: Int, @PluralsRes spoken: Int? = null): TileStatus? =
    if (count > 0) TileStatus.Count(text, count, spoken) else null

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class MoreViewModel @Inject constructor(
    account: AccountSync,
    chapterDao: ChapterDao,
    libraryUpdateDao: LibraryUpdateDao,
    readingHistoryDao: ReadingHistoryDao,
    updateProblems: UpdateProblems,
    extensionRepository: ExtensionRepository,
    authManager: HiddenCategoriesAuthManager,
    libraryPreferences: LibraryPreferences,
    private val incognitoManager: IncognitoManager,
) : ViewModel() {

    internal val pause = account.state.map(::pauseHeadline)
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val excludeHidden = authManager.isUnlocked.map { !it }.distinctUntilChanged()

    /** On until the reader turns it off, also after a restart. While on, no reading/browsing history is recorded. */
    val incognito: StateFlow<Boolean> = incognitoManager.enabled

    fun toggleIncognito() {
        incognitoManager.toggle()
    }

    val activeDownloadCount = excludeHidden
        .flatMapLatest {
            chapterDao.getActiveDownloadCount(it, ChapterDownloadStatus.IN_FLIGHT_ORDINALS.toList())
        }
        .stateIn(viewModelScope, whileShelvesVisible(authManager.isUnlocked), 0)

    /**
     * Null until everything has been read, so all lines appear at once. Like the dot on the More
     * tab, updates count from when Updates was last open.
     */
    internal val tiles: StateFlow<MoreTiles?> =
        combine(
            excludeHidden,
            libraryPreferences.updatesLastSeenAt.changes(),
            libraryPreferences.readingHistoryClearedAt.changes(),
            currentDay(),
        ) { hidden, seenAt, clearedAt, today ->
            MoreInputs(hidden, seenAt, clearedAt, today)
        }
            .flatMapLatest { (hidden, seenAt, clearedAt, today) ->
                combine(
                    libraryUpdateDao.count(hidden, seenAt).map(::updatesStatus),
                    updateProblems.needingAttention(hidden),
                    readingHistoryDao.lastOpenedAt(hidden).map { historyStatus(it, today) },
                    combine(
                        chapterDao.getActiveDownloadCount(hidden, ChapterDownloadStatus.IN_FLIGHT_ORDINALS.toList()),
                        chapterDao.getDownloadedCount(hidden),
                        ::downloadsStatus,
                    ),
                    chapterDao.getChapterReadTimes(hidden, readTimesSince(ReadingWeeks(today).start(1), clearedAt))
                        .map { statisticsStatus(it.size) },
                    ::MoreTiles,
                )
            }
            // Dropped when the page closes: counts from before hidden categories were locked must not come back.
            .stateIn(
                viewModelScope,
                whileShelvesVisible(authManager.isUnlocked, SharingStarted.WhileSubscribed(replayExpirationMillis = 0)),
                null,
            )

    private data class MoreInputs(val hidden: Boolean, val seenAt: Long, val clearedAt: Long, val today: java.time.LocalDate)

    /** Installed extensions with an update available — drives the Browse tab badge. */
    val extensionUpdateCount: StateFlow<Int> = extensionRepository.updateCount
}
