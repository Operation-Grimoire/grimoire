package io.grimoire.app.ui.screen.more

import kotlinx.coroutines.flow.combine
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.LibraryUpdateDao
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.dao.ReadingHistoryDao
import io.grimoire.app.data.local.dao.UpdateIssueDao
import io.grimoire.app.data.preferences.IncognitoManager
import io.grimoire.app.data.reading.resolveResume
import io.grimoire.app.data.reading.selectContinueChapter
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.extension.repo.ExtensionRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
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
    private val chapterDao: ChapterDao,
    libraryUpdateDao: LibraryUpdateDao,
    updateIssueDao: UpdateIssueDao,
    extensionRepository: ExtensionRepository,
    private val authManager: HiddenCategoriesAuthManager,
    private val novelDao: NovelDao,
    private val readingHistoryDao: ReadingHistoryDao,
    private val syncRunner: SyncRunner,
    private val extensionManager: ExtensionManager,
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

    /** New chapters from subscribed novels — drives the More tab alert icon. */
    val subscribedUpdateCount: StateFlow<Int> = excludeHidden
        .flatMapLatest { libraryUpdateDao.countSubscribed(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    /** Null until every count has been read, so the list doesn't state a count of zero it doesn't know. */
    val counts: StateFlow<MoreCounts?> = excludeHidden
        .flatMapLatest { hidden ->
            combine(
                libraryUpdateDao.count(hidden),
                libraryUpdateDao.countSubscribed(hidden),
                updateIssueDao.count(hidden),
                chapterDao.getActiveDownloadCount(hidden, ChapterDownloadStatus.IN_FLIGHT_ORDINALS.toList()),
                ::MoreCounts,
            )
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Installed extensions with an update available — drives the Browse tab badge. */
    val extensionUpdateCount: StateFlow<Int> = extensionRepository.updateCount

    /**
     * Routes for the Library tab's re-tap "continue reading" shortcut: the
     * most-recently-read library novel's detail page followed by its reader,
     * navigated in order so backing out of the reader lands on the novel's
     * detail rather than the bare library. Picks the same chapter the novel
     * detail "Continue" FAB would: the latest local/synced resume chapter (or
     * the next unread chapter after it if already finished), else the first
     * unread unlocked chapter, else the last unlocked, else the last chapter.
     * Returns null when nothing has been read yet, or the novel has no openable
     * chapter / installed source.
     */
    suspend fun resolveResumeReadingRoutes(): List<String>? {
        // Locked → skip hidden-category novels, matching the library's own
        // visibility rule so the shortcut can't leak a hidden novel.
        val excludeHidden = !authManager.isUnlocked.value
        val novel = novelDao.getMostRecentlyReadFavorite(excludeHidden) ?: return null
        // getChaptersOnce returns chapters ordered by chapterNumber ascending.
        val chapters = chapterDao.getChaptersOnce(novel.id)
        val history = readingHistoryDao.latestForNovelOnce(novel.id)
        val syncedResume = syncRunner.resumeFor(novel.sourceId, novel.url)
        val resume = resolveResume(
            sourceId = novel.sourceId,
            novelUrl = novel.url,
            chapters = chapters,
            latestHistoryChapterUrl = history?.chapterUrl,
            latestHistoryOpenedAt = history?.openedAt,
            syncedResume = syncedResume,
        )
        val target = selectContinueChapter(chapters, resume) ?: return null
        val pkg = if (novel.sourceId == LOCAL_SOURCE_ID) {
            LOCAL_PKG
        } else {
            extensionManager.extensions.value
                .firstOrNull { it.id == novel.sourceId }
                ?.info?.packageName ?: return null
        }
        return listOf(
            "novel?pkg=${Uri.encode(pkg)}&url=${Uri.encode(novel.url)}",
            "reader?pkg=${Uri.encode(pkg)}" +
                "&novelUrl=${Uri.encode(novel.url)}" +
                "&chapterUrl=${Uri.encode(target.url)}&novelId=${novel.id}",
        )
    }
}
