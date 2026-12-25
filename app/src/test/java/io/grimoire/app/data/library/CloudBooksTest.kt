package io.grimoire.app.data.library

import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.sync.BookFileProblem
import io.grimoire.app.data.sync.BookTransfer
import io.grimoire.app.data.sync.LibraryInstall
import io.grimoire.reading.sync.LocalBookFormat
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.ui.library.CloudBookState.CLOUD_ONLY
import io.grimoire.ui.library.CloudBookState.DOWNLOADING
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Random

/** Which books the library marks as being in the cloud only, and downloading several of them. */
class CloudBooksTest {
    private val install = LibraryInstall(StandInService(), Random(1), Random(2))
    private val transfers = MutableStateFlow<Map<String, BookTransfer>>(emptyMap())
    private val files = mutableSetOf<String>()
    private val failures = mutableMapOf<String, BookFileProblem?>()
    private val asked = mutableListOf<String>()

    private val books = ('a'..'e').map { LocalBooks.novelUrl(LocalBookFormat.EPUB.wire, "$it".repeat(64)) }
    private val favorites = MutableStateFlow<List<NovelEntity>?>(
        books.map { NovelEntity(sourceId = LOCAL_SOURCE_ID, url = it, title = "Book", favorite = true) } +
            NovelEntity(sourceId = 7, url = "/n1", title = "Novel", favorite = true) +
            NovelEntity(sourceId = LOCAL_SOURCE_ID, url = "epub:1b4e28ba-2fa1-11d2-883f-0016d3cca427", title = "Older book", favorite = true),
    )
    private val cloud = CloudBooks(favorites, MutableStateFlow(0L), transfers, install.database, { it in files }) { url ->
        asked += url
        if (url in failures) {
            failures[url]?.let { transfers.value += url to BookTransfer.Failed(it, upload = false) }
            false
        } else {
            files += url
            true
        }
    }

    private fun states() = runBlocking { cloud.states.first() }

    /** The account's record of the book, with [sha256] as the file the Book Locker holds. */
    private fun stored(url: String, sha256: String?) = install.exec(
        "INSERT INTO sync_novels (id, sourceId, url, inLibrary, membershipRevision, overrides, seq, hlc, generation, fileSha256) " +
            "VALUES (?, -1, ?, 1, 1, 0, 1, '1', 1, ?)",
        LocalBooks.parse(url)!!.novelId, url, sha256,
    )

    @Test fun `only a book whose file is in the Book Locker and not here is marked`() {
        stored(books[0], "a".repeat(64))
        stored(books[1], "b".repeat(64))
        stored(books[2], null)
        files += books[1]
        // books[3] is not in the account at all.
        assertEquals(mapOf(books[0] to CLOUD_ONLY), states())

        // The file is in place before its chapters are.
        files += books[0]
        transfers.value = mapOf(books[0] to BookTransfer.Downloading, books[1] to BookTransfer.Uploading)
        assertEquals(mapOf(books[0] to DOWNLOADING), states())
        transfers.value = emptyMap()
        assertEquals(emptyMap<String, Any>(), states())
    }

    @Test fun `several books are downloaded and the first problem is told`() = runBlocking {
        assertNull(cloud.download(books))
        assertEquals(books, asked)

        asked.clear()
        failures += mapOf(books[1] to BookFileProblem.NOT_FOUND, books[3] to BookFileProblem.UNAVAILABLE)
        transfers.value = mapOf(books[0] to BookTransfer.Downloading)
        assertEquals(BookFileProblem.NOT_FOUND, cloud.download(books))
        // One book that is gone does not stop the others; a Book Locker that does not answer does.
        assertEquals(books.subList(1, 4), asked)

        // Signed out: no reason is kept for the book.
        failures[books[4]] = null
        assertEquals(BookFileProblem.FAILED, cloud.download(listOf(books[4])))
    }
}
