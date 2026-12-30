package io.grimoire.app.data.download

import androidx.room.withTransaction
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.RoomDownloadDao
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.storage.DownloadAttempt
import io.grimoire.reading.storage.DownloadRepository
import javax.inject.Inject

/** Android scheduling chooses a row; the shared facade claims its portable identity. */
class AndroidDownloadQueue @Inject constructor(
    private val database: AppDatabase,
    private val downloads: DownloadRepository,
    private val adapter: RoomDownloadDao,
) {
    /** Keep a bulk request replayable when the database fills between chunks. */
    internal suspend fun writeRequest(block: suspend () -> Unit) = database.withTransaction { block() }

    suspend fun resetInterrupted() = adapter.resetInterruptedDownloads()

    suspend fun take(): ClaimedAndroidDownload? {
        // Each rejected row leaves the queue in its own transaction. A malformed
        // legacy key must neither reach the shared facade nor strand later rows.
        while (true) {
            var rejected = false
            val picked = database.withTransaction {
                val chapters = database.chapterDao()
                val chapter = chapters.getNextQueued() ?: return@withTransaction null
                val novel = database.novelDao().getById(chapter.novelId)
                val attempt = if (novel == null || novel.sourceId <= 0 || novel.url.isBlank() || chapter.url.isBlank()) {
                    null
                } else {
                    downloads.claim(ChapterKey(NovelKey(novel.sourceId, novel.url), chapter.url))
                }
                if (attempt != null) return@withTransaction ClaimedAndroidDownload(chapter, attempt)
                val failed = if (chapter.downloadStatus == ChapterDownloadStatus.REDOWNLOAD_QUEUED.ordinal) {
                    ChapterDownloadStatus.REDOWNLOAD_ERROR
                } else ChapterDownloadStatus.ERROR
                chapters.setDownloadStatus(chapter.id, failed.ordinal)
                rejected = true
                null
            }
            if (!rejected) return picked
        }
    }
}

data class ClaimedAndroidDownload(val chapter: ChapterEntity, val attempt: DownloadAttempt)
