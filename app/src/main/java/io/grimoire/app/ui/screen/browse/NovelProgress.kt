package io.grimoire.app.ui.screen.browse

import io.grimoire.app.R
import io.grimoire.app.data.sync.BookFileView
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import androidx.annotation.StringRes

/** What of a novel is saved on this device, in the few words the novel page has room for. */
internal sealed interface DownloadSummary {
    data object Nothing : DownloadSummary

    /** [count] chapters are downloading or wait for their turn. */
    data class Downloading(val count: Int) : DownloadSummary
    data class Some(val count: Int) : DownloadSummary
    data object All : DownloadSummary
}

/** Locked chapters can't be downloaded, so they don't keep a novel from being all downloaded. */
internal fun downloadSummary(chapters: List<ChapterEntity>): DownloadSummary {
    val downloading = chapters.count { it.downloadStatus in ChapterDownloadStatus.IN_FLIGHT_ORDINALS }
    if (downloading > 0) return DownloadSummary.Downloading(downloading)
    val (saved, missing) = chapters.partition { it.downloadStatus in ChapterDownloadStatus.HAS_CONTENT_ORDINALS }
    return when {
        saved.isEmpty() -> DownloadSummary.Nothing
        missing.all { it.locked } -> DownloadSummary.All
        else -> DownloadSummary.Some(saved.size)
    }
}

/** The text of the main button. [chapter] fills in the chapter, for the texts that name one. */
internal data class ReadButtonLabel(@param:StringRes val text: Int, val chapter: String? = null)

/**
 * The main button names its chapter: by number, else by name, else not at all. An imported book
 * numbers its chapters by position, covers and prefaces too, so with [fromBook] that number is not used.
 */
internal fun readButtonLabel(chapter: ChapterEntity, continuing: Boolean, fromBook: Boolean): ReadButtonLabel {
    val number = if (fromBook) 0f else chapter.chapterNumber
    val name = chapter.name.trim()
    return when {
        number > 0f -> ReadButtonLabel(
            if (continuing) R.string.novel_continue_chapter else R.string.novel_start_chapter,
            if (number % 1f == 0f) number.toInt().toString() else number.toString(),
        )
        name.isNotEmpty() -> ReadButtonLabel(if (continuing) R.string.novel_continue_named else R.string.novel_start_named, name)
        else -> ReadButtonLabel(if (continuing) R.string.novel_continue else R.string.novel_start)
    }
}


/** Offline attempts retain the same action, with the error on the existing card.
 * Without a copy or an installed source the header opens the missing-source dialog. */
internal enum class SourceBookAction { READ, RESTORE, FETCH, DOWNLOAD, FIND_SOURCE }

internal fun sourceBookAction(
    readable: Boolean, file: BookFileView?, installed: Boolean, favorite: Boolean, damagedEdition: String? = null,
): SourceBookAction = when {
    readable -> SourceBookAction.READ
    file?.local == true && damagedEdition != null && file.localHash == damagedEdition ->
        if (installed) SourceBookAction.DOWNLOAD else SourceBookAction.FIND_SOURCE
    file?.local == true -> SourceBookAction.RESTORE
    favorite && file?.cloudOnly == true && file.syncing -> SourceBookAction.FETCH
    installed -> SourceBookAction.DOWNLOAD
    else -> SourceBookAction.FIND_SOURCE
}

/** Whether the overflow menu offers to get the book again: its source is [installed] and its file is here. */
internal fun canRedownloadBook(file: BookFileView?, installed: Boolean): Boolean = installed && file?.local == true

/** Whether the page has the download of the book itself. For a file that is here the menu starts
 * it, and the page shows only how it goes. */
internal fun showEpubDownload(
    action: SourceBookAction?, file: BookFileView?, installed: Boolean, showBookLocker: Boolean, state: BookDownloadState,
): Boolean = action == SourceBookAction.DOWNLOAD ||
    installed && action == SourceBookAction.READ && !showBookLocker ||
    canRedownloadBook(file, installed) && (state is BookDownloadState.Downloading || state is BookDownloadState.Error)

/** Before a first download the resume label can arrive ahead of all the chapters. */
internal fun cloudReadLabel(view: BookFileView): ReadButtonLabel {
    val number = view.resumeNumber?.takeIf { it > 0 }
    return when {
        number != null -> ReadButtonLabel(
            R.string.novel_continue_chapter,
            if (number % 1.0 == 0.0) number.toInt().toString() else number.toString(),
        )
        !view.resumeTitle.isNullOrBlank() -> ReadButtonLabel(R.string.novel_continue_named, view.resumeTitle)
        view.hasResume -> ReadButtonLabel(R.string.novel_continue)
        else -> ReadButtonLabel(R.string.novel_start)
    }
}
