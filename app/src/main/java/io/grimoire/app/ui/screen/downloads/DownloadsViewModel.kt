package io.grimoire.app.ui.screen.downloads

import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.extension.packageNameFor
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.data.download.DownloadManager
import io.grimoire.app.data.download.DownloadProblems
import io.grimoire.app.data.download.DownloadRuns
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.domain.auth.whileShelvesVisible
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class DownloadsViewModel @Inject constructor(
    private val chapterDao: ChapterDao,
    private val novelDao: NovelDao,
    private val downloadManager: DownloadManager,
    private val extensionManager: ExtensionManager,
    runs: DownloadRuns,
    problems: DownloadProblems,
    authManager: HiddenCategoriesAuthManager,
) : ViewModel() {

    /** Null until loaded. The rows are made away from the main thread, and again after each chapter. */
    @OptIn(ExperimentalCoroutinesApi::class)
    internal val downloads: StateFlow<DownloadsList?> = combine(
        authManager.isUnlocked.map { !it }.distinctUntilChanged()
            .flatMapLatest { excludeHidden -> chapterDao.getAllDownloads(excludeHidden) }
            .distinctUntilChanged(),
        runs.started,
        problems.byChapter.distinctUntilChanged(),
        novelDao.sourceBookIds().distinctUntilChanged(),
    ) { chapters, started, reasons, books -> Triple(chapters, started, reasons) to books.toSet() }
        // A newer list cancels one that is still being made.
        .mapLatest { (snapshot, books) ->
            val (chapters, started, reasons) = snapshot
            val novels = chapters.mapTo(mutableSetOf()) { it.novelId }.chunked(999)
                .flatMap { novelDao.getByIds(it) }.associateBy { it.id }
            downloadsByPart(chapters, novels, started, reasons, books)
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, whileShelvesVisible(authManager.isUnlocked), null)

    val storageFull = downloadManager.storageFull
    val isPaused = downloadManager.isPaused
    val concurrency = downloadManager.concurrency

    /** Reader route for a chapter. A saved chapter opens even when its extension is not installed. */
    internal fun readerRoute(novel: NovelEntity, chapter: ChapterEntity): String {
        val pkg = extensionManager.extensions.value.packageNameFor(novel.sourceId)
        return "reader?pkg=${Uri.encode(pkg)}" +
            "&novelUrl=${Uri.encode(novel.url)}" +
            "&chapterUrl=${Uri.encode(chapter.url)}&novelId=${novel.id}"
    }

    fun togglePause() {
        if (downloadManager.isPaused.value) downloadManager.resume() else downloadManager.pause()
    }

    fun setConcurrency(value: Int) = downloadManager.setConcurrency(value)
    fun retryChapter(chapter: ChapterEntity) = downloadManager.retryChapter(chapter)
    fun retryAll(novelId: Long) = downloadManager.retryAll(novelId)
    fun cancelAllFailed(novelId: Long) = downloadManager.cancelAllFailed(novelId)
    fun moveToTopOfQueue(novelId: Long) = downloadManager.moveToTopOfQueue(novelId)
    fun cancel(chapters: List<ChapterEntity>) = downloadManager.cancelDownloads(chapters)
    fun deleteDownload(chapter: ChapterEntity) = downloadManager.deleteDownload(chapter)
    fun redownloadChapters(chapters: List<ChapterEntity>) =
        downloadManager.enqueue(chapters.filter { !it.locked }, force = true)
}
