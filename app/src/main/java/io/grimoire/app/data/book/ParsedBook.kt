package io.grimoire.app.data.book

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.chapterWordCount
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** One page within an imported chapter: a paragraph, an embedded illustration or a break between scenes. */
sealed interface BookPage {
    data class Text(val text: String) : BookPage
    /** Read from the book's file only when it is stored: all illustrations of a book may not fit in memory. */
    class Image(private val read: () -> ByteArray) : BookPage {
        @Volatile private var known: String? = null
        val bytes: ByteArray get() = read().also { if (known == null) known = sha256(it) }

        /** SHA-256 of [bytes]. Reads them only when nobody has yet. */
        val hash: String get() = known ?: bytes.let { checkNotNull(known) }
    }
    data object Separator : BookPage
}

/**
 * One chapter extracted from a book: a title and its pages in document order. [href] is
 * where an EPUB holds it, or null for a format with no such places: the target of the
 * first table-of-contents entry for its document, or the document itself when there is
 * none, as `SyncIds.normalizeEpubChapterHref` writes it. It does not depend on how the
 * parser numbers chapters. [file] is the name of that document in the archive. [earlier] is what earlier versions
 * made of the same document, if anything.
 */
data class BookChapter(
    val title: String, val pages: List<BookPage>, val href: String? = null, val earlier: EarlierText? = null, val file: String? = null,
)

/**
 * A chapter of an EPUB as versions up to 1.0.6 stored it. [pages] holds its paragraphs, null for an
 * image, and [places] the page of the chapter's text now at which each of them begins.
 */
class EarlierText(val pages: List<String?>, val places: List<Int>) {
    val words: Int get() = chapterWordCount(pages.mapIndexed { index, text -> NovelPage(index, PageContent.Text(text.orEmpty())) })
}

/** The [file] a book is read from. It may be moved between parsing and storing. */
class BookSource(@Volatile var file: File) {
    /** The bytes of all illustrations read from it so far. */
    internal val read = AtomicLong()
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
     * is [chapters]. Only a book from before keys is compared with it, and it reads the file again.
     */
    val listed: Lazy<List<ListedChapter>?> = lazyOf(null),
    /** Where the illustrations still are. Null for a book without any. */
    val source: BookSource? = null,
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
