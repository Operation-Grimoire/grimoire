package io.grimoire.app.data.book

import android.net.Uri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.data.download.ChapterImageStore
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.DOWNLOAD_SCHEMA_CALLBACK
import io.grimoire.app.data.local.entity.BrowsingHistoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import io.grimoire.app.data.local.entity.decodeChapterContent
import io.grimoire.app.data.local.entity.encodeChapterContent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    private val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).addCallback(DOWNLOAD_SCHEMA_CALLBACK).build()
    private val files = BookFileStore(File(root, "books"))
    private val images = ChapterImageStore(context)
    private val importer = BookImporter(context, database, images, files)

    @After fun cleanup() {
        database.close()
        root.deleteRecursively()
    }

    private fun epub(text: String = "Some words here.", extra: String = "", illustrated: Boolean = false, twice: Boolean = true): File = File(root, "${UUID.randomUUID()}.epub").also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            fun entry(path: String, content: ByteArray) {
                // A fixed time, so that the same text gives the same bytes.
                zip.putNextEntry(ZipEntry(path).apply { time = 0 })
                zip.write(content)
                zip.closeEntry()
            }
            fun entry(path: String, content: String) = entry(path, content.toByteArray())
            entry("META-INF/container.xml", "<container><rootfiles><rootfile full-path=\"OEBPS/content.opf\"/></rootfiles></container>")
            entry(
                "OEBPS/content.opf",
                """<package><metadata><title>A book</title><creator>Author</creator></metadata><manifest>
                <item id="nav" href="nav.xhtml" properties="nav"/><item id="a" href="Text/ch%2001.xhtml"/><item id="b" href="Text/b.xhtml"/>
                <item id="cover" href="cover.png" media-type="image/png" properties="cover-image"/>
                </manifest><spine><itemref idref="a"/><itemref idref="b"/>${if (twice) "<itemref idref=\"a\"/>" else ""}</spine></package>""",
            )
            entry("OEBPS/nav.xhtml", """<nav epub:type="toc"><a href="Text/ch%2001.xhtml#start">One</a><a href="Text/b.xhtml">Two</a></nav>""")
            entry("OEBPS/Text/ch 01.xhtml", "<html><body><p>$text</p>${if (illustrated) "<img src=\"../art.png\"/>" else ""}</body></html>")
            if (illustrated) {
                entry("OEBPS/art.png", PNG)
                entry("OEBPS/cover.png", PNG)
            }
            if (extra.isNotEmpty()) entry("OEBPS/extra.txt", extra)
            entry("OEBPS/Text/b.xhtml", "<html><body><p>The end.</p></body></html>")
        }
    }

    private fun txt(name: String = "Book.txt", text: String = "Chapter 1\nSome words here.\n\nChapter 2\nThe end.\n"): File =
        File(root, name).apply { writeText(text) }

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

        val file = epub(twice = false)
        val keyed = import(file)
        assertEquals(id, keyed.id)
        assertEquals("epub:sha256:${file.sha256()}", keyed.url)
        assertEquals(9, keyed.userRating)
        val chapters = database.chapterDao().getChaptersOnce(id)
        assertEquals(listOf(true to 7L, false to null), chapters.map { it.read to it.firstReadAt })
        assertEquals(listOf(0.5f, 0.5f), chapters.map { it.readProgress })
        assertTrue(chapters.all { it.url.startsWith("${keyed.url}/OEBPS/") })
        val history = database.readingHistoryDao().getAll(excludeHidden = false).first().single()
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

    /** A book as it was stored before books were keyed by their file: a row for every entry of the reading order. */
    private suspend fun old(author: String? = "Author", read: Int = -1, titles: List<String> = listOf("One", "Two", "One"), words: List<Int> = listOf(3, 2, 3)): NovelEntity {
        val url = "epub:${UUID.randomUUID()}"
        val id = database.novelDao().upsert(NovelEntity(sourceId = LOCAL_SOURCE_ID, url = url, title = "A book", author = author, favorite = true))
        database.chapterDao().insertAll(titles.mapIndexed { n, name ->
            ChapterEntity(novelId = id, url = "$url/$n", name = name, chapterNumber = n + 1f, read = n == read, wordCount = words[n], downloadStatus = 3)
        })
        return database.novelDao().getById(id)!!
    }

    @Test fun anOldBookThatMayBeAnotherIsLeftAlone() = runBlocking {
        val stranger = old(author = "Someone else")
        val added = import(epub())
        assertNotEquals(stranger.id, added.id)
        assertEquals(stranger.url, database.novelDao().getById(stranger.id)?.url)

        // Two that both match: nothing says which one the file is.
        val twins = listOf(old(), old())
        val third = import(epub(extra = "another file"))
        assertEquals(twins.map { it.url }, twins.map { database.novelDao().getById(it.id)?.url })
        assertTrue(third.id !in twins.map { it.id } + stranger.id + added.id)
        assertEquals(5, database.novelDao().getAll().size)
    }

    @Test fun anOldBookThatListsADocumentTwiceTakesItsKey() = runBlocking {
        // The second row of the repeated document is the one that was read.
        val before = old(read = 2)
        database.readingHistoryDao().upsert(
            ReadingHistoryEntity(sourcePackage = LOCAL_PKG, novelId = before.id, novelUrl = before.url, novelTitle = "A book", chapterUrl = "${before.url}/2", chapterName = "One", openedAt = 1),
        )
        val keyed = import(epub())
        assertEquals(before.id, keyed.id)
        val chapters = database.chapterDao().getChaptersOnce(keyed.id)
        assertEquals(listOf("One" to true, "Two" to false), chapters.map { it.name to it.read })
        assertEquals(chapters[0].url, database.readingHistoryDao().getAll(excludeHidden = false).first().single().chapterUrl)
    }

    @Test fun anOldBookThatTakesItsKeyLeavesItsBrowsingEntryAndNoOther() = runBlocking {
        val before = old()
        val browsing = database.browsingHistoryDao()
        browsing.upsert(BrowsingHistoryEntity(sourcePackage = LOCAL_PKG, novelId = before.id, novelUrl = before.url, novelTitle = "A book", openedAt = 1))
        val other = BrowsingHistoryEntity(sourcePackage = "some.source", novelUrl = before.url, novelTitle = "Elsewhere", openedAt = 2)
        browsing.upsert(other)
        browsing.upsert(other.copy(sourcePackage = LOCAL_PKG, novelUrl = "epub:${UUID.randomUUID()}", novelTitle = "Another book"))
        val keyed = import(epub())
        assertEquals(before.id, keyed.id)
        assertEquals(
            listOf("Another book", "Elsewhere"),
            browsing.getAll(excludeHidden = false).first().map { it.novelTitle }.sorted(),
        )
    }

    @Test fun illustrationsAndCoverFollowTheBook() = runBlocking {
        val before = old()
        images.saveLocalImages(before.id, "${before.url}/0", listOf(1 to { PNG }))
        val file = epub(illustrated = true)
        val keyed = import(file)
        try {
            assertEquals(before.id, keyed.id)
            val chapter = database.chapterDao().getChaptersOnce(keyed.id).first()
            assertArrayEquals(PNG, (0..3).firstNotNullOf { images.localImageFile(keyed.id, chapter.url, it) }.readBytes())
            assertEquals(null, images.localImageFile(keyed.id, "${before.url}/0", 1))
            // Importing it again writes the cover in its place, not next to it.
            val cover = File(Uri.parse(keyed.thumbnailUrl).path!!)
            assertArrayEquals(PNG, cover.readBytes())
            assertEquals(keyed.thumbnailUrl, import(file).thumbnailUrl)
        } finally {
            images.deleteNovel(keyed.id)
            keyed.thumbnailUrl?.let { File(Uri.parse(it).path!!).delete() }
        }
    }

    @Test fun aFailedImportKeepsOnlyTheFileOfABookInTheLibrary() = runBlocking {
        val sql = database.openHelper.writableDatabase
        fun fail() = sql.execSQL("CREATE TRIGGER fault BEFORE INSERT ON chapters BEGIN SELECT RAISE(ABORT, 'fault'); END")
        val file = epub()
        fail()
        val refused = importer.stage(Uri.fromFile(file)).getOrThrow()
        assertTrue(importer.commit(refused).isFailure)
        assertEquals(null, files.original(refused.url))
        assertEquals(emptyList<File>(), staged())
        assertEquals(emptyList<NovelEntity>(), database.novelDao().getAll())

        sql.execSQL("DROP TRIGGER fault")
        val novel = import(file)
        // Its chapters are updated in place, so it fails at the novel.
        sql.execSQL("CREATE TRIGGER fault BEFORE UPDATE ON novels BEGIN SELECT RAISE(ABORT, 'fault'); END")
        assertTrue(importer.commit(importer.stage(Uri.fromFile(file)).getOrThrow()).isFailure)
        assertArrayEquals(file.readBytes(), files.original(novel.url)?.readBytes())
        assertEquals(emptyList<File>(), staged())
        assertEquals(2, database.chapterDao().getChaptersOnce(novel.id).size)
    }

    @Test fun aTextFileIsKeyedByItsFileAndTheFileStays() = runBlocking {
        val file = txt()
        val novel = import(file)
        assertEquals("txt:sha256:${file.sha256()}", novel.url)
        assertEquals(LOCAL_SOURCE_ID, novel.sourceId)
        assertTrue(novel.favorite)
        assertEquals(
            listOf("${novel.url}/1" to "Chapter 1", "${novel.url}/2" to "Chapter 2"),
            database.chapterDao().getChaptersOnce(novel.id).map { it.url to it.name },
        )
        assertArrayEquals(file.readBytes(), files.original(novel.url)?.readBytes())
        assertEquals(emptyList<File>(), staged())
    }

    @Test fun anOldTextBookTakesItsKeyAndKeepsItsProgress() = runBlocking {
        val old = "txt:${UUID.randomUUID()}"
        val id = database.novelDao().upsert(
            NovelEntity(sourceId = LOCAL_SOURCE_ID, url = old, title = "Book", author = null, favorite = true, userRating = 9),
        )
        database.chapterDao().insertAll(
            listOf("Chapter 1" to 3, "Chapter 2" to 2).mapIndexed { n, (name, words) ->
                ChapterEntity(
                    novelId = id, url = "$old/$n", name = name, chapterNumber = n + 1f, read = n == 0, readProgress = 0.5f,
                    firstReadAt = if (n == 0) 7 else null, wordCount = words, downloadStatus = 3,
                )
            },
        )
        database.readingHistoryDao().upsert(
            ReadingHistoryEntity(sourcePackage = LOCAL_PKG, novelId = id, novelUrl = old, novelTitle = "Book", chapterUrl = "$old/1", chapterName = "Chapter 2", openedAt = 1),
        )

        val file = txt()
        val keyed = import(file)
        assertEquals(id, keyed.id)
        assertEquals("txt:sha256:${file.sha256()}", keyed.url)
        assertEquals(9, keyed.userRating)
        val chapters = database.chapterDao().getChaptersOnce(id)
        assertEquals(listOf("${keyed.url}/1", "${keyed.url}/2"), chapters.map { it.url })
        assertEquals(listOf(true to 7L, false to null), chapters.map { it.read to it.firstReadAt })
        assertEquals(listOf(0.5f, 0.5f), chapters.map { it.readProgress })
        val history = database.readingHistoryDao().getAll(excludeHidden = false).first().single()
        assertEquals(keyed.url to "${keyed.url}/2", history.novelUrl to history.chapterUrl)
        assertArrayEquals(file.readBytes(), files.original(keyed.url)?.readBytes())
    }

    @Test fun importKeptMakesADownloadedTextFileReadable() = runBlocking {
        val content = "Chapter 1\nFirst chapter words.\n\nChapter 2\nSecond chapter words.\n"
        val source = txt(name = "source.txt", text = content)
        val url = "txt:sha256:${source.sha256()}"
        val syncedId = database.novelDao().upsert(
            NovelEntity(sourceId = LOCAL_SOURCE_ID, url = url, title = "Synced Title", favorite = true, userRating = 7),
        )
        files.place(url)!!.writeBytes(source.readBytes())

        val result = importer.importKept(url, "Book.txt").getOrThrow()
        assertEquals(syncedId, result.novelId)
        val novel = database.novelDao().getById(syncedId)!!
        assertEquals("Synced Title", novel.title)
        assertTrue(novel.favorite)
        assertEquals(7, novel.userRating)
        val chapters = database.chapterDao().getChaptersOnce(syncedId)
        assertEquals(listOf("$url/1" to "Chapter 1", "$url/2" to "Chapter 2"), chapters.map { it.url to it.name })
        assertTrue(chapters.all { database.chapterDao().getContent(it.id) != null })
    }

    /** The book as version 1.0.6 left it: chapter "One" without the text outside of paragraphs, and read by the old rule. */
    private suspend fun asStoredBefore(novel: NovelEntity, text: String) {
        val chapter = database.chapterDao().getChaptersOnce(novel.id).first()
        database.chapterDao().setDownloadedContent(chapter.id, encodeChapterContent(listOf(NovelPage(0, PageContent.Text(text)))), 3)
        database.openHelper.writableDatabase.execSQL(
            "UPDATE chapters SET read = 1, firstReadAt = 5, readProgress = 0.5, readAnchorItemIndex = 1, readAnchorItemOffset = 40 WHERE id = ${chapter.id}",
        )
        File(root, "books/text").deleteRecursively()
    }

    private suspend fun textOf(chapter: ChapterEntity) =
        decodeChapterContent(database.chapterDao().getContent(chapter.id)!!).map { (it.content as? PageContent.Text)?.text }

    private fun updater() = BookTextUpdater(database, files, BookChapterWriter(database, images))

    @Test fun aBookInTheLibraryGetsTheTextItLacked() = runBlocking {
        val novel = import(epub(text = "Some words.</p><div>And a letter.</div><p>The rest.", illustrated = true))
        try {
            val before = database.chapterDao().getChaptersOnce(novel.id)
            asStoredBefore(novel, "Some words.")
            updater().bringAllUpToDate()

            val after = database.chapterDao().getChaptersOnce(novel.id)
            // The same rows, so whatever is kept under their ids stays theirs.
            assertEquals(before.map { it.id to it.url }, after.map { it.id to it.url })
            assertEquals(listOf("Some words.", "And a letter.", "The rest.", null), textOf(after[0]))
            assertEquals(true to 5L, after[0].read to after[0].firstReadAt)
            assertEquals(0.5f, after[0].readProgress)
            // The same paragraph, so the pixels scrolled into it stay too.
            assertEquals(1 to 40, after[0].readAnchorItemIndex to after[0].readAnchorItemOffset)
            val revision = database.chapterDownloadStateDao().find(after[0].id)?.cacheRevision
            assertArrayEquals(PNG, images.localImageFile(novel.id, after[0].url, 3, revision)!!.readBytes())
            assertTrue(files.hasCurrentText(novel.url))

            // The app was closed after the text was stored and before the old illustrations were removed.
            images.saveLocalImages(novel.id, after[0].url, listOf(3 to { PNG }), "earlier")
            File(root, "books/text").deleteRecursively()
            updater().bringAllUpToDate()
            assertEquals(null, images.localImageFile(novel.id, after[0].url, 3, "earlier"))
            assertArrayEquals(PNG, images.localImageFile(novel.id, after[0].url, 3, revision)!!.readBytes())
        } finally {
            images.deleteNovel(novel.id)
            novel.thumbnailUrl?.let { File(Uri.parse(it).path!!).delete() }
        }
    }

    @Test fun aFileThatCannotBeReadLeavesTheTextThatWasThere() = runBlocking {
        val novel = import(epub())
        asStoredBefore(novel, "Some words.")
        val original = files.original(novel.url)!!
        val bytes = original.readBytes()
        original.writeText("not a zip")
        updater().bringUpToDate(novel.url)
        assertEquals(listOf<String?>("Some words."), textOf(database.chapterDao().getChaptersOnce(novel.id).first()))
        assertFalse(files.hasCurrentText(novel.url))

        // Nor is anything lost when the new text cannot be stored. The next start tries again.
        original.writeBytes(bytes)
        val sql = database.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER fault BEFORE UPDATE OF downloadStatus ON chapters BEGIN SELECT RAISE(ABORT, 'fault'); END")
        updater().bringUpToDate(novel.url)
        assertEquals(listOf<String?>("Some words."), textOf(database.chapterDao().getChaptersOnce(novel.id).first()))

        sql.execSQL("DROP TRIGGER fault")
        updater().bringUpToDate(novel.url)
        assertEquals(listOf<String?>("Some words here."), textOf(database.chapterDao().getChaptersOnce(novel.id).first()))
    }

    @Test fun aBookThatFailsAtEveryStartIsLeftAsItIs() = runBlocking {
        val file = epub()
        val novel = import(file)
        asStoredBefore(novel, "Some words.")
        val original = files.original(novel.url)!!
        val bytes = original.readBytes()
        original.writeText("not a zip")
        repeat(3) { updater().bringAllUpToDate() }
        // Nothing is wrong with it any more, but no start tries again.
        original.writeBytes(bytes)
        updater().bringAllUpToDate()
        assertEquals(listOf<String?>("Some words."), textOf(database.chapterDao().getChaptersOnce(novel.id).first()))
        // Importing the file again does it.
        import(file)
        assertEquals(listOf<String?>("Some words here."), textOf(database.chapterDao().getChaptersOnce(novel.id).first()))
        assertTrue(files.hasCurrentText(novel.url))
    }

    private companion object {
        /** A 1x1 image. */
        val PNG: ByteArray = android.util.Base64.decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==", android.util.Base64.DEFAULT,
        )
    }
}
