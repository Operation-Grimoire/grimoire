package io.grimoire.app.data.download

import android.content.Context
import android.content.Intent
import android.widget.Toast
import io.grimoire.app.R
import io.grimoire.app.util.AppLocale
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.source.web.PageListSource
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
    private val database: io.grimoire.app.data.local.AppDatabase,
    private val chapterDao: ChapterDao,
    private val downloads: DownloadRepository,
    private val downloadQueue: AndroidDownloadQueue,
    private val novelDao: NovelDao,
    private val extensionManager: ExtensionManager,
    private val downloadPreferences: DownloadPreferences,
    private val chapterImageStore: ChapterImageStore,
    private val webImages: WebChapterImages,
    private val authManager: HiddenCategoriesAuthManager,
    private val runs: DownloadRuns,
    private val problems: DownloadProblems,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val drain = DownloadDrain()
    private val queueWrites = DownloadQueueWrites(scope, ::pauseForSpace)
    private val _storageFull = MutableStateFlow(false)
    val storageFull = _storageFull.asStateFlow()
    private val serviceRequests = DownloadServiceRequests()
    private val requestWriter = DownloadRequestWriter(chapterDao, novelDao, { authManager.isUnlocked.value }) {
        if (!_storageFull.value) {
            setPaused(false)
            serviceRequests.allow()
        }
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
        if (value) _isPaused.value = true
        downloadPreferences.paused.set(value)
        if (!value) _isPaused.value = false
    }

    internal suspend fun pauseForSpace() {
        pauseLoaded.await()
        _isPaused.value = true
        serviceRequests.clear()
        if (!_storageFull.compareAndSet(false, true)) return
        // The preferences file may be on the same full volume. Keep the in-memory stop regardless.
        runCatching { downloadPreferences.paused.set(true) }.onFailure { if (it is CancellationException) throw it }
        withContext(Dispatchers.Main.immediate) {
            Toast.makeText(AppLocale.wrap(context), R.string.downloads_storage_full, Toast.LENGTH_LONG).show()
        }
    }

    /** Called only from a resumed activity; cancellation prevents a background start. */
    suspend fun restartPendingDownloads() = withDownloadSpace(::pauseForSpace) {
        pauseLoaded.await()
        queueWrites.await()
        if (_storageFull.value) return@withDownloadSpace
        drain.run(false) { downloadQueue.resetInterrupted() }
        if (!_isPaused.value && chapterDao.getPendingDownloadCount() > 0) {
            currentCoroutineContext().ensureActive()
            serviceRequests.allow()
            requestServiceStart()
        }
    }

    fun resume() {
        queueWrites.resume {
            setPaused(false)
            _storageFull.value = false
            serviceRequests.allow()
        }
        requestServiceStart()
    }

    fun setConcurrency(value: Int) {
        queueWrites.submit { downloadPreferences.concurrency.set(value.coerceIn(1, 5)) }
    }

    fun enqueue(chapters: List<ChapterEntity>, force: Boolean = false) {
        queueWrites.request(chapters) { pending ->
            forgetFinishedRuns()
            downloadQueue.writeRequest {
                requestWriter.enqueue(pending, force, startService = true)
            }
        }
        // Reserve the foreground slot now; the service awaits eligibility and writes.
        requestServiceStart()
    }

    /** Joins the list transaction. No independent launch, queue mutex or service start here. */
    internal suspend fun queueAutomatically(chapters: List<ChapterEntity>): Boolean =
        requestWriter.enqueue(chapters, force = false, startService = false)

    /** Only a foreground refresh needs a service. Its transaction has committed by now. */
    internal fun wakeAutomaticDownloads(queued: Boolean) {
        queueWrites.submit {
            pauseLoaded.await()
            if (serviceRequests.allowAutomatic(queued, _isPaused.value)) requestServiceStart()
        }
    }

    internal suspend fun hasPendingDownloads() = withDownloadSpace(::pauseForSpace) {
        !_storageFull.value && chapterDao.getPendingDownloadCount() > 0
    } == true

    private suspend fun forgetFinishedRuns() = runs.forgetFinished(chapterDao.getDownloadingNovelIds().toSet())

    fun cancel(chapter: ChapterEntity) = cancelDownloads(listOf(chapter))

    fun cancelDownloads(chapters: List<ChapterEntity>) {
        queueWrites.cancel({ requestWriter.editableChapters(chapters) }) { editable ->
            editable.map { it.id }.chunked(999).forEach { chapterDao.cancelDownloads(it) }
        }
    }

    fun cancelAll(novelId: Long) {
        queueWrites.cancelAll(novelId, visible = requestWriter::visible) { chapterDao.cancelAllQueued(novelId) }
    }

    /** Cancels queued and active rows; an active response is discarded when it returns. */
    fun cancelAll() {
        queueWrites.cancelAll { chapterDao.cancelAllQueuedDownloads() }
    }

    fun moveToTopOfQueue(novelId: Long) {
        queueWrites.submit { if (requestWriter.visible(novelId)) chapterDao.setQueueOrder(novelId, System.currentTimeMillis()) }
    }

    fun deleteAllDownloads(novelId: Long) {
        queueWrites.submit {
            if (!requestWriter.visible(novelId) || !canManageDownloads(novelDao.getById(novelId)?.sourceId) || novelDao.original(novelId) != null) return@submit
            downloadQueue.writeRequest {
                chapterDao.deleteAllDownloads(novelId)
                database.chapterProtectionDao().deleteDownloads(novelId)
                chapterImageStore.deleteNovel(novelId)
            }
        }
    }

    fun deleteDownload(chapter: ChapterEntity) = deleteDownloads(listOf(chapter))

    internal fun deleteReviewCopies(book: Long, copyId: Long?, downloadsOnly: Boolean = false) {
        queueWrites.submit {
            downloadQueue.writeRequest {
                if (!requestWriter.visible(book)) return@writeRequest
                val dao = database.chapterProtectionDao()
                val addresses = dao.imageAddresses(book)
                if (downloadsOnly) dao.deleteDownloads(book) else {
                    dao.deleteCopies(book, copyId)
                    dao.pruneBodies(book)
                }
                for (url in addresses) {
                    if (!dao.holdsImages(book, url) && !dao.hasLiveText(book, url)) chapterImageStore.deleteChapter(book, url)
                }
            }
        }
    }

    fun deleteDownloads(chapters: List<ChapterEntity>) {
        queueWrites.cancel({ requestWriter.editableChapters(chapters) }, retryOnFull = false) { editable ->
            editable.forEach { chapter ->
                downloadQueue.writeRequest {
                    val book = novelDao.getById(chapter.novelId) ?: return@writeRequest
                    val dao = database.chapterProtectionDao()
                    if (chapterDao.atRow(chapter.id, book.sourceId, book.url, chapter.url) == null) return@writeRequest
                    chapterDao.deleteDownload(chapter.id)
                    if (!dao.holdsImages(book.id, chapter.url) && !dao.hasLiveText(book.id, chapter.url)) {
                        chapterImageStore.deleteChapter(book.id, chapter.url)
                    }
                }
            }
        }
    }

    fun retryChapter(chapter: ChapterEntity) {
        queueWrites.request(listOf(chapter)) { pending ->
            forgetFinishedRuns()
            requestWriter.retryChapter(pending.single())
        }
        requestServiceStart()
    }

    fun retryAll(novelId: Long) {
        queueWrites.retryBook(novelId) { excluded ->
            forgetFinishedRuns()
            downloadQueue.writeRequest { requestWriter.retryAll(novelId, excluded) }
        }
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
        queueWrites.cancelAll(novelId, failedOnly = true, visible = requestWriter::visible) {
            chapterDao.cancelAllFailed(novelId, authManager.isUnlocked.value)
        }
    }

    internal suspend fun processServiceQueue(
        onProgress: (chapterName: String, remaining: Int) -> Unit,
    ): DownloadBatchResult = serviceRequests.run(queueWrites::await) {
        processQueue(waitForTurn = true, onProgress = onProgress)
    } ?: DownloadBatchResult(downloaded = 0)

    suspend fun processQueue(
        waitForTurn: Boolean = false,
        onProgress: (chapterName: String, remaining: Int) -> Unit,
    ): DownloadBatchResult = withDownloadSpace(::pauseForSpace) {
        drainQueue(waitForTurn, onProgress)
    } ?: DownloadBatchResult.SKIPPED

    private suspend fun drainQueue(
        waitForTurn: Boolean,
        onProgress: (String, Int) -> Unit,
    ): DownloadBatchResult = withContext(Dispatchers.IO) {
        if (_storageFull.value) return@withContext DownloadBatchResult.SKIPPED
        drain.run(waitForTurn, onExit = {
            withDownloadSpace(::pauseForSpace) { downloadQueue.resetInterrupted() }
        }) {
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
                            // The foreground line may stay on screen beyond relock.
                            val book = novelDao.catalogBook(chapter.novelId)
                            val novel = book?.novel
                            val displayName = if (book?.hidden == false) chapter.name else ""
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
                                    check(chapterDao.canFetch(chapter) && chapterDao.activeDownloadAtAddress(
                                        novel.sourceId, novel.url, chapter.url, attempt.id,
                                    )?.id == chapter.id)
                                    (src as? PageListSource)?.getPageList(chapter.toChapter())
                                        ?: error("Source does not provide chapter pages")
                                }
                                val committed = downloads.commit(attempt, pages)
                                if (committed !is DownloadCommit.Committed || committed.replayed) return@runCatching
                                // Best-effort: text is already saved, so a failed image
                                // fetch must not flip the chapter to ERROR.
                                runCatching {
                                    webImages.save(chapter, pages, committed.receipt.revision)
                                }.onFailure { if (it is CancellationException || it.storageFull()) throw it }
                                downloaded.incrementAndGet()
                            }.onFailure {
                                if (it is CancellationException || it.storageFull()) throw it
                                if (it.isConnectivityFailure()) {
                                    if (downloads.fail(attempt, DownloadFailure.CONNECTIVITY)) networkInterrupted.set(true)
                                    return@onFailure
                                }
                                if (downloads.fail(attempt, DownloadFailure.ERROR)) {
                                    // Diagnostic notes are optional. A full disk still pauses the queue.
                                    runCatching { problems.record(chapter.id, it) }
                                        .onFailure { err -> if (err is CancellationException || err.storageFull()) throw err }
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
