package io.grimoire.app.data.download

import androidx.room.withTransaction
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.entity.ChapterEntity

internal data class DownloadRemoval(val chapters: List<ChapterEntity>, val restricted: Set<Long>) {
    // A refresh between the prompt and the write may have made another copy irreplaceable.
    fun covers(current: DownloadRemoval) = restricted.containsAll(current.restricted)
}

/** Count selected downloads once, checking every sibling even when it was not selected. */
internal suspend fun ChapterDao.removal(selection: List<ChapterEntity>): DownloadRemoval {
    val requested = selection.associateBy { it.id }
    val rows = requested.keys.chunked(999).flatMap { downloadRows(it) }.filter { row ->
        val old = requested.getValue(row.id)
        old.novelId == row.novelId && old.url == row.url && old.downloadStatus == row.downloadStatus
    }
    val saved = rows.filter { it.downloadStatus in ChapterDownloadStatus.HAS_CONTENT_ORDINALS }
    val unique = saved.map { it.novelId }.distinct().chunked(999).flatMapTo(hashSetOf()) { singleDownloadLinks(it) }
    val allowed = saved.map { it.id }.chunked(999).flatMapTo(hashSetOf()) { fetchableDownloadIds(it) }
    val restricted = saved.filter { it.id !in unique || it.id !in allowed || it.url.isBlank() || it.url.trimStart().startsWith('#') }
    return DownloadRemoval(rows, restricted.mapTo(hashSetOf()) { it.id })
}

/** Each chapter frees its pages even if the next deletion runs out of space. */
internal suspend fun AppDatabase.removeDownloads(
    approved: DownloadRemoval,
    editable: List<ChapterEntity>,
    stillEditable: suspend (List<ChapterEntity>) -> List<ChapterEntity> = { it },
    removeImages: suspend (Long, String) -> Unit,
) {
    val current = withTransaction { chapterDao().removal(editable) }
    if (!approved.covers(current)) return
    for (chapter in current.chapters) {
        val deleted = withTransaction {
            val row = chapterDao().downloadRows(listOf(chapter.id)).singleOrNull() ?: return@withTransaction false
            if (row.novelId != chapter.novelId || row.url != chapter.url || row.downloadStatus != chapter.downloadStatus ||
                stillEditable(listOf(row)).isEmpty()) return@withTransaction false
            if (row.downloadStatus in ChapterDownloadStatus.HAS_CONTENT_ORDINALS &&
                row.id !in approved.restricted && !chapterDao().canFetch(row)) return@withTransaction false
            chapterDao().deleteDownload(row.id)
            true
        }
        if (deleted) removeUnusedImages(chapter.novelId, chapter.url, removeImages)
    }
}

// Recheck under the writer lock after commit. A sibling or a newly saved copy may need the images.
internal suspend fun AppDatabase.removeUnusedImages(
    book: Long, url: String, remove: suspend (Long, String) -> Unit,
) = withTransaction {
    val copies = chapterProtectionDao()
    if (!copies.holdsImages(book, url) && !copies.hasLiveText(book, url)) remove(book, url)
}
