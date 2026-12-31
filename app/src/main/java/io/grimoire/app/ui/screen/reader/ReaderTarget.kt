package io.grimoire.app.ui.screen.reader

import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.sharesAddressIn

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
