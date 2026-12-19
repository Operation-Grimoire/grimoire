package io.grimoire.app.data.reading

import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.sync.LibraryMirror
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncLimits
import io.grimoire.reading.sync.SyncRecord

/**
 * Resolves the chapter URL to resume a novel on from the latest local reading-history
 * entry and the latest synced [SyncRecord.Resume], preferring whichever is newer.
 */
internal fun resolveResumeChapterUrl(
    sourceId: Long,
    novelUrl: String,
    chapters: List<ChapterEntity>,
    latestHistoryChapterUrl: String?,
    latestHistoryOpenedAt: Long?,
    syncedResume: SyncRecord.Resume?,
): String? {
    val syncedChapterUrl = syncedResume?.let { resume ->
        val wireSource = LibraryMirror.wireSource(sourceId, novelUrl) ?: return@let null
        val novelId = SyncIds.novelId(wireSource, novelUrl)
        if (resume.novelId != novelId) return@let null
        chapters.firstOrNull { chapter ->
            SyncLimits.url(chapter.url) != null && SyncIds.chapterId(novelId, chapter.url) == resume.chapterId
        }?.url
    }
    val syncedAt = syncedResume?.hlc?.wallMillis
    return when {
        syncedChapterUrl != null &&
            (latestHistoryChapterUrl == null || (syncedAt != null && (latestHistoryOpenedAt == null || syncedAt >= latestHistoryOpenedAt))) ->
            syncedChapterUrl
        latestHistoryChapterUrl != null -> latestHistoryChapterUrl
        else -> syncedChapterUrl
    }
}

/**
 * Picks the chapter for the "Continue" action on Novel Detail and the Library tab's
 * continue-reading shortcut.
 *
 * When a resume chapter exists and is unlocked:
 * - If unread, or if read with partial in-chapter progress (`0 < readProgress < 1`), resume it directly.
 * - If already finished (`read` and not mid-chapter), advance to the next unread unlocked chapter after it.
 *
 * Otherwise falls back to the first unread unlocked chapter, else the last unlocked chapter,
 * else the last chapter.
 */
internal fun selectContinueChapter(
    chapters: List<ChapterEntity>,
    resumeChapterUrl: String?,
): ChapterEntity? {
    if (chapters.isEmpty()) return null
    val sorted = chapters.sortedBy { it.chapterNumber }
    val resumeIndex = resumeChapterUrl?.let { url -> sorted.indexOfFirst { it.url == url } } ?: -1
    if (resumeIndex >= 0) {
        val resume = sorted[resumeIndex]
        if (!resume.locked) {
            val midChapter = resume.readProgress > 0f && resume.readProgress < 1f
            if (!resume.read || midChapter) return resume
            sorted.drop(resumeIndex + 1).firstOrNull { !it.read && !it.locked }?.let { return it }
        }
    }
    return sorted.firstOrNull { !it.read && !it.locked }
        ?: sorted.lastOrNull { !it.locked }
        ?: sorted.lastOrNull()
}
