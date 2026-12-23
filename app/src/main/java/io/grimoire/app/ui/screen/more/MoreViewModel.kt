package io.grimoire.app.ui.screen.more

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.LibraryUpdateDao
import io.grimoire.app.data.local.dao.UpdateIssueDao
import io.grimoire.app.data.preferences.IncognitoManager
import io.grimoire.app.data.preferences.LibraryPreferences
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.extension.repo.ExtensionRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/** The counts the More list shows. */
data class MoreCounts(
    val updates: Int,
    val subscribedUpdates: Int,
    val updateIssues: Int,
    val activeDownloads: Int,
)

@HiltViewModel
class MoreViewModel @Inject constructor(
    chapterDao: ChapterDao,
    libraryUpdateDao: LibraryUpdateDao,
    updateIssueDao: UpdateIssueDao,
    extensionRepository: ExtensionRepository,
    authManager: HiddenCategoriesAuthManager,
    libraryPreferences: LibraryPreferences,
    private val incognitoManager: IncognitoManager,
) : ViewModel() {

    private val excludeHidden = authManager.isUnlocked.map { !it }.distinctUntilChanged()

    /** Session-scoped incognito state; while on, no reading/browsing history is recorded. */
    val incognito: StateFlow<Boolean> = incognitoManager.enabled

    fun toggleIncognito() = incognitoManager.toggle()

    val activeDownloadCount = excludeHidden
        .flatMapLatest {
            chapterDao.getActiveDownloadCount(it, ChapterDownloadStatus.IN_FLIGHT_ORDINALS.toList())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    /**
     * Null until every count has been read, so the list doesn't state a count of zero it doesn't
     * know. Like the dot on the More tab, updates count from when Updates was last open.
     */
    val counts: StateFlow<MoreCounts?> =
        combine(excludeHidden, libraryPreferences.updatesLastSeenAt.changes(), ::Pair)
        .flatMapLatest { (hidden, seenAt) ->
            combine(
                libraryUpdateDao.count(hidden, seenAt),
                libraryUpdateDao.countSubscribed(hidden, seenAt),
                updateIssueDao.count(hidden),
                chapterDao.getActiveDownloadCount(hidden, ChapterDownloadStatus.IN_FLIGHT_ORDINALS.toList()),
                ::MoreCounts,
            )
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Installed extensions with an update available — drives the Browse tab badge. */
    val extensionUpdateCount: StateFlow<Int> = extensionRepository.updateCount
}
