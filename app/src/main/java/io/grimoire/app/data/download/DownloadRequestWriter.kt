package io.grimoire.app.data.download

import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.entity.ChapterEntity

/** Persists accepted requests before authorizing a service drain. */
internal class DownloadRequestWriter(
    private val chapterDao: ChapterDao,
    private val novelDao: NovelDao,
    private val unlocked: () -> Boolean = { false },
    private val onAccepted: suspend () -> Unit,
) {
    // A manual action may be replayed much later, e.g. after the device ran out of space.
    // Only the background policy can queue new chapters for a locked shelf.
    suspend fun visible(id: Long) = novelDao.catalogBook(id)?.locked(unlocked()) == false

    private suspend fun chapterSource(id: Long, automatic: Boolean = false) = novelDao.catalogBook(id)
        ?.takeIf { automatic || !it.locked(unlocked()) }?.novel?.sourceId?.takeIf { novelDao.original(id) == null }

    suspend fun editableChapters(chapters: List<ChapterEntity>, automatic: Boolean = false): List<ChapterEntity> {
        val sources = chapters.map { it.novelId }.distinct()
            .associateWith { chapterSource(it, automatic) }
        return chaptersForDownloadChanges(chapters, sources)
    }

    suspend fun enqueue(chapters: List<ChapterEntity>, force: Boolean, startService: Boolean): Boolean {
        val eligible = editableChapters(chapters, automatic = !startService).filterNot { it.locked }
        val freshIds = eligible.filter {
            it.downloadStatus == ChapterDownloadStatus.NONE.ordinal ||
                it.downloadStatus == ChapterDownloadStatus.ERROR.ordinal
        }.map { it.id }
        val refreshIds = if (force) eligible.filter {
            it.downloadStatus == ChapterDownloadStatus.DOWNLOADED.ordinal ||
                it.downloadStatus == ChapterDownloadStatus.REDOWNLOAD_ERROR.ordinal
        }.map { it.id } else emptyList()
        // Leave four bind slots for the shelf lock, status and the two previous states.
        freshIds.chunked(995).forEach {
            chapterDao.queueRequestedDownloads(
                it, ChapterDownloadStatus.QUEUED.ordinal,
                listOf(ChapterDownloadStatus.NONE.ordinal, ChapterDownloadStatus.ERROR.ordinal),
                unlocked = !startService || unlocked(),
            )
        }
        refreshIds.chunked(995).forEach {
            chapterDao.queueRequestedDownloads(
                it, ChapterDownloadStatus.REDOWNLOAD_QUEUED.ordinal,
                listOf(ChapterDownloadStatus.DOWNLOADED.ordinal, ChapterDownloadStatus.REDOWNLOAD_ERROR.ordinal),
                unlocked = !startService || unlocked(),
            )
        }
        // Re-read stored state: queued snapshots may have been cancelled meanwhile.
        val queued = eligible.map { it.id }.chunked(998).any {
            chapterDao.countQueuedDownloads(it, unlocked = !startService || unlocked()) > 0
        }
        if (startService && queued) onAccepted()
        return queued
    }

    suspend fun retryChapter(chapter: ChapterEntity) {
        if (canManageDownloads(chapterSource(chapter.novelId)) &&
            chapterDao.retryDownload(chapter.id, unlocked()) > 0
        ) onAccepted()
    }

    suspend fun retryAll(novelId: Long, excluded: Set<Long> = emptySet()) {
        if (!canManageDownloads(chapterSource(novelId))) return
        if (excluded.isEmpty()) {
            if (chapterDao.retryAllFailed(novelId, unlocked()) > 0) onAccepted()
            return
        }
        // A partial cancellation while paused must survive a deferred whole-book retry.
        val remaining = chapterDao.getChapterMetadataOnce(novelId).filter {
            it.id !in excluded && it.downloadStatus in ChapterDownloadStatus.ERROR_ORDINALS
        }
        enqueue(remaining, force = true, startService = true)
    }
}
