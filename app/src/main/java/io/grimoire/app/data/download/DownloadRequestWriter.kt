package io.grimoire.app.data.download

import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.entity.ChapterEntity

/** Persists accepted requests before authorizing a service drain. */
internal class DownloadRequestWriter(
    private val chapterDao: ChapterDao,
    private val novelDao: NovelDao,
    private val onAccepted: suspend () -> Unit,
) {
    private suspend fun chapterSource(id: Long) = novelDao.getById(id)?.sourceId?.takeIf { novelDao.original(id) == null }

    suspend fun editableChapters(chapters: List<ChapterEntity>): List<ChapterEntity> {
        val sources = chapters.map { it.novelId }.distinct()
            .associateWith { chapterSource(it) }
        return chaptersForDownloadChanges(chapters, sources)
    }

    suspend fun enqueue(chapters: List<ChapterEntity>, force: Boolean, startService: Boolean) {
        val eligible = editableChapters(chapters).filterNot { it.locked }
        val freshIds = eligible.filter {
            it.downloadStatus == ChapterDownloadStatus.NONE.ordinal ||
                it.downloadStatus == ChapterDownloadStatus.ERROR.ordinal
        }.map { it.id }
        val refreshIds = if (force) eligible.filter {
            it.downloadStatus == ChapterDownloadStatus.DOWNLOADED.ordinal ||
                it.downloadStatus == ChapterDownloadStatus.REDOWNLOAD_ERROR.ordinal
        }.map { it.id } else emptyList()
        // Leave three bind slots for status and the two previous states.
        freshIds.chunked(996).forEach {
            chapterDao.queueRequestedDownloads(
                it, ChapterDownloadStatus.QUEUED.ordinal,
                listOf(ChapterDownloadStatus.NONE.ordinal, ChapterDownloadStatus.ERROR.ordinal),
            )
        }
        refreshIds.chunked(996).forEach {
            chapterDao.queueRequestedDownloads(
                it, ChapterDownloadStatus.REDOWNLOAD_QUEUED.ordinal,
                listOf(ChapterDownloadStatus.DOWNLOADED.ordinal, ChapterDownloadStatus.REDOWNLOAD_ERROR.ordinal),
            )
        }
        // Re-read stored state: queued snapshots may have been cancelled meanwhile.
        if (startService && eligible.map { it.id }.chunked(999).any { chapterDao.countQueuedDownloads(it) > 0 }) {
            onAccepted()
        }
    }

    suspend fun retryChapter(chapter: ChapterEntity) {
        if (canManageDownloads(chapterSource(chapter.novelId)) &&
            chapterDao.retryDownload(chapter.id) > 0
        ) onAccepted()
    }

    suspend fun retryAll(novelId: Long) {
        if (canManageDownloads(chapterSource(novelId)) && chapterDao.retryAllFailed(novelId) > 0) {
            onAccepted()
        }
    }
}
