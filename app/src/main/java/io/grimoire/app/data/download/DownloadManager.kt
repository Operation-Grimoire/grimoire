package io.grimoire.app.data.download

import android.content.Context
import android.content.Intent
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.source.web.PageListSource
import io.grimoire.app.data.local.dao.CategoryDao
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.reading.storage.DownloadRepository
import io.grimoire.reading.storage.DownloadCommit
import io.grimoire.reading.storage.DownloadFailure
import io.grimoire.app.data.preferences.DownloadPreferences
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.extension.ExtensionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DownloadManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val chapterDao: ChapterDao,
    private val downloads: DownloadRepository,
    private val downloadQueue: AndroidDownloadQueue,
    private val novelDao: NovelDao,
    private val categoryDao: CategoryDao,
    private val extensionManager: ExtensionManager,
    private val downloadPreferences: DownloadPreferences,
    private val chapterImageStore: ChapterImageStore,
    private val authManager: HiddenCategoriesAuthManager,
    private val runs: DownloadRuns,
    private val problems: DownloadProblems,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val drain = DownloadDrain()
    private val queueWrites = DownloadQueueWrites(scope)
    private val serviceRequests = DownloadServiceRequests()
    private val requestWriter = DownloadRequestWriter(chapterDao, novelDao) {
        setPaused(false)
        serviceRequests.allow()
    }
    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()
    private val pauseLoaded = scope.async {
        _isPaused.value = downloadPreferences.paused.changes().first()
    }

    val concurrency: StateFlow<Int> = downloadPreferences.concurrency
        .changes()
        .stateIn(scope, SharingStarted.Eagerly, downloadPreferences.concurrency.defaultValue())

    fun pause() {
        queueWrites.submit { setPaused(true); serviceRequests.clear() }
    }

    private suspend fun setPaused(value: Boolean) {
        pauseLoaded.await()
        _isPaused.value = value
        downloadPreferences.paused.set(value)
    }

    /** Called only from a resumed activity; cancellation prevents a background start. */
    suspend fun restartPendingDownloads() {
        pauseLoaded.await()
        queueWrites.await()
        drain.run(false) { downloadQueue.resetInterrupted() }
        if (!_isPaused.value && chapterDao.getPendingDownloadCount() > 0) {
            currentCoroutineContext().ensureActive()
            serviceRequests.allow()
            requestServiceStart()
        }
    }

    fun resume() {
        queueWrites.submit { setPaused(false); serviceRequests.allow() }
        requestServiceStart()
    }

    fun setConcurrency(value: Int) {
        scope.launch { downloadPreferences.concurrency.set(value.coerceIn(1, 5)) }
    }

    /**
     * Queues [chapters] for download. [startService] wakes [DownloadService] so
     * the queue drains on its own with its own notification — the right thing
     * for a user-initiated download. The library sync passes `false`: it drains
     * the queue inline from its foreground worker, so a second download
     * notification would just collide with the sync's own progress notification.
     */
    fun enqueue(chapters: List<ChapterEntity>, force: Boolean = false, startService: Boolean = true) {
        queueWrites.submit {
            forgetFinishedRuns()
            requestWriter.enqueue(chapters, force, startService)
        }
        // Reserve the foreground slot now; the service awaits eligibility and writes.
        if (startService) requestServiceStart()
    }

    private suspend fun forgetFinishedRuns() = runs.forgetFinished(chapterDao.getDownloadingNovelIds().toSet())

    fun cancel(chapter: ChapterEntity) = cancelDownloads(listOf(chapter))

    fun cancelDownloads(chapters: List<ChapterEntity>) {
        scope.launch {
            chapters.map { it.id }.chunked(999).forEach { chapterDao.cancelDownloads(it) }
        }
    }

    fun cancelAll(novelId: Long) {
        scope.launch { chapterDao.cancelAllQueued(novelId) }
    }

    /** Cancels queued and active rows; an active response is discarded when it returns. */
    fun cancelAll() {
        scope.launch { chapterDao.cancelAllQueuedDownloads() }
    }

    fun moveToTopOfQueue(novelId: Long) {
        scope.launch { chapterDao.setQueueOrder(novelId, System.currentTimeMillis()) }
    }

    fun deleteAllDownloads(novelId: Long) {
        scope.launch {
            if (!canManageDownloads(novelDao.getById(novelId)?.sourceId) || novelDao.original(novelId) != null) return@launch
            chapterDao.deleteAllDownloads(novelId)
            chapterImageStore.deleteNovel(novelId)
        }
    }

    fun deleteDownload(chapter: ChapterEntity) = deleteDownloads(listOf(chapter))

    fun deleteDownloads(chapters: List<ChapterEntity>) {
        scope.launch {
            requestWriter.editableChapters(chapters).forEach { chapter ->
                chapterDao.deleteDownload(chapter.id)
                chapterImageStore.deleteChapter(chapter.novelId, chapter.url)
            }
        }
    }

    fun retryChapter(chapter: ChapterEntity) {
        queueWrites.submit { forgetFinishedRuns(); requestWriter.retryChapter(chapter) }
        requestServiceStart()
    }

    fun retryAll(novelId: Long) {
        queueWrites.submit { forgetFinishedRuns(); requestWriter.retryAll(novelId) }
        requestServiceStart()
    }

    /**
     * Tries to wake [DownloadService]. Android 12+ refuses a foreground service
     * start from a background-only context (e.g. a WorkManager worker), so we
     * swallow the [IllegalStateException] subclass; the queued rows stay in the
     * DB and the calling worker (or the next foreground tap) drains them.
     */
    private fun requestServiceStart() {
        try {
            context.startForegroundService(Intent(context, DownloadService::class.java))
        } catch (_: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException on API 31+.
        }
    }

    fun cancelAllFailed(novelId: Long) {
        scope.launch { chapterDao.cancelAllFailed(novelId) }
    }

    internal suspend fun processServiceQueue(
        onProgress: (chapterName: String, remaining: Int) -> Unit,
    ): DownloadBatchResult = serviceRequests.run(queueWrites::await) {
        processQueue(waitForTurn = true, onProgress = onProgress)
    } ?: DownloadBatchResult(downloaded = 0)

    suspend fun processQueue(
        waitForTurn: Boolean = false,
        onProgress: (chapterName: String, remaining: Int) -> Unit,
    ): DownloadBatchResult = withContext(Dispatchers.IO) {
        drain.run(waitForTurn, onExit = { downloadQueue.resetInterrupted() }) {
            pauseLoaded.await()
            queueWrites.await()
            // Wait for the extension scan: a drain kicked off right after process start
            // (e.g. WorkManager re-running a queued batch) would otherwise see an empty
            // extensions list and fail every chapter with "Source not available".
            extensionManager.awaitReady()
            // Read the preference directly rather than the eagerly-shared StateFlow,
            // whose first value is the default until the DataStore read lands.
            val n = downloadPreferences.concurrency.changes().first().coerceIn(1, 5)
            val downloaded = AtomicInteger(0)
            val networkInterrupted = AtomicBoolean(false)
            val mutex = Mutex()
            val progress = DownloadProgressThrottle()
            downloadQueue.resetInterrupted()
            coroutineScope {
                repeat(n) {
                    launch {
                        while (!_isPaused.value && !networkInterrupted.get()) {
                            val picked = mutex.withLock {
                                if (_isPaused.value || networkInterrupted.get()) return@withLock null
                                downloadQueue.take()
                            } ?: break
                            val chapter = picked.chapter
                            val attempt = picked.attempt
                            runs.start(chapter.novelId, chapter.id)
                            // Look up the novel before starting the fetch so the progress
                            // notification can announce what's currently being downloaded —
                            // not just what just finished. With concurrent downloads the
                            // post-completion callback alone made the notification look
                            // frozen on whichever chapter happened to finish last.
                            val novel = novelDao.getById(chapter.novelId)
                            val redactName = novel != null && !authManager.isUnlocked.value &&
                                novel.categoryId != null &&
                                categoryDao.getAllOnce()
                                    .firstOrNull { it.id == novel.categoryId }?.isHidden == true
                            val displayName = if (redactName) "" else chapter.name
                            if (progress.shouldReport()) {
                                onProgress(displayName, chapterDao.getQueuedCount())
                            }

                            runCatching {
                                require(novel != null && novel.sourceId == attempt.key.novel.sourceId && novel.url == attempt.key.novel.url) {
                                    "Novel identity changed during download"
                                }
                                val src = extensionManager.extensions.value
                                    .firstOrNull { it.id == attempt.key.novel.sourceId }?.source
                                    ?: throw SourceNotInstalledException()
                                // Retry transient empty responses (the Royal Road blank-chapter
                                // bug) before giving up; throws EmptyChapterContentException when
                                // every attempt comes back empty, so the chapter fails instead of
                                // persisting a blank.
                                val pages = fetchReadablePages {
                                    (src as? PageListSource)?.getPageList(chapter.toChapter())
                                        ?: error("Source does not provide chapter pages")
                                }
                                val committed = downloads.commit(attempt, pages)
                                if (committed !is DownloadCommit.Committed || committed.replayed) return@runCatching
                                // Best-effort: text is already saved, so a failed image
                                // fetch must not flip the chapter to ERROR.
                                runCatching {
                                    chapterImageStore.saveImages(chapter.novelId, chapter.url, pages, committed.receipt.revision)
                                }.onFailure { if (it is CancellationException) throw it }
                                downloaded.incrementAndGet()
                            }.onFailure {
                                if (it is CancellationException) throw it
                                if (it.isConnectivityFailure()) {
                                    if (downloads.fail(attempt, DownloadFailure.CONNECTIVITY)) networkInterrupted.set(true)
                                    return@onFailure
                                }
                                if (downloads.fail(attempt, DownloadFailure.ERROR)) {
                                    // Best-effort diagnostic note: a DataStore I/O error (e.g. disk full) must not abort the queue.
                                    runCatching { problems.record(chapter.id, it) }
                                        .onFailure { err -> if (err is CancellationException) throw err }
                                }
                            }
                        }
                    }
                }
            }
            DownloadBatchResult(downloaded = downloaded.get())
        } ?: DownloadBatchResult.SKIPPED
    }
}

/**
 * Outcome of one [DownloadManager.processQueue] drain. [skipped] is true when
 * another drain was already in flight (the call did nothing and should not be
 * treated as a finished batch).
 */
data class DownloadBatchResult(
    val downloaded: Int,
    val skipped: Boolean = false,
) {
    companion object {
        val SKIPPED = DownloadBatchResult(downloaded = 0, skipped = true)
    }
}

private fun ChapterEntity.toChapter() = Chapter(
    url = url,
    name = name,
    uploadDate = uploadDate,
    chapterNumber = chapterNumber,
    translator = translator,
)
