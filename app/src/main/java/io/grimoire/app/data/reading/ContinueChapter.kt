package io.grimoire.app.data.reading

import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.sync.LibraryMirror
import io.grimoire.reading.place.ContinueChapter
import io.grimoire.reading.place.ContinueRule
import io.grimoire.reading.place.effectivePlace
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncLimits
import io.grimoire.reading.sync.SyncRecord

/**
 * Resolved resume target for a novel, carrying the chapter URL and the timestamp it was opened.
 */
internal data class ResolvedResume(
    val chapterUrl: String,
    val openedAt: Long?,
    val markedUnreadAt: Long? = null,
    val chapterId: Long? = null,
)

/**
 * Resolves the resume target for a novel from the latest local reading-history entry and the
 * latest synced [SyncRecord.Resume], preferring whichever is newer (breaking ties in favor of
 * the synced resume). When [hasPendingLocalResume] is true, a local resume edit is still queued
 * and takes precedence over [syncedResume] just as the mirror guards local history. When
 * [preferSyncedResume] is true (and [hasPendingLocalResume] is false), [syncedResume] wins even
 * if the local history entry is newer — used when [io.grimoire.reading.place.ResumeRule] adopted
 * a remote resume or suppressed a chapter finished elsewhere.
 */
internal fun resolveResume(
    sourceId: Long,
    novelUrl: String,
    chapters: List<ChapterEntity>,
    latestHistoryChapterUrl: String?,
    latestHistoryOpenedAt: Long?,
    syncedResume: SyncRecord.Resume?,
    hasPendingLocalResume: Boolean = false,
    preferSyncedResume: Boolean = false,
    fallbackSyncedChapterUrl: String? = null,
    fallbackSyncedOpenedAt: Long? = null,
    timing: ContinueTiming = ContinueTiming(),
    latestHistoryChapterId: Long? = null,
): ResolvedResume? {
    val effectiveSyncedResume = syncedResume.takeUnless { hasPendingLocalResume }
    val syncedChapterUrl = effectiveSyncedResume?.let { resume ->
        val wireSource = LibraryMirror.wireSource(sourceId, novelUrl) ?: return@let null
        val novelId = SyncIds.novelId(wireSource, novelUrl)
        if (resume.novelId != novelId) return@let null
        chapters.singleOrNull { chapter ->
            SyncLimits.url(chapter.url) != null && SyncIds.chapterId(novelId, chapter.url) == resume.chapterId
        }?.url
    }
    val syncedAt = effectiveSyncedResume?.hlc?.wallMillis?.minus(timing.serviceOffset)
    // Older mirrors copied a remote timestamp verbatim into History.
    val historyAt = if (latestHistoryChapterUrl == syncedChapterUrl && latestHistoryOpenedAt == effectiveSyncedResume?.hlc?.wallMillis) {
        syncedAt
    } else latestHistoryOpenedAt
    val fallbackUrl = if (syncedChapterUrl == null && preferSyncedResume && !hasPendingLocalResume) {
        fallbackSyncedChapterUrl?.takeIf { url -> chapters.singleOrNull { it.url == url } != null }
    } else null
    return when {
        syncedChapterUrl != null &&
            (preferSyncedResume || latestHistoryChapterUrl == null ||
                (syncedAt != null && (historyAt == null || syncedAt >= historyAt))) ->
            ResolvedResume(syncedChapterUrl, syncedAt, timing.markedAt)
        fallbackUrl != null -> ResolvedResume(fallbackUrl, fallbackSyncedOpenedAt?.minus(timing.serviceOffset), timing.markedAt)
        latestHistoryChapterUrl != null -> ResolvedResume(latestHistoryChapterUrl, historyAt, timing.markedAt, latestHistoryChapterId)
        syncedChapterUrl != null -> ResolvedResume(syncedChapterUrl, syncedAt, timing.markedAt)
        else -> null
    }
}

/**
 * Picks the chapter for the "Continue" action on Novel Detail and the Library tab's
 * continue-reading shortcut, by the rule every Grimoire app shares ([ContinueRule]).
 */
internal fun selectContinueChapter(
    chapters: List<ChapterEntity>,
    resume: ResolvedResume?,
): ChapterEntity? {
    val sorted = chapters.sortedBy { it.chapterNumber }
    val opened = resume?.let { last -> sorted.indexOfFirst { it.url == last.chapterUrl && (last.chapterId == null || last.chapterId == it.id) } }
    val states = sorted.map { ContinueChapter(it.read, it.locked, effectivePlace(it.read, it.readProgress.toDouble()), it.firstReadAt) }
    return ContinueRule.select(states, opened, resume?.openedAt, resume?.markedUnreadAt)?.let(sorted::get)
}

/**
 * Picks the 0-based index in [chapters] (already in reading order) to open when the chapter
 * with [currentChapterId] was finished on another device, using [ContinueRule.afterFinishedElsewhere].
 */
internal fun selectChapterAfterFinishedElsewhere(
    chapters: List<ChapterEntity>,
    currentChapterId: Long,
    resume: ResolvedResume?,
): Int? {
    val current = chapters.indexOfFirst { it.id == currentChapterId }
    if (current < 0) return null
    val resumed = resume?.let { last -> chapters.indexOfFirst { it.url == last.chapterUrl && (last.chapterId == null || last.chapterId == it.id) } }?.takeIf { it >= 0 }
    val states = chapters.map {
        ContinueChapter(it.read, it.locked, effectivePlace(it.read, it.readProgress.toDouble()), it.firstReadAt)
    }
    return ContinueRule.afterFinishedElsewhere(states, current, resumed)
}

/**
 * True when the Novel Detail primary action should say "Continue" rather than "Start":
 * any chapter is read or has partial progress, or a local/synced resume target exists.
 */
internal fun shouldShowContinueLabel(
    chapters: List<ChapterEntity>,
    resume: ResolvedResume?,
): Boolean = resume != null || chapters.any { it.read || effectivePlace(it.read, it.readProgress.toDouble()) > 0.0 }
