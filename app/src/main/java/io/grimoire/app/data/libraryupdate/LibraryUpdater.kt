package io.grimoire.app.data.libraryupdate

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.epub.EpubSource
import io.grimoire.app.data.download.DownloadManager
import io.grimoire.app.data.download.storageFull
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.local.dao.CategoryDao
import io.grimoire.app.data.local.dao.LibraryUpdateDao
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.dao.UpdateIssueDao
import io.grimoire.app.data.local.entity.LibraryUpdateEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.UpdateIssueEntity
import io.grimoire.app.data.local.entity.UpdateIssueSeverity
import io.grimoire.app.data.preferences.LibraryUpdatePreferences
import io.grimoire.app.data.source.fetchAllChapters
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.extension.LoadedExtension
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/** Aggregate outcome of a library refresh run. */
data class UpdateSummary(
    val novelsChecked: Int,
    val newChapters: Int,
    val warnings: Int,
    val errors: Int,
)

/**
 * Refreshes library novels from their sources, fetching new chapters while never
 * overwriting good data with broken data: blank fields keep the previous title or
 * cover, and if a source throws or loses its chapters the previous ones are kept and
 * the problem is recorded in [UpdateIssueDao] for the list of update problems.
 */
@Singleton
class LibraryUpdater @Inject constructor(
    private val novelDao: NovelDao,
    private val categoryDao: CategoryDao,
    private val libraryUpdateDao: LibraryUpdateDao,
    private val updateIssueDao: UpdateIssueDao,
    private val extensionManager: ExtensionManager,
    private val preferences: LibraryUpdatePreferences,
    private val downloadManager: DownloadManager,
    private val authManager: HiddenCategoriesAuthManager,
    @ApplicationContext context: Context,
    private val chapterLists: ChapterListRefresher,
) {
    private val runMutex = Mutex()
    private val pending = PendingNews(File(context.noBackupFilesDir, "pending-library-news"))

    /**
     * Refreshes every favorited novel in [categoryId], or the whole library when
     * [categoryId] is null. [onProgress] is called before each novel and once more
     * when finished.
     */
    suspend fun updateLibrary(
        categoryId: Long?,
        onProgress: suspend (done: Int, total: Int, title: String) -> Unit = { _, _, _ -> },
        onNovelComplete: suspend (novel: NovelEntity, newReadable: Int, newLocked: Int) -> Unit = { _, _, _ -> },
    ): UpdateSummary = runMutex.withLock {
        val after = pending.begin(libraryUpdateDao.latestId())
        val result = updateLibraryLocked(categoryId, onProgress)
        pending.deliver(libraryUpdateDao.noticesAfter(after)) { id, readable, locked ->
            val novel = novelDao.getById(id)?.takeIf { it.favorite } ?: return@deliver
            try {
                onNovelComplete(novel, readable, locked)
            } catch (denied: SecurityException) {
                // Notification permission can be withdrawn while a long run is in progress.
                Log.w(TAG, "Could not post a library update", denied)
            }
        }
        result
    }

    private suspend fun updateLibraryLocked(
        categoryId: Long?,
        onProgress: suspend (done: Int, total: Int, title: String) -> Unit,
    ): UpdateSummary {
        // Background runs can wake the process before ExtensionManager's eager
        // scan completes; without this every novel would be flagged "Source not
        // installed". Awaited before resolving targets so the EPUB-source check
        // below can read each novel's loaded source type.
        extensionManager.awaitReady()
        // Hoisted out of the per-novel loop: the extension list doesn't change
        // mid-sync, so reading it once avoids repeating the lookup N times.
        // Auto-download is now a per-novel flag, read off each NovelEntity below.
        val extensions = extensionManager.extensions.value
        // EPUB-source novels (extensions like Z-Library / libgen) have no scraped
        // chapter list to refresh, so they're dropped from the run by default — they'd
        // only no-op or warn. The user can opt them back in. Local file imports are
        // always excluded in resolveTargets.
        val includeEpubs = preferences.includeEpubsInSync.changes().first()
        // A novel this run leaves out can't clear its own problem, so drop it here.
        updateIssueDao.clearForNovelsNotUpdated()
        val (targets, skippedBooks) = resolveTargets(categoryId).filter(::shouldSyncNovel)
            .partition { includeEpubs || !isEpubNovel(it, extensions) }
        skippedBooks.forEach { updateIssueDao.clearForNovel(it.id) }
        val total = targets.size
        val n = preferences.concurrency.changes().first().coerceIn(1, MAX_CONCURRENCY)
        val queue = ArrayDeque(targets)
        val mutex = Mutex()
        val sourceGates = targets.map { it.sourceId }.distinct().associateWith { SourceSyncGate() }
        val done = AtomicInteger(0)
        val newChapters = AtomicInteger(0)
        val warnings = AtomicInteger(0)
        val errors = AtomicInteger(0)

        coroutineScope {
            repeat(n) {
                launch {
                    while (true) {
                        val novel = mutex.withLock { queue.removeFirstOrNull() } ?: break
                        try {
                            // WorkManager keeps this progress even after the app locks.
                            val book = novelDao.catalogBook(novel.id) ?: continue
                            val current = book.novel
                            onProgress(done.get(), total, if (book.hidden) "" else current.title)
                            val gate = sourceGates.getValue(novel.sourceId)
                            val result = gate.run(
                                outcome = {
                                    when (it) {
                                        is NovelRefreshResult.Failed -> SourceSyncOutcome.Failure(it.reason)
                                        NovelRefreshResult.Skipped -> SourceSyncOutcome.Skipped
                                        else -> SourceSyncOutcome.Success
                                    }
                                },
                            ) {
                                refreshNovel(current, extensions, inLibraryUpdate = true)
                            } ?: run {
                                val latest = novelDao.getById(novel.id)
                                if (latest == null || !isEligibleForLibrarySync(latest)) {
                                    NovelRefreshResult.Skipped
                                } else {
                                    setIssue(
                                        latest,
                                        extensions.firstOrNull { it.id == latest.sourceId }
                                            ?.info?.packageName.orEmpty(),
                                        UpdateIssueSeverity.ERROR,
                                        skippedNovelIssue(gate.lastFailure),
                                        inLibraryUpdate = true,
                                    )
                                    NovelRefreshResult.SkippedWithSource
                                }
                            }
                            when (result) {
                                is NovelRefreshResult.Ok -> {
                                    newChapters.addAndGet(result.newChapters)
                                }
                                NovelRefreshResult.Warned -> warnings.incrementAndGet()
                                is NovelRefreshResult.Failed, NovelRefreshResult.SkippedWithSource ->
                                    errors.incrementAndGet()
                                NovelRefreshResult.Skipped -> Unit
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // A failed DB write must not restart the whole library.
                            Log.e(TAG, "Refresh failed for novel ${novel.id}", e)
                            errors.incrementAndGet()
                            if (e.storageFull()) downloadManager.pauseForSpace()
                        } finally {
                            done.incrementAndGet()
                        }
                    }
                }
            }
        }
        onProgress(total, total, "")
        return UpdateSummary(total, newChapters.get(), warnings.get(), errors.get())
    }

    /**
     * True when [novel]'s content is EPUB-based — either a local file import or an
     * [EpubSource]-backed extension (e.g. Z-Library, libgen). Such novels have no
     * scraped chapter list, so a sync run can't fetch anything new for them. An
     * uninstalled source can't be classified and is treated as non-EPUB.
     */
    private fun isEpubNovel(novel: NovelEntity, extensions: List<LoadedExtension>): Boolean =
        novel.sourceId == LOCAL_SOURCE_ID ||
            extensions.firstOrNull { it.id == novel.sourceId }?.source is EpubSource

    private suspend fun resolveTargets(categoryId: Long?): List<NovelEntity> {
        // Local file imports (LOCAL_SOURCE_ID) have no backing source at all, so
        // they can never be synced and are dropped here regardless of the
        // include-EPUBs preference; that toggle only governs EPUB-source extensions.
        val favorites = novelDao.getAll()
            .filter { it.favorite && it.sourceId != LOCAL_SOURCE_ID }
        if (categoryId == null) return favorites
        val category = categoryDao.getAllOnce().firstOrNull { it.id == categoryId }
            ?: return favorites
        // Novels in the default category are stored with a null categoryId.
        return if (category.isDefault) favorites.filter { it.categoryId == null }
        else favorites.filter { it.categoryId == categoryId }
    }

    /**
     * Refreshes a single novel — the retry action on the update-warnings page.
     * A clean refresh clears the issue. A source failure records the new error and
     * returns false. A missing or locked book, a busy or superseded refresh, and
     * full storage also return false without recording a new issue.
     */
    suspend fun updateNovel(novelId: Long): Boolean {
        // Full rescan, not just awaitReady: a "source not installed" issue is
        // retried right after the user installs the extension, and the retry
        // must see the fresh package set. Cheap at single-novel scale.
        extensionManager.refresh()
        val novel = novelDao.catalogBook(novelId)?.takeUnless { it.locked(authManager.isUnlocked.value) }?.novel ?: return false
        val result = try {
            refreshNovel(novel, extensionManager.extensions.value)
        } catch (failure: Exception) {
            if (failure is CancellationException || !failure.storageFull()) throw failure
            Log.e(TAG, "Refresh failed for novel $novelId", failure)
            downloadManager.pauseForSpace()
            return false
        }
        return result is NovelRefreshResult.Ok || result == NovelRefreshResult.Warned
    }

    /**
     * The first chapter list of a library book that has none here. Nothing in it is news and no
     * problem is recorded. Returns how many chapters the source listed, and throws what it throws.
     */
    internal suspend fun fetchFirstList(novelId: Long): Int? {
        val snapshot = novelDao.getById(novelId) ?: return null
        val loaded = extensionManager.extensions.value.firstOrNull { it.id == snapshot.sourceId } ?: return null
        val src = loaded.source ?: return null
        return chapterLists.requests.fetch(snapshot.sourceId, snapshot.url) { request ->
            val fetched = src.getNovelDetails(Novel(url = snapshot.url, title = "", language = Language.UNKNOWN))
            val chapters = fetchAllChapters(src, fetched, window = 1)
            val saved = chapterLists.saveDetails(request) {
                val book = novelDao.catalogBook(novelId) ?: return@saveDetails null
                if (!book.novel.favorite || book.locked(authManager.isUnlocked.value)) return@saveDetails null
                val updated = mergeNovelMetadata(book.novel, fetched, System.currentTimeMillis())
                novelDao.upsert(updated)
                updated
            } ?: return@fetch null
            chapterLists.refresh(
                request, saved.id, loaded.info.packageName, chapters, status = fetched.status,
                allowHidden = authManager.isUnlocked::value,
            )
            chapters.size
        }
    }

    private suspend fun refreshNovel(
        snapshot: NovelEntity,
        extensions: List<LoadedExtension>,
        inLibraryUpdate: Boolean = false,
    ): NovelRefreshResult = chapterLists.requests.fetch(snapshot.sourceId, snapshot.url) { request ->
        refreshNovel(request, snapshot, extensions, inLibraryUpdate)
    }

    private suspend fun refreshNovel(
        request: ChapterRequests.Request,
        snapshot: NovelEntity,
        extensions: List<LoadedExtension>,
        inLibraryUpdate: Boolean,
    ): NovelRefreshResult {
        var novel = novelDao.getById(snapshot.id) ?: return NovelRefreshResult.Skipped
        if (inLibraryUpdate && !isEligibleForLibrarySync(novel)) return NovelRefreshResult.Skipped
        val loaded = extensions.firstOrNull { it.id == novel.sourceId }
        val src = loaded?.source
        if (loaded == null || src == null) {
            setIssue(novel, "", UpdateIssueSeverity.WARNING, ISSUE_SOURCE_MISSING, inLibraryUpdate)
            return NovelRefreshResult.Warned
        }
        val pkg = loaded.info.packageName
        // EPUB sources have no scraped chapter list; their chapters arrive when the
        // user downloads the book, so there is nothing to refresh here. Clear any
        // stale issue (e.g. a "Source not installed" warning left by an earlier
        // sync that ran before the extension scan completed).
        if (src is EpubSource) {
            updateIssueDao.clearForNovel(novel.id)
            return NovelRefreshResult.Ok(0)
        }

        val fetched = runCatching {
            retrySourceCall { src.getNovelDetails(Novel(url = novel.url, title = "", language = Language.UNKNOWN)) }
        }.getOrElse { e ->
            if (e is CancellationException || e.storageFull()) throw e
            return request.ifCurrent { setFailure(novel, pkg, e, inLibraryUpdate) } ?: NovelRefreshResult.Skipped
        }

        novel = novelDao.getById(novel.id) ?: return NovelRefreshResult.Skipped
        if (inLibraryUpdate && !isEligibleForLibrarySync(novel)) return NovelRefreshResult.Skipped

        val fetchedChapters = runCatching {
            retrySourceCall { fetchAllChapters(src, fetched, window = 2) }
        }.getOrElse { e ->
            if (e is CancellationException || e.storageFull()) throw e
            return request.ifCurrent { setFailure(novel, pkg, e, inLibraryUpdate) } ?: NovelRefreshResult.Skipped
        }

        // Read and merge atomically after both network waits, so local edits cannot
        // be replaced by the start-of-run snapshot.
        val merged = chapterLists.saveDetails(request) {
            val book = novelDao.catalogBook(novel.id) ?: return@saveDetails null
            if (!inLibraryUpdate && book.locked(authManager.isUnlocked.value)) return@saveDetails null
            val current = book.novel
            if (inLibraryUpdate && !isEligibleForLibrarySync(current)) return@saveDetails null
            val updated = mergeNovelMetadata(current, fetched, System.currentTimeMillis())
            if (updated != current) novelDao.upsert(updated)
            updated
        } ?: return NovelRefreshResult.Skipped
        novel = merged

        // Matched chapters keep their row, and with it their read state and downloaded text. A list
        // that looks cut off, or like another novel's, is not applied: it would delete them.
        var queued = false
        val result = chapterLists.refresh(
            request, novel.id, pkg, fetchedChapters, status = fetched.status,
            allowHidden = { inLibraryUpdate || authManager.isUnlocked.value },
        ) { news ->
            val current = requireNotNull(novelDao.getById(novel.id))
            if (inLibraryUpdate && !current.favorite) return@refresh
            queued = recordNews(current, pkg, news, inLibraryUpdate)
        }
        if (!inLibraryUpdate && queued) downloadManager.wakeAutomaticDownloads(queued)
        return when (result) {
            is ChapterRefresh.Refused -> {
                request.ifCurrent {
                    setIssue(novel, pkg, UpdateIssueSeverity.WARNING, result.issue, inLibraryUpdate)
                }
                NovelRefreshResult.Warned
            }
            // The novel is being read right now. The next update has the same news.
            ChapterRefresh.Busy, ChapterRefresh.Superseded -> NovelRefreshResult.Skipped
            is ChapterRefresh.Applied -> if (result.new.size > MAX_LOGGED_NEW_CHAPTERS) {
                NovelRefreshResult.Warned
            } else NovelRefreshResult.Ok(result.new.size)
        }
    }

    /** Called inside reconciliation. A failed feed or queue write must roll the list back too. */
    internal suspend fun recordNews(
        novel: NovelEntity,
        pkg: String,
        newChapters: List<NewChapter>,
        inLibraryUpdate: Boolean,
    ): Boolean {
        if (newChapters.size > MAX_LOGGED_NEW_CHAPTERS) {
            setIssue(novel, pkg, UpdateIssueSeverity.WARNING, ISSUE_MANY_CHAPTERS, inLibraryUpdate)
            return false
        }
        if (newChapters.isNotEmpty()) {
            val now = System.currentTimeMillis()
            libraryUpdateDao.insertAll(
                newChapters.map { new ->
                    val ch = new.row
                    LibraryUpdateEntity(
                        novelId = novel.id,
                        sourcePackage = pkg,
                        novelUrl = novel.url,
                        novelTitle = novel.title,
                        novelThumbnailUrl = novel.thumbnailUrl,
                        chapterUrl = ch.url,
                        chapterId = ch.id.takeIf { it > 0 },
                        chapterName = ch.name,
                        chapterNumber = ch.chapterNumber,
                        foundAt = now,
                        locked = ch.locked,
                        unlockedFromLocked = new.unlocked,
                    )
                },
            )
        }
        updateIssueDao.clearForNovel(novel.id)
        return novel.autoDownloadNewChapters && newChapters.isNotEmpty() &&
            downloadManager.queueAutomatically(newChapters.map { it.row })
    }

    /**
     * Only a library update counts towards the failures in a row: trying again by hand from the
     * list of problems must not turn one bad evening into a warning.
     */
    private suspend fun setIssue(
        novel: NovelEntity,
        pkg: String,
        severity: UpdateIssueSeverity,
        message: String,
        inLibraryUpdate: Boolean,
    ) {
        val issue = UpdateIssueEntity(
            novelId = novel.id,
            sourcePackage = pkg,
            novelUrl = novel.url,
            novelTitle = novel.title,
            severity = severity.ordinal,
            message = message,
            occurredAt = System.currentTimeMillis(),
        )
        if (inLibraryUpdate) updateIssueDao.recordFailure(issue) else updateIssueDao.setIssue(issue)
    }

    /** Stores what went wrong in plain terms; the raw error only goes to the log. */
    private suspend fun setFailure(
        novel: NovelEntity, pkg: String, e: Throwable, inLibraryUpdate: Boolean,
    ): NovelRefreshResult.Failed {
        Log.w(TAG, "Refresh failed for novel ${novel.id}", e)
        val reason = updateFailureFor(e)
        setIssue(novel, pkg, UpdateIssueSeverity.ERROR, reason.code, inLibraryUpdate)
        return NovelRefreshResult.Failed(reason)
    }

    private sealed interface NovelRefreshResult {
        data class Ok(val newChapters: Int) : NovelRefreshResult

        /** Nothing was changed, and the problem was recorded. */
        data object Warned : NovelRefreshResult
        data class Failed(val reason: UpdateFailure) : NovelRefreshResult

        /** Not tried, because its source kept failing on other novels. Recorded like a failure. */
        data object SkippedWithSource : NovelRefreshResult
        data object Skipped : NovelRefreshResult
    }

    private companion object {
        const val TAG = "LibraryUpdater"

        /** Upper bound for the user-tunable sync concurrency setting. */
        const val MAX_CONCURRENCY = 8
    }
}
