package io.grimoire.app.data.book

/** One page within an imported chapter — either a text run or an embedded illustration. */
sealed interface BookPage {
    data class Text(val text: String) : BookPage
    data class Image(val bytes: ByteArray) : BookPage
}

/**
 * One chapter extracted from a book: a title and its pages in document order. [href] is
 * where an EPUB holds it, or null for a format with no such places: the target of the
 * first table-of-contents entry for its document, or the document itself when there is
 * none, as `SyncIds.normalizeEpubChapterHref` writes it. It does not depend on how the
 * parser numbers chapters.
 */
data class BookChapter(val title: String, val pages: List<BookPage>, val href: String? = null)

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
     * The reading order as the file lists it, when it lists a document more than once:
     * the title of each entry and its place in [chapters]. Null when that is [chapters].
     */
    val listed: List<ListedChapter>? = null,
)

data class ListedChapter(val title: String, val chapter: Int)

internal fun bookTitleFromFileName(fileName: String?): String? {
    val name = fileName
        ?.substringAfterLast('/')
        ?.substringAfterLast('\\')
        ?.substringBeforeLast('.')
        ?.trim()
        .orEmpty()
    return name.ifEmpty { null }
}
