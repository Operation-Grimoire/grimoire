package io.grimoire.app.data.book

import android.net.Uri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.grimoire.app.data.download.ChapterImageStore
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Importing an EPUB on the app's real database: how the book is keyed, and that its file stays. */
@RunWith(AndroidJUnit4::class)
class BookImporterTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "book-importer-test-${UUID.randomUUID()}").apply { mkdirs() }
    private val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
    private val files = BookFileStore(File(root, "books"))
    private val importer = BookImporter(context, database, ChapterImageStore(context), files)

    @After fun cleanup() {
        database.close()
        root.deleteRecursively()
    }

    private fun epub(text: String = "Some words here."): File = File(root, "${UUID.randomUUID()}.epub").also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            fun entry(path: String, content: String) {
                // A fixed time, so that the same text gives the same bytes.
                zip.putNextEntry(ZipEntry(path).apply { time = 0 })
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
            entry("META-INF/container.xml", "<container><rootfiles><rootfile full-path=\"OEBPS/content.opf\"/></rootfiles></container>")
            entry(
                "OEBPS/content.opf",
                """<package><metadata><title>A book</title><creator>Author</creator></metadata><manifest>
                <item id="nav" href="nav.xhtml" properties="nav"/><item id="a" href="Text/ch%2001.xhtml"/><item id="b" href="Text/b.xhtml"/>
                </manifest><spine><itemref idref="a"/><itemref idref="b"/><itemref idref="a"/></spine></package>""",
            )
            entry("OEBPS/nav.xhtml", """<nav epub:type="toc"><a href="Text/ch%2001.xhtml#start">One</a><a href="Text/b.xhtml">Two</a></nav>""")
            entry("OEBPS/Text/ch 01.xhtml", "<html><body><p>$text</p></body></html>")
            entry("OEBPS/Text/b.xhtml", "<html><body><p>The end.</p></body></html>")
        }
    }

    private fun File.sha256() = MessageDigest.getInstance("SHA-256").digest(readBytes()).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun import(file: File): NovelEntity = runBlocking {
        val staged = importer.stage(Uri.fromFile(file)).getOrThrow()
        database.novelDao().getById(importer.commit(staged).getOrThrow().novelId)!!
    }

    private fun staged(): List<File> = File(root, "books/staging").listFiles().orEmpty().toList()

    @Test fun anEpubIsKeyedByItsFileAndTheFileStays() = runBlocking {
        val file = epub()
        val novel = import(file)
        assertEquals("epub:sha256:${file.sha256()}", novel.url)
        assertEquals(LOCAL_SOURCE_ID, novel.sourceId)
        assertTrue(novel.favorite)
        assertEquals(
            listOf("${novel.url}/OEBPS/Text/ch%2001.xhtml#start" to "One", "${novel.url}/OEBPS/Text/b.xhtml" to "Two"),
            database.chapterDao().getChaptersOnce(novel.id).map { it.url to it.name },
        )
        assertArrayEquals(file.readBytes(), files.original(novel.url)?.readBytes())
        assertEquals(emptyList<File>(), staged())
        // Another file is another book.
        assertNotEquals(novel.id, import(epub("Other words.")).id)
    }

    @Test fun theSameFileAgainIsTheSameBookWithItsProgress() = runBlocking {
        val file = epub()
        val first = import(file)
        val second = database.chapterDao().getChaptersOnce(first.id)[1]
        database.openHelper.writableDatabase.execSQL("UPDATE chapters SET read = 1, firstReadAt = 5 WHERE id = ${second.id}")
        // It had left the library; adding it again brings it back.
        database.novelDao().upsert(first.copy(favorite = false, userRating = 8))

        val again = import(file)
        assertEquals(first.id, again.id)
        assertTrue(again.favorite)
        assertEquals(8, again.userRating)
        assertEquals(1, database.novelDao().getAll().size)
        assertEquals(listOf(false to null, true to 5L), database.chapterDao().getChaptersOnce(first.id).map { it.read to it.firstReadAt })
    }

    @Test fun aBookFromBeforeKeysWorksOnAndTakesItsKeyWhenTheFileComesBack() = runBlocking {
        val old = "epub:${UUID.randomUUID()}"
        val id = database.novelDao().upsert(
            NovelEntity(sourceId = LOCAL_SOURCE_ID, url = old, title = "A book", author = "Author", favorite = true, userRating = 9),
        )
        database.chapterDao().insertAll(
            listOf("One" to 3, "Two" to 2).mapIndexed { n, (name, words) ->
                ChapterEntity(
                    novelId = id, url = "$old/$n", name = name, chapterNumber = n + 1f, read = n == 0, readProgress = 0.5f,
                    firstReadAt = if (n == 0) 7 else null, wordCount = words, downloadStatus = 3,
                )
            },
        )
        database.readingHistoryDao().upsert(
            ReadingHistoryEntity(sourcePackage = LOCAL_PKG, novelId = id, novelUrl = old, novelTitle = "A book", chapterUrl = "$old/1", chapterName = "Two", openedAt = 1),
        )
        // Another book, by its words, with the same titles leaves it alone.
        val other = import(epub("Not the same number of words."))
        assertNotEquals(id, other.id)
        assertEquals(old, database.novelDao().getById(id)?.url)

        val file = epub()
        val keyed = import(file)
        assertEquals(id, keyed.id)
        assertEquals("epub:sha256:${file.sha256()}", keyed.url)
        assertEquals(9, keyed.userRating)
        val chapters = database.chapterDao().getChaptersOnce(id)
        assertEquals(listOf(true to 7L, false to null), chapters.map { it.read to it.firstReadAt })
        assertEquals(listOf(0.5f, 0.5f), chapters.map { it.readProgress })
        assertTrue(chapters.all { it.url.startsWith("${keyed.url}/OEBPS/") })
        val history = database.readingHistoryDao().getAll().first().single()
        assertEquals(keyed.url to chapters[1].url, history.novelUrl to history.chapterUrl)
        assertTrue(files.original(keyed.url)!!.isFile)
    }

    @Test fun aBookThatIsNotAddedLeavesNoFile() = runBlocking {
        val file = epub()
        val staged = importer.stage(Uri.fromFile(file)).getOrThrow()
        assertEquals(1, staged().size)
        importer.discard(staged)
        assertEquals(emptyList<File>(), staged())
        assertEquals(null, files.original(staged.url))

        val broken = File(root, "broken.epub").apply { writeText("not a zip") }
        assertTrue(importer.stage(Uri.fromFile(broken)).isFailure)
        assertEquals(emptyList<File>(), staged())
    }
}
