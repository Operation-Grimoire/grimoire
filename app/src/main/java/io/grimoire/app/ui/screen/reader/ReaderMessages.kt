package io.grimoire.app.ui.screen.reader

import androidx.annotation.StringRes
import io.grimoire.app.R
import io.grimoire.app.util.ConnectionFailure
import io.grimoire.app.util.connectionFailure
import io.grimoire.reading.ChapterLoadException
import io.grimoire.reading.ChapterLoadFailure
import io.grimoire.reading.anchor.CheckpointNotice

/** Why a chapter is not on the page, in words for the reader. The exception goes to the log. */
internal enum class ReaderLoadError(
    @StringRes val message: Int,
    @StringRes val title: Int? = null,
) {
    OFFLINE(
        message = R.string.reader_offline_not_downloaded_body,
        title = R.string.reader_offline_not_downloaded_title,
    ),
    TIMEOUT(R.string.reader_error_timeout),
    CHAPTER_MISSING(R.string.error_chapter_not_found),
    NO_SAVED_TEXT(R.string.reader_no_saved_text),
    SOURCE_MISSING(R.string.error_source_not_available),
    NO_TEXT(R.string.error_no_readable_pages),
    /** The place in the chapter before this one is still unsaved, and loading would lose it. */
    POSITION_UNSAVED(R.string.reader_position_save_error),
    FAILED(R.string.reader_error_load),
}

/** Opening the website cannot help when the phone is offline or the chapter no longer exists. */
internal fun ReaderLoadError.showsWebViewAction(): Boolean =
    this != ReaderLoadError.CHAPTER_MISSING && this != ReaderLoadError.OFFLINE

internal class PositionUnsavedException : Exception("An earlier reading position is not saved yet")

/**
 * [offline] tells that the chapter is not on the device and the phone has no connection. It needs one before
 * anything else, so then that is the reason, whatever failed first. With a connection, a website that cannot be
 * reached is a chapter that did not load.
 */
internal fun readerLoadError(failure: Throwable, offline: Boolean = false): ReaderLoadError = when {
    failure is PositionUnsavedException -> ReaderLoadError.POSITION_UNSAVED
    failure is ChapterLoadException && failure.reason == ChapterLoadFailure.PAGES_UNSUPPORTED -> ReaderLoadError.NO_TEXT
    offline || failure is ChapterLoadException && failure.reason == ChapterLoadFailure.OFFLINE -> ReaderLoadError.OFFLINE
    failure is ChapterLoadException && failure.reason == ChapterLoadFailure.SOURCE_UNAVAILABLE -> ReaderLoadError.SOURCE_MISSING
    else -> when (failure.connectionFailure()) {
        ConnectionFailure.TIMEOUT -> ReaderLoadError.TIMEOUT
        ConnectionFailure.OFFLINE, null -> ReaderLoadError.FAILED
    }
}

/** What the reader is told about the place a chapter opened at. */
internal enum class ReaderPositionMessage(@StringRes val message: Int) {
    LOST(R.string.reader_position_lost),
    EMPTY(R.string.reader_position_empty),
    /** The stored chapter is another one than the page shows, so no place in it can be saved. */
    RELOAD(R.string.reader_position_reload),
}

/** Null where the place was found: there is nothing to do about it, so nothing is said. */
internal fun readerPositionMessage(notice: CheckpointNotice): ReaderPositionMessage? = when (notice) {
    CheckpointNotice.LEGACY, CheckpointNotice.RELOCATED, CheckpointNotice.COARSE, CheckpointNotice.HIDDEN -> null
    CheckpointNotice.CHANGED, CheckpointNotice.INVALID, CheckpointNotice.UNSUPPORTED, CheckpointNotice.IDENTITY ->
        ReaderPositionMessage.LOST
    CheckpointNotice.EMPTY -> ReaderPositionMessage.EMPTY
    CheckpointNotice.RELOAD -> ReaderPositionMessage.RELOAD
}

private val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

/** The page of a chapter on its website. Null for one that has none, such as a chapter of an imported book. */
internal fun chapterWebUrl(chapterUrl: String, baseUrl: String?): String? {
    val address = if (SCHEME.containsMatchIn(chapterUrl)) chapterUrl else baseUrl.orEmpty() + chapterUrl
    return address.takeIf { it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true) }
}

internal fun retryReaderLoad(error: ReaderLoadError?, reopen: () -> Unit, reloadPages: () -> Unit) {
    if (error == ReaderLoadError.CHAPTER_MISSING) reopen() else reloadPages()
}
