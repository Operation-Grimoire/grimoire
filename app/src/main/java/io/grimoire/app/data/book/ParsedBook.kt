package io.grimoire.app.data.book

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.chapterWordCount

/** One page within an imported chapter: a paragraph, an embedded illustration or a break between scenes. */
sealed interface BookPage {
    data class Text(val text: String) : BookPage
    data class Image(val bytes: ByteArray) : BookPage
    data object Separator : BookPage
}

/**
 * One chapter extracted from a book: a title and its pages in document order. [href] is
 * where an EPUB holds it, or null for a format with no such places: the target of the
 * first table-of-contents entry for its document, or the document itself when there is
 * none, as `SyncIds.normalizeEpubChapterHref` writes it. It does not depend on how the
 * parser numbers chapters. [earlier] is what earlier versions made of the same document, if anything.
 */
data class BookChapter(val title: String, val pages: List<BookPage>, val href: String? = null, val earlier: EarlierText? = null)

/**
 * A chapter of an EPUB as versions up to 1.0.6 stored it. [pages] holds its paragraphs, null for an
 * image, and [places] the page of the chapter's text now at which each of them begins.
 */
class EarlierText(val title: String, val pages: List<String?>, val places: List<Int>) {
    val words: Int get() = chapterWordCount(pages.mapIndexed { index, text -> NovelPage(index, PageContent.Text(text.orEmpty())) })
}

/** Cover image bytes plus the file extension to store it under. */
data class BookCover(val bytes: ByteArray, val extension: String)

data class ParsedBook(
    val title: String,
    val author: String?,
    val description: String?,
    val genres: List<String>,
    /** BCP-47 tag, or null when the source format or document does not provide one. */
    val language: String?,
    val cover: BookCover?,
    val chapters: List<BookChapter>,
    /**
     * The reading order as earlier versions stored it, a chapter for each entry: when the file lists
     * a document more than once, or they made a chapter of another set of documents. Null when that
     * is [chapters].
     */
    val listed: List<ListedChapter>? = null,
)

/** [chapter] is its place in [ParsedBook.chapters], or null for one that is no chapter now. [words] is null when they are those of the chapter. */
data class ListedChapter(val title: String, val chapter: Int?, val words: Int? = null)

internal fun bookTitleFromFileName(fileName: String?): String? {
    val name = fileName
        ?.substringAfterLast('/')
        ?.substringAfterLast('\\')
        ?.substringBeforeLast('.')
        ?.trim()
        .orEmpty()
    return name.ifEmpty { null }
}
