package io.grimoire.app.ui.screen.downloads

import androidx.annotation.StringRes
import io.grimoire.app.R
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.download.DownloadProblem
import io.grimoire.app.data.download.canManageDownloads
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.ui.component.ChapterSpan
import io.grimoire.app.ui.component.LogLine
import io.grimoire.app.ui.component.LogList
import io.grimoire.app.ui.component.LogProgress
import io.grimoire.app.ui.component.LogRow
import io.grimoire.app.ui.component.LogSection
import io.grimoire.app.ui.component.chapterSpan

/** The parts of the page, in their order. */
internal enum class DownloadPart(@StringRes val title: Int) {
    DOWNLOADING(R.string.downloads_section_downloading),
    FAILED(R.string.downloads_section_failed),
    DOWNLOADED(R.string.downloads_section_downloaded),
}

/** A chapter in one [part]. One that is downloaded again is in two: what was saved stays readable. */
internal data class DownloadedChapter(
    val novel: NovelEntity,
    val chapter: ChapterEntity,
    val part: DownloadPart,
    private val cause: DownloadProblem? = null,
    private val wholeBook: Boolean = false,
) : LogLine {
    override val ids: List<Long> = listOf(chapter.id)
    override val name: String get() = chapter.name
    override val number: Float get() = chapter.chapterNumber
    override val problem: Int? get() = when {
        part != DownloadPart.FAILED -> null
        chapter.url.isBlank() || novel.url.isBlank() || novel.sourceId < 0 -> R.string.chapter_link_missing
        else -> cause.text
    }
    override val status: Int? get() = when {
        part != DownloadPart.DOWNLOADING -> null
        chapter.downloadStatus in ChapterDownloadStatus.DOWNLOADING_ORDINALS -> R.string.downloads_section_downloading
        else -> R.string.status_queued
    }

    /** Whole books are removed from the book page, never chapter by chapter. */
    val editable: Boolean get() = !wholeBook && canManageDownloads(novel.sourceId)
}

@get:StringRes
internal val DownloadProblem?.text: Int
    get() = when (this) {
        DownloadProblem.SOURCE_MISSING -> R.string.update_issue_source_missing
        DownloadProblem.NO_CONNECTION -> R.string.update_issue_no_connection
        DownloadProblem.BLOCKED -> R.string.update_issue_blocked
        DownloadProblem.NOT_RESPONDING -> R.string.update_issue_not_responding
        DownloadProblem.SHARED_LINK -> R.string.chapter_link_shared
        DownloadProblem.UNREADABLE -> R.string.download_problem_unreadable
        // It failed in an older version, which did not remember why.
        null -> R.string.chapter_download_failed
    }

internal typealias DownloadsList = LogList<DownloadPart, DownloadedChapter>

/**
 * The page: one row per novel in each part it has chapters in. Chapters come sorted by number and
 * keep that order whatever their state, and novels keep their places while downloads run: those
 * downloading are in the order of the queue, which only "Move to top" changes, the others go by
 * title.
 *
 * [started] has the chapters that had their turn since the queue of a novel was last empty.
 */
internal fun downloadsByPart(
    chapters: List<ChapterEntity>,
    novels: Map<Long, NovelEntity>,
    started: Map<Long, Set<Long>>,
    problems: Map<Long, DownloadProblem>,
    wholeBooks: Set<Long> = emptySet(),
): DownloadsList {
    val byNovel = chapters.groupBy { it.novelId }.mapNotNull { (id, own) -> novels[id]?.let { it to own } }
    fun rows(part: DownloadPart, statuses: Set<Int>) = byNovel.mapNotNull { (novel, own) ->
        own.filter { it.downloadStatus in statuses }.takeIf { it.isNotEmpty() }?.let { inPart ->
            downloadRow(part, novel, inPart, runProgress(own, started[novel.id].orEmpty(), inPart.size), problems, novel.id in wholeBooks)
        }
    }
    val byTitle = compareBy<LogRow<DownloadedChapter>> { it.title.lowercase() }
    val byQueue = compareByDescending<LogRow<DownloadedChapter>> { row -> row.lines.maxOf { it.chapter.queueOrder } }
        .thenBy { it.lines.first().novel.id }
    return LogList(
        listOf(
            DownloadPart.DOWNLOADING to rows(DownloadPart.DOWNLOADING, ChapterDownloadStatus.IN_FLIGHT_ORDINALS).sortedWith(byQueue),
            DownloadPart.FAILED to rows(DownloadPart.FAILED, ChapterDownloadStatus.ERROR_ORDINALS).sortedWith(byTitle),
            DownloadPart.DOWNLOADED to rows(DownloadPart.DOWNLOADED, ChapterDownloadStatus.HAS_CONTENT_ORDINALS).sortedWith(byTitle),
        ).filter { (_, rows) -> rows.isNotEmpty() }.map { (part, rows) -> LogSection(part.name, part, rows) },
    )
}

private fun downloadRow(
    part: DownloadPart,
    novel: NovelEntity,
    chapters: List<ChapterEntity>,
    run: LogProgress,
    problems: Map<Long, DownloadProblem>,
    wholeBook: Boolean,
): LogRow<DownloadedChapter> {
    val lines = chapters.map { DownloadedChapter(novel, it, part, problems[it.id], wholeBook) }
    return LogRow(
        key = "${part.name}/${novel.id}",
        title = novel.title,
        coverUrl = novel.thumbnailUrl,
        ids = chapters.map { it.id },
        lines = lines,
        progress = run.takeIf { part == DownloadPart.DOWNLOADING },
        span = when (part) {
            // What is downloading now, or else what waits.
            DownloadPart.DOWNLOADING -> chapterSpan(
                lines.filter { it.chapter.downloadStatus in ChapterDownloadStatus.DOWNLOADING_ORDINALS }.ifEmpty { lines },
            )
            DownloadPart.FAILED -> chapterSpan(lines)
            // How many there are says more than which.
            DownloadPart.DOWNLOADED -> if (lines.size > 1) ChapterSpan.Count(lines.size) else chapterSpan(lines)
        },
    )
}

/** Chapters that failed or were cancelled no longer count, so the last one ends at "12 of 12". */
private fun runProgress(chapters: List<ChapterEntity>, started: Set<Long>, waiting: Int): LogProgress {
    val done = chapters.count { it.id in started && it.downloadStatus == ChapterDownloadStatus.DOWNLOADED.ordinal }
    return LogProgress(done, done + waiting)
}

/**
 * The chapters an action should touch, plus the set of novels they belong to —
 * needed for novel-scoped operations like "Clear failed downloads" and "Move to top".
 */
internal data class SelectionTargets(
    val novelIds: Set<Long>,
    val chapters: List<ChapterEntity>,
    val editableChapters: List<ChapterEntity>,
)

internal fun resolveTargets(downloads: DownloadsList?, selectedChapterIds: Set<Long>): SelectionTargets {
    val lines = downloads?.linesOf(selectedChapterIds).orEmpty()
    return SelectionTargets(
        novelIds = lines.mapTo(mutableSetOf()) { it.novel.id },
        chapters = lines.map { it.chapter },
        editableChapters = lines.filter { it.editable }.map { it.chapter },
    )
}

/** What each action of the selection bar would touch. An empty one is off. */
internal data class DownloadActions(
    val queued: Boolean,
    val cancel: List<ChapterEntity>,
    val retry: List<ChapterEntity>,
    val delete: List<ChapterEntity>,
    val downloadAgain: List<ChapterEntity>,
)

internal fun downloadActions(target: SelectionTargets) = DownloadActions(
    queued = target.chapters.any { it.downloadStatus in ChapterDownloadStatus.QUEUED_ORDINALS },
    cancel = target.chapters.filter { it.downloadStatus in ChapterDownloadStatus.IN_FLIGHT_ORDINALS },
    retry = target.editableChapters.filter { !it.locked && it.downloadStatus in ChapterDownloadStatus.ERROR_ORDINALS },
    delete = target.editableChapters.filter { it.downloadStatus == ChapterDownloadStatus.DOWNLOADED.ordinal },
    downloadAgain = target.editableChapters.filter { it.canDownloadAgain },
)

internal val ChapterEntity.canDownloadAgain: Boolean
    get() = !locked && (
        downloadStatus == ChapterDownloadStatus.DOWNLOADED.ordinal ||
            downloadStatus == ChapterDownloadStatus.REDOWNLOAD_ERROR.ordinal
        )
