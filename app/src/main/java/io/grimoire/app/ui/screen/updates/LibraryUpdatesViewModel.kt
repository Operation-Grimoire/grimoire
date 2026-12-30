package io.grimoire.app.ui.screen.updates

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.data.download.DownloadManager
import io.grimoire.app.data.libraryupdate.LibraryUpdateMonitor
import io.grimoire.app.data.libraryupdate.LibraryUpdateScheduler
import io.grimoire.app.data.libraryupdate.UpdateProblems
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.LibraryUpdateDao
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.preferences.LibraryPreferences
import io.grimoire.app.data.reading.BulkReadingCompletion
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.domain.auth.whileShelvesVisible
import io.grimoire.reading.state.NovelReadingCompletionFacade
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.ZoneId
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class LibraryUpdatesViewModel @Inject constructor(
    private val libraryUpdateDao: LibraryUpdateDao,
    private val chapterDao: ChapterDao,
    private val downloadManager: DownloadManager,
    private val libraryPreferences: LibraryPreferences,
    private val libraryUpdateScheduler: LibraryUpdateScheduler,
    private val updateMonitor: LibraryUpdateMonitor,
    updateProblems: UpdateProblems,
    novelDao: NovelDao,
    private val authManager: HiddenCategoriesAuthManager,
    readingCompletion: NovelReadingCompletionFacade,
) : ViewModel() {

    internal val bulkCompletion = BulkReadingCompletion(viewModelScope, readingCompletion)
    private var completionRequiresUnlock = false

    private val excludeHidden = authManager.isUnlocked.map { !it }.distinctUntilChanged()

    /**
     * What the page lists. Null until it has loaded, so the screen doesn't call it empty too early.
     * The rows are made away from the main thread: the log can have many thousands of entries, and
     * every downloaded or read chapter makes them again.
     */
    internal val log: StateFlow<UpdatesLog?> = excludeHidden
        .flatMapLatest { exclude ->
            combine(
                libraryUpdateDao.getAll(exclude).distinctUntilChanged(),
                // Lock, read and download state change after an update found the chapter.
                chapterDao.getChaptersForLogEntries().distinctUntilChanged(),
                novelDao.getSubscribedNovelIds(exclude).map { it.toSet() }.distinctUntilChanged(),
            ) { entries, chapters, notified ->
                val byAddress = chapters.associateBy { it.novelId to it.url }
                val zone = ZoneId.systemDefault()
                UpdatesLog(
                    all = updatesByDay(entries, byAddress, zone),
                    notified = if (notified.isEmpty()) null
                    else updatesByDay(entries.filter { it.novelId in notified }, byAddress, zone),
                    newest = entries.maxOfOrNull { it.foundAt },
                    includesHidden = !exclude,
                )
            }.conflate()
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, whileShelvesVisible(authManager.isUnlocked), null)

    /** What the line at the top says. Null until it is known, so the list below doesn't move. */
    internal val status: StateFlow<UpdatesStatus?> = combine(
        updateMonitor.progress,
        excludeHidden.flatMapLatest(updateProblems::needingAttention),
        ::updatesStatus,
    ).stateIn(viewModelScope, whileShelvesVisible(authManager.isUnlocked), null)

    /** Remembers the newest entry on screen, which clears the dot on the More tab. */
    fun markSeen() = viewModelScope.launch {
        val newest = log.value?.newest ?: return@launch
        if (newest > libraryPreferences.updatesLastSeenAt.changes().first()) {
            libraryPreferences.updatesLastSeenAt.set(newest)
        }
    }

    fun updateLibrary() = libraryUpdateScheduler.triggerOneOff(null)

    fun cancelUpdate() = updateMonitor.cancel()

    fun clearLog() = viewModelScope.launch { libraryUpdateDao.clearAll(authManager.isUnlocked.value) }

    /** Removes the selected log rows only; the chapter table is untouched. */
    fun deleteEntries(entryIds: Set<Long>) = viewModelScope.launch {
        entryIds.chunked(998).forEach { libraryUpdateDao.deleteByIds(it, authManager.isUnlocked.value) }
    }

    fun setEntriesRead(entryIds: Set<Long>, read: Boolean) {
        if (bulkCompletion.saving.value || bulkCompletion.notice.value != null) return
        val visible = log.value ?: return
        // A lock can arrive before Room replaces the previous list.
        if (visible.includesHidden && !authManager.isUnlocked.value) return
        val chapterIds = visible.all.linesOf(entryIds).mapNotNull { it.chapter?.id }.distinct()
        if (chapterIds.isEmpty()) return
        completionRequiresUnlock = visible.includesHidden
        bulkCompletion.markChapters(chapterIds, read)
    }

    internal fun retryEntriesRead() {
        if (completionRequiresUnlock && !authManager.isUnlocked.value) {
            bulkCompletion.dismiss()
        } else {
            bulkCompletion.retry()
        }
    }

    fun download(chapters: List<ChapterEntity>) {
        if (chapters.isNotEmpty()) downloadManager.enqueue(chapters)
    }

    fun cancelDownloads(chapters: List<ChapterEntity>) {
        if (chapters.isNotEmpty()) downloadManager.cancelDownloads(chapters)
    }

    fun deleteDownloads(chapters: List<ChapterEntity>) {
        if (chapters.isNotEmpty()) downloadManager.deleteDownloads(chapters)
    }

    fun downloadAgain(chapter: ChapterEntity) = downloadManager.enqueue(listOf(chapter), force = true)
}
