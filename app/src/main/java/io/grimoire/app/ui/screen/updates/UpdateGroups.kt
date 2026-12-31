package io.grimoire.app.ui.screen.updates

import io.grimoire.app.R
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.LibraryUpdateEntity
import io.grimoire.app.ui.component.LogLine
import io.grimoire.app.ui.component.LogList
import io.grimoire.app.ui.component.LogProgress
import io.grimoire.app.ui.component.LogRow
import io.grimoire.app.ui.component.daySections
import java.time.LocalDate
import java.time.ZoneId

/**
 * A chapter that updates found on one day, with what is true of it now: the log only knows what
 * was true then. Found twice, as when it was locked first, it still is one chapter with two
 * [entries], newest first. [chapter] is null when a later refresh dropped it.
 */
internal data class FoundChapter(val entries: List<LibraryUpdateEntity>, val chapter: ChapterEntity?) : LogLine {
    val entry: LibraryUpdateEntity get() = entries.first()
    override val ids: List<Long> = entries.map { it.id }
    override val name: String get() = entry.chapterName
    override val number: Float get() = entry.chapterNumber
    override val time: Long get() = entry.foundAt
    override val unread: Boolean get() = chapter?.read == false
    override val read: Boolean get() = chapter?.read == true
    override val tag: Int? get() = if (entries.any { it.unlockedFromLocked }) R.string.updates_unlocked else null
    val locked: Boolean get() = chapter?.locked ?: entry.locked

    /** Chapters of an imported book are not downloaded from anywhere. */
    val canDownload: Boolean get() = chapter != null && entry.sourcePackage != LOCAL_PKG
}

internal typealias UpdatesList = LogList<LocalDate, FoundChapter>

/** Everything the page lists. [notified] is null if no novel has notifications on. */
internal class UpdatesLog(val all: UpdatesList, val notified: UpdatesList?, val newest: Long?, val includesHidden: Boolean)

/** One row per novel per day, newest first, with its chapters in reading order. */
internal fun updatesByDay(
    entries: List<LibraryUpdateEntity>,
    chapters: Map<Long, ChapterEntity>,
    zone: ZoneId,
): UpdatesList = LogList(
    daySections(entries, zone, { it.foundAt }, { it.novelId.toString() }) { key, found ->
        val latest = found.first()
        LogRow(
            key = key,
            title = latest.novelTitle,
            coverUrl = latest.novelThumbnailUrl,
            ids = found.map { it.id },
            lines = found.groupBy { it.chapterId ?: -it.id }
                .map { (id, same) ->
                    FoundChapter(same, chapters[id]?.takeIf { it.novelId == latest.novelId && it.url == same.first().chapterUrl })
                }
                .sortedBy { it.number },
            time = latest.foundAt,
        )
    },
)

/** What the end of a row with several chapters shows. */
internal sealed interface GroupDownload {
    /** Nothing can be done, and nothing is known. */
    data object None : GroupDownload

    /** Every chapter is saved. */
    data object Done : GroupDownload

    /** Whatever is missing is locked. */
    data object Locked : GroupDownload

    data class Running(val progress: LogProgress, val chapters: List<ChapterEntity>) : GroupDownload

    /** [chapters] are missing and can be downloaded. Some may have [failed] before. */
    data class Missing(val chapters: List<ChapterEntity>, val failed: Boolean) : GroupDownload
}

internal fun groupDownload(lines: List<FoundChapter>): GroupDownload {
    val known = lines.mapNotNull { it.chapter }
    val saved = known.count { it.downloadStatus in ChapterDownloadStatus.HAS_CONTENT_ORDINALS }
    if (lines.any { !it.canDownload }) return if (saved == lines.size) GroupDownload.Done else GroupDownload.None
    val running = known.filter { it.downloadStatus in ChapterDownloadStatus.IN_FLIGHT_ORDINALS }
    if (running.isNotEmpty()) {
        // A saved chapter that is downloaded again is not done yet.
        val done = known.count { it.downloadStatus in ChapterDownloadStatus.HAS_CONTENT_ORDINALS && it !in running }
        return GroupDownload.Running(LogProgress(done, done + running.size), running)
    }
    val missing = known.filter { !it.locked && it.downloadStatus !in ChapterDownloadStatus.HAS_CONTENT_ORDINALS }
    return when {
        saved == lines.size -> GroupDownload.Done
        missing.isNotEmpty() ->
            GroupDownload.Missing(missing, failed = missing.any { it.downloadStatus == ChapterDownloadStatus.ERROR.ordinal })
        lines.any { it.locked } -> GroupDownload.Locked
        else -> GroupDownload.None
    }
}
