package io.grimoire.app.ui.screen.reader

import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.sharesAddressIn
import io.grimoire.app.util.imageUrl
import io.grimoire.reading.LoadedChapter

internal data class ReaderTarget(val index: Int, val readOnly: Boolean)

/** Use the whole book, including locked and unsaved siblings. An address alone cannot pick one of them. */
internal fun readerTarget(chapters: List<ChapterEntity>, url: String, chapterId: Long?): ReaderTarget? {
    val index = chapters.indexOfFirst { it.url == url && (chapterId == null || it.id == chapterId) }
    val chapter = chapters.getOrNull(index) ?: return null
    if (chapterId != null && chapterId <= 0) return null
    val shared = chapter.sharesAddressIn(chapters)
    if (shared && (chapterId == null || chapter.locked)) return null
    return ReaderTarget(index, readOnly = shared)
}

/** No address-based document, storage observation or image (even a remote URL) can enter this page. */
internal fun readOnlyText(chapterId: Long, loaded: LoadedChapter): ReaderContent? {
    val pages = loaded.pages.filter { it.imageUrl == null }
    return androidReaderContent(chapterId, null, loaded.copy(pages = pages))
        .takeIf { it.hasShownContent }
}
