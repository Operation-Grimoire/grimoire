package io.grimoire.app.data.epub

import io.grimoire.app.data.book.BookChapter
import io.grimoire.app.data.book.BookCover
import io.grimoire.app.data.book.BookImportFailure
import io.grimoire.app.data.book.BookPage
import io.grimoire.app.data.book.BookParser
import io.grimoire.app.data.book.BookSource
import io.grimoire.app.data.book.EarlierText
import io.grimoire.app.data.book.ListedChapter
import io.grimoire.app.data.book.ParsedBook
import io.grimoire.app.data.book.UnreadableBookException
import io.grimoire.app.data.book.bookTitleFromFileName
import io.grimoire.reading.epub.EpubArchive
import io.grimoire.reading.epub.EpubBlock
import io.grimoire.reading.epub.EpubBook
import io.grimoire.reading.epub.EpubChapter
import io.grimoire.reading.epub.EpubDocument
import io.grimoire.reading.epub.EpubLimits
import io.grimoire.reading.epub.NumberedEpubLists
import io.grimoire.reading.epub.NumberingApp
import io.grimoire.reading.epub.TooLargeEpubException
import io.grimoire.reading.epub.UnreadableEpubException
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.EOFException
import java.io.File
import java.util.zip.ZipException

/**
 * Reads the chapters of an EPUB by the one rule for all apps, [EpubBook] (docs/epub-chapters.md), and here only what
 * the app shows of the book itself.
 */
object EpubParser : BookParser {

    override fun parse(file: File, originalName: String?): ParsedBook = parse(file, originalName, EpubLimits())

    internal fun parse(file: File, originalName: String?, limits: EpubLimits): ParsedBook = reading {
        EpubArchive(file, limits).use { archive ->
            val book = EpubBook(archive)
            val source = BookSource(file)
            // Two documents have one place only in a book that is wrong: the first keeps it, as sync could not tell them apart.
            val chapters = book.chapters { chapterOf(book, it, source, limits) }.distinctBy { it.href }
            if (chapters.isEmpty()) throw UnreadableBookException(BookImportFailure.NO_TEXT, "EPUB without readable chapters")
            val opf = book.packageDocument
            fun texts(tag: String) = opf.getElementsByTag("dc:$tag") + opf.getElementsByTag(tag)
            ParsedBook(
                title = opf.firstText("dc:title", "title").orEmpty()
                    .ifBlank { bookTitleFromFileName(originalName) ?: file.nameWithoutExtension }.trim(),
                author = opf.firstText("dc:creator", "creator")?.trim()?.takeIf { it.isNotEmpty() },
                description = opf.firstText("dc:description", "description")?.trim()?.takeIf { it.isNotEmpty() },
                genres = texts("subject").map { it.text().trim() }.filter { it.isNotEmpty() }.distinct(),
                language = opf.firstText("dc:language", "language")?.trim()?.takeIf { it.isNotEmpty() },
                cover = cover(archive, book),
                chapters = chapters,
                listed = lazy { reading { listedBefore(source.file, chapters, limits) } },
                source = source,
            )
        }
    }

    private fun chapterOf(book: EpubBook, chapter: EpubChapter, source: BookSource, limits: EpubLimits): BookChapter {
        fun image(element: Element) = EpubDocument.imageAddress(element)?.let { book.file(chapter.file, it) }
        val pages = chapter.text.blocks.map { block ->
            when (block) {
                is EpubBlock.Text -> BookPage.Text(block.text)
                is EpubBlock.Image -> checkNotNull(image(block.element)).let { name -> BookPage.Image { readImage(source, name, limits) } }
                EpubBlock.Separator -> BookPage.Separator
            }
        }
        val known = chapter.text.blocks.mapNotNull { (it as? EpubBlock.Text)?.text }.associateWith { it }
        val earlier = earlierText(chapter.document.body, known, { image(it) != null }) { chapter.text.startOf(it) }
        return BookChapter(chapter.title, pages, chapter.href, earlier, chapter.file)
    }

    /** The list versions before the shared rule made of [file], and how many words version 1.0.6 found in each. */
    private fun listedBefore(file: File, chapters: List<BookChapter>, limits: EpubLimits): List<ListedChapter>? {
        val numbered = NumberedEpubLists.of(file, NumberingApp.PHONE) ?: return null
        val places = chapters.withIndex().associate { (index, chapter) -> chapter.file to index }
        return EpubArchive(file, limits).use { archive ->
            val book = EpubBook(archive)
            numbered.map { old ->
                val at = places[old.file]
                // They made a chapter of some documents that show nothing.
                val earlier: EarlierText? = if (at != null) chapters[at].earlier else {
                    earlierText(EpubDocument(archive.read(old.file)).body, hasImage = { image ->
                        EpubDocument.imageAddress(image)?.let { book.file(old.file, it) } != null
                    }) { 0 }
                }
                ListedChapter(old.titles.first(), at, earlier?.words)
            }
        }
    }

    /** All pictures that are read of a book count together, by what they really hold. */
    private fun readImage(source: BookSource, name: String, limits: EpubLimits): ByteArray = reading {
        EpubArchive(source.file, limits).use { it.readImage(name) }.also {
            if (source.read.addAndGet(it.size.toLong()) > limits.book) throw TooLargeEpubException("the book")
        }
    }

    /** EPUB3 `properties="cover-image"`, else EPUB2 `<meta name="cover">`, else any image whose id mentions "cover". A book is read without one that is damaged. */
    private fun cover(archive: EpubArchive, book: EpubBook): BookCover? {
        val opf = book.packageDocument
        val items = opf.firstByLocal("manifest")?.childrenByLocal("item").orEmpty()
        val item = items.firstOrNull { "cover-image" in it.attr("properties") }
            ?: opf.allElements.firstOrNull { it.local().equals("meta", ignoreCase = true) && it.attr("name") == "cover" }
                ?.attr("content")?.let { id -> items.lastOrNull { it.attr("id") == id } }
            ?: items.firstOrNull { it.attr("id").contains("cover", ignoreCase = true) && it.attr("media-type").startsWith("image/") }
        val href = item?.attr("href") ?: return null
        val name = book.file(book.packageFile, href) ?: return null
        return try {
            BookCover(archive.readImage(name), imageExtension(href))
        } catch (_: TooLargeEpubException) {
            null
        } catch (_: EOFException) {
            null
        } catch (_: ZipException) {
            null
        }
    }

    private inline fun <T> reading(block: () -> T): T = try {
        block()
    } catch (failure: TooLargeEpubException) {
        throw UnreadableBookException(BookImportFailure.ADD_FAILED, failure.message.orEmpty())
    } catch (failure: UnreadableEpubException) {
        throw UnreadableBookException(BookImportFailure.INVALID_EPUB, failure.message.orEmpty())
    }

    /** The name of a file made for the image at [href] ends with this: an address can hold anything after its last dot. */
    internal fun imageExtension(href: String): String =
        href.substringBefore('#').substringBefore('?').substringAfterLast('/').substringAfterLast('\\')
            .substringAfterLast('.', "").lowercase().takeIf { it.length in 1..5 && it.all { c -> c in 'a'..'z' || c in '0'..'9' } } ?: "jpg"

    private fun Document.firstText(vararg tags: String): String? {
        for (t in tags) {
            val el = getElementsByTag(t).firstOrNull { it.text().isNotBlank() }
            if (el != null) return el.text()
        }
        return null
    }

    /** Element tag name without its XML namespace prefix (`opf:item` -> `item`). */
    private fun Element.local(): String = tagName().substringAfterLast(':')

    /** First element in the tree whose local name is [name] (prefix-insensitive). */
    private fun Element.firstByLocal(name: String): Element? =
        getAllElements().firstOrNull { it.local().equals(name, ignoreCase = true) }

    /** Direct children whose local name is [name] (prefix-insensitive). */
    private fun Element.childrenByLocal(name: String): List<Element> =
        children().filter { it.local().equals(name, ignoreCase = true) }
}
