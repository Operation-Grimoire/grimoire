package io.grimoire.app.data.library

import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.sync.BookFileProblem
import io.grimoire.app.data.sync.BookTransfer
import io.grimoire.app.data.sync.LOCKER_FILES
import io.grimoire.app.data.sync.LibraryInstall
import io.grimoire.app.data.sync.LockerMarks
import io.grimoire.reading.sync.LocalBookFormat
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncState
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
    private var during: (String) -> Unit = {}

    private val books = ('a'..'e').map { LocalBooks.novelUrl(LocalBookFormat.EPUB.wire, "$it".repeat(64)) }
    private val favorites = MutableStateFlow<List<NovelEntity>?>(
        books.map { NovelEntity(sourceId = LOCAL_SOURCE_ID, url = it, title = "Book", favorite = true) } +
            NovelEntity(sourceId = 7, url = "/n1", title = "Novel", favorite = true) +
            NovelEntity(sourceId = LOCAL_SOURCE_ID, url = "epub:1b4e28ba-2fa1-11d2-883f-0016d3cca427", title = "Older book", favorite = true),
    )
    private val cloud = CloudBooks(favorites, MutableStateFlow(0L), transfers, install.database, { it in files }) { url ->
        asked += url
        during(url)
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

    @Test fun `a source EPUB is marked while only the Book Locker has it`() {
        val id = SyncIds.novelId(7, "/n1")
        val sha = "a".repeat(64)
        install.save(NovelEntity(sourceId = 7, url = "/n1", title = "Novel", favorite = true))
        install.exec(
            "INSERT INTO sync_novels (id, sourceId, url, inLibrary, membershipRevision, overrides, seq, hlc, generation, fileSha256, fileFormat) " +
                "VALUES (?, 7, '/n1', 1, 1, 0, 5, '1', 1, ?, 'epub')",
            id, sha,
        )
        assertEquals(mapOf(id to CLOUD_ONLY), states())

        // It is here: the row names the file, and the file is there.
        install.exec("INSERT INTO novel_files(novelId,sha256,size,format,mediaType,autoUpload,storedAs) SELECT id,?,9,'epub','application/epub+zip',0,'source-1.epub' FROM novels WHERE url='/n1'", sha)
        assertEquals(mapOf(id to CLOUD_ONLY), states())
        files += "source-1.epub"
        assertEquals(emptyMap<String, Any>(), states())
        install.exec("DELETE FROM novel_files")
        assertEquals(mapOf(id to CLOUD_ONLY), states())

        // Removed from the Book Locker, and the sync that says so has not come yet.
        install.sync { saveState(SyncState("owner", "device")) }
        install.exec(LOCKER_FILES)
        install.exec("INSERT INTO book_locker_files(account,novelId,state,deletedThrough) VALUES('owner',?,'local',5)", id)
        assertEquals(emptyMap<String, Any>(), states())
        // A file that another device sent after that counts again.
        install.exec("UPDATE sync_novels SET seq=6 WHERE id=?", id)
        assertEquals(mapOf(id to CLOUD_ONLY), states())
    }

    @Test fun `several books are downloaded and the first problem is told`() = runBlocking {
        assertNull(cloud.download(books))
        assertEquals(books, asked)

        // What is here now is not asked for again.
        asked.clear()
        assertNull(cloud.download(books))
        assertEquals(emptyList<String>(), asked)
        files.clear()

        // One on its way by itself is theirs now, and so is how it ends. One that another tap waits for goes on.
        transfers.value = mapOf(books[2] to BookTransfer.Downloading)
        failures[books[2]] = BookFileProblem.DAMAGED
        assertEquals(BookFileProblem.DAMAGED, cloud.download(listOf(books[2])))
        transfers.value = mapOf(books[2] to BookTransfer.Downloading)
        failures[books[2]] = null
        assertNull(cloud.download(listOf(books[2])))
        failures.clear()

        files.clear()
        asked.clear()
        failures += mapOf(books[1] to BookFileProblem.NOT_FOUND, books[3] to BookFileProblem.UNAVAILABLE)
        transfers.value = mapOf(books[0] to BookTransfer.Downloading)
        assertEquals(BookFileProblem.NOT_FOUND, cloud.download(books))
        // One book that is gone does not stop the others; a Book Locker that does not answer does. One that is on its
        // way by itself is asked for too, so that it no longer waits for a free network.
        assertEquals(books.subList(0, 4), asked)

        // Signed out: no reason is kept for the book.
        failures[books[4]] = null
        assertEquals(BookFileProblem.FAILED, cloud.download(listOf(books[4])))
    }

    private fun delete(url: String) =
        LockerMarks.deleted(install.database.sql, LocalBooks.parse(url)!!.novelId, here = "a".repeat(64), known = true)

    /** The list is that of the tap. What happens to a book before its turn is newer than the tap. */
    @Test fun `a book that came or was deleted since the tap is left alone`() = runBlocking {
        delete(books[0])
        during = { url ->
            if (url == books[0]) {
                delete(books[1])
                files += books[2]
            }
        }
        assertNull(cloud.download(books.take(4)))
        assertEquals("The tap ends a deletion from before it", listOf(books[0], books[3]), asked)
    }

    /** Text without its file, from an earlier version. Only the page of that book replaces it. */
    @Test fun `text that can be read is not replaced with several books`() = runBlocking {
        for ((url, hasText) in listOf("/n1" to true, "/n2" to false)) {
            val novel = install.save(NovelEntity(sourceId = 7, url = url, title = "Novel", favorite = true))
            install.exec(
                "INSERT INTO sync_novels (id, sourceId, url, inLibrary, membershipRevision, overrides, seq, hlc, generation, fileSha256, fileFormat) " +
                    "VALUES (?, 7, ?, 1, 1, 0, 5, '1', 1, ?, 'epub')",
                SyncIds.novelId(7, url), url, "a".repeat(64),
            )
            val chapter = install.save(ChapterEntity(novelId = novel, name = "One", url = "$url/1"))
            if (hasText) install.exec("INSERT INTO chapter_content(chapterId,content) VALUES(?,'text')", chapter)
        }
        assertNull(cloud.download(listOf(SyncIds.novelId(7, "/n1"), SyncIds.novelId(7, "/n2"))))
        assertEquals(listOf(SyncIds.novelId(7, "/n2")), asked)
    }
}
