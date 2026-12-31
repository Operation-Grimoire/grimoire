package io.grimoire.app.data.book

import io.grimoire.reading.epub.EpubNumbers
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.SyncIds
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** A chapter as an earlier version listed it, by the place of the document in [ParsedBook.chapters], or null for one that is none now. */
internal data class NumberedChapter(val title: String, val chapter: Int?)

/** What the lists [phone] and [computer] of earlier versions mean in a file whose chapters have these [addresses]. */
internal fun numbersOf(addresses: List<String>, phone: List<NumberedChapter>?, computer: List<NumberedChapter>?): EpubNumbers {
    val text = buildJsonObject {
        put("version", 1)
        put("start", "")
        putJsonArray("chapters") { addresses.forEach { add(it) } }
        putJsonArray("lists") {
            for ((app, list) in listOf("phone" to phone, "computer" to computer)) addJsonObject {
                put("app", app)
                if (list == null) put("numbers", null as String?) else putJsonArray("numbers") {
                    for (old in list) addJsonObject {
                        putJsonArray("titles") { add(old.title) }
                        old.chapter?.let { put("chapter", it) }
                    }
                }
            }
        }
    }
    return checkNotNull(EpubNumbers.decode(text.toString()))
}

/** Every title a chapter has, as an earlier version called it and as it is called now. */
internal fun ParsedBook.titles(): List<List<String>> = chapters.mapIndexed { at, chapter ->
    listOf(chapter.title) + readingOrder().filter { it.chapter == at }.map { it.title }
}

/** The addresses of [book], whose file has a hash of its own by what is in it. By default both apps listed it like this one. */
internal fun addressesOf(
    book: ParsedBook, phone: List<NumberedChapter>? = book.readingOrder().map { NumberedChapter(it.title, it.chapter) }, computer: List<NumberedChapter>? = phone,
): SourceAddresses {
    val hash = sha256(book.chapters.joinToString("\n") { "${it.title}\t${it.novelPages()}" }.toByteArray())
    // Every document has a name of its own, as in a file.
    val addresses = book.chapters.indices.map { SyncIds.epubChapterUrl(LocalBooks.novelUrl("epub", hash), "", "c$it.xhtml") }
    return SourceAddresses(addresses, numbersOf(addresses, phone, computer))
}
