package io.grimoire.app.data.reading

import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.sync.LibraryMirror
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncLimits
import io.grimoire.reading.sync.SyncRecord

/**
 * Resolved resume target for a novel, carrying the chapter URL and the timestamp it was opened.
 */
internal data class ResolvedResume(
    val chapterUrl: String,
    val openedAt: Long?,
)

/**
 * Margin above [ChapterEntity.firstReadAt] required to treat a reopen of a completed chapter as
 * a genuine reread rather than partial progress left behind when a chapter is marked read
 * (completion timestamps are floored to whole seconds).
 */
internal const val REREAD_AFTER_COMPLETION_MS = 1_000L

/**
 * Resolves the resume target for a novel from the latest local reading-history entry and the
 * latest synced [SyncRecord.Resume], preferring whichever is newer (breaking ties in favor of
 * the synced resume). When [hasPendingLocalResume] is true, a local resume edit is still queued
 * and takes precedence over [syncedResume] just as the mirror guards local history.
 */
internal fun resolveResume(
    sourceId: Long,
    novelUrl: String,
    chapters: List<ChapterEntity>,
    latestHistoryChapterUrl: String?,
    latestHistoryOpenedAt: Long?,
    syncedResume: SyncRecord.Resume?,
    hasPendingLocalResume: Boolean = false,
): ResolvedResume? {
    val effectiveSyncedResume = syncedResume.takeUnless { hasPendingLocalResume }
    val syncedChapterUrl = effectiveSyncedResume?.let { resume ->
        val wireSource = LibraryMirror.wireSource(sourceId, novelUrl) ?: return@let null
        val novelId = SyncIds.novelId(wireSource, novelUrl)
        if (resume.novelId != novelId) return@let null
        chapters.firstOrNull { chapter ->
            SyncLimits.url(chapter.url) != null && SyncIds.chapterId(novelId, chapter.url) == resume.chapterId
        }?.url
    }
    val syncedAt = effectiveSyncedResume?.hlc?.wallMillis
    return when {
        syncedChapterUrl != null &&
            (latestHistoryChapterUrl == null || (syncedAt != null && (latestHistoryOpenedAt == null || syncedAt >= latestHistoryOpenedAt))) ->
            ResolvedResume(syncedChapterUrl, syncedAt)
        latestHistoryChapterUrl != null -> ResolvedResume(latestHistoryChapterUrl, latestHistoryOpenedAt)
        syncedChapterUrl != null -> ResolvedResume(syncedChapterUrl, syncedAt)
        else -> null
    }
}

/**
 * Picks the chapter for the "Continue" action on Novel Detail and the Library tab's
 * continue-reading shortcut.
 *
 * When a resume chapter exists and is unlocked:
 * - If unread, resume it directly.
 * - If already read, resume it only when it is a genuine reread reopened after completion
 *   (`openedAt >= firstReadAt + REREAD_AFTER_COMPLETION_MS`) with partial progress (`0 < readProgress < 1`).
 * - Otherwise (finished or explicitly marked read), advance to the next unread unlocked chapter after it.
 *
 * Falls back to the first unread unlocked chapter, else the last unlocked chapter,
 * else the last chapter.
 */
internal fun selectContinueChapter(
    chapters: List<ChapterEntity>,
    resume: ResolvedResume?,
): ChapterEntity? {
    if (chapters.isEmpty()) return null
    val sorted = chapters.sortedBy { it.chapterNumber }
    val resumeIndex = resume?.chapterUrl?.let { url -> sorted.indexOfFirst { it.url == url } } ?: -1
    if (resumeIndex >= 0) {
        val target = sorted[resumeIndex]
        if (!target.locked) {
            if (!target.read) return target
            val firstReadAt = target.firstReadAt
            val openedAt = resume?.openedAt
            val rereadInProgress = firstReadAt != null &&
                openedAt != null &&
                openedAt >= firstReadAt + REREAD_AFTER_COMPLETION_MS &&
                target.readProgress > 0f &&
                target.readProgress < 1f
            if (rereadInProgress) return target
            sorted.drop(resumeIndex + 1).firstOrNull { !it.read && !it.locked }?.let { return it }
        }
    }
    return sorted.firstOrNull { !it.read && !it.locked }
        ?: sorted.lastOrNull { !it.locked }
        ?: sorted.lastOrNull()
}

/**
 * True when the Novel Detail primary action should say "Continue" rather than "Start":
 * any chapter is read or has partial progress, or a local/synced resume target exists.
 */
internal fun shouldShowContinueLabel(
    chapters: List<ChapterEntity>,
    resume: ResolvedResume?,
): Boolean = resume != null || chapters.any { it.read || it.readProgress > 0f }
