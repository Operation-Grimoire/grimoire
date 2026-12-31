package io.grimoire.app.data.download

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

/** Called in the queue writer transaction. Review text has its own delete action. */
internal suspend fun AppDatabase.removeDownloads(
    approved: DownloadRemoval,
    editable: List<ChapterEntity>,
    removeImages: suspend (Long, String) -> Unit,
) {
    val current = chapterDao().removal(editable)
    if (!approved.covers(current)) return
    val copies = chapterProtectionDao()
    for (chapter in current.chapters) {
        chapterDao().deleteDownload(chapter.id)
        if (!copies.holdsImages(chapter.novelId, chapter.url) && !copies.hasLiveText(chapter.novelId, chapter.url)) {
            removeImages(chapter.novelId, chapter.url)
        }
    }
}
