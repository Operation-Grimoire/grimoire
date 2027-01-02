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
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import io.grimoire.app.data.local.entity.decodeChapterContent
import io.grimoire.app.data.local.entity.encodeChapterContent
import io.grimoire.app.data.sync.BookLockerSync
import io.grimoire.app.data.sync.RoomSyncDatabase
import io.grimoire.app.data.sync.SYNC_SCHEMA_CALLBACK
import io.grimoire.reading.sync.BookDownload
import io.grimoire.reading.sync.BookLockerRemote
import io.grimoire.reading.sync.BookLockerStatus
import io.grimoire.reading.sync.BookUpload
import io.grimoire.reading.sync.DeletedBookFile
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.NovelFile
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Importing an EPUB on the app's real database: how the book is keyed, and that its file stays. */
@RunWith(AndroidJUnit4::class)
class BookImporterTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "book-importer-test-${UUID.randomUUID()}").apply { mkdirs() }
    private val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).addCallback(DOWNLOAD_SCHEMA_CALLBACK).addCallback(SYNC_SCHEMA_CALLBACK).build()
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

    @Test fun aNewImportUsesTheHiddenCategoryOfARemovedBookBeforeAnySync() = runBlocking {
        val sql = database.openHelper.writableDatabase
        val hidden = database.categoryDao().upsert(CategoryEntity(name = "Private", isHidden = true))
        sql.execSQL("INSERT INTO sync_category_rows (localId, id) VALUES ($hidden, 'cat_private')")
        val store = SqlSyncStore(RoomSyncDatabase(database))
        for (file in listOf(epub(), txt())) {
            val staged = importer.stage(Uri.fromFile(file)).getOrThrow()
            val key = SyncIds.novelId(LocalBooks.SOURCE_ID, staged.url)
            store.transaction {
                saveState(SyncState("owner", "device", fullResync = false))
                put(SyncRecord.Novel(key, LocalBooks.SOURCE_ID, staged.url, false, 2,
                    categoryId = "cat_private", seq = 1, hlc = Hlc(1, 0, "dev")), 1)
            }
            val result = importer.commit(staged).getOrThrow()
            val row = database.novelDao().catalogBook(result.novelId)!!
            assertTrue(row.novel.favorite)
            assertTrue(row.locked(false))
            assertEquals(hidden, row.novel.categoryId)
        }
    }

    @Test fun restoringChaptersDistinguishesMissingChangedAndUnreadableFiles() = runBlocking {
        val source = 44L
        val url = "/book"
        suspend fun restore() = importer.repairSource(source, url, requireFavorite = false)
        val book = importer.importEpubBytes(epub().readBytes(), source, url).getOrThrow()
        val file = files.original(database.novelDao().original(book.novelId)!!.storedAs)!!
        assertNull(restore())
        file.writeBytes(ByteArray(file.length().toInt()))
        assertEquals(BookImportFailure.DIFFERENT_ORIGINAL, restore())
        database.openHelper.writableDatabase.execSQL("UPDATE novel_files SET sha256=?", arrayOf(file.sha256()))
        assertEquals(BookImportFailure.INVALID_EPUB, restore())
        assertTrue(file.delete())
        assertEquals(BookImportFailure.MISSING_ORIGINAL, restore())
    }

    @Test fun aFullDatabaseOrFileSystemCallsForSpaceOnThisDevice() {
        assertEquals(BookImportFailure.NO_SPACE, repairFailure(android.database.sqlite.SQLiteFullException()))
        val full = android.system.ErrnoException("write", android.system.OsConstants.ENOSPC)
        assertEquals(BookImportFailure.NO_SPACE, repairFailure(java.io.IOException(full)))
    }

    @Test fun deletingTheSourceDownloadKeepsItsChapterRowsMarksAndAnIdenticalImport() = runBlocking {
        val source = 44L
        val url = "/book"
        val file = epub(twice = false)
        val imported = import(file)
        val book = importer.importEpubBytes(file.readBytes(), source, url, "owner").getOrThrow()
        assertNotEquals(imported.id, book.novelId)
        val key = database.novelDao().original(book.novelId)!!.storedAs
        assertArrayEquals(file.readBytes(), files.original(key)!!.readBytes())
        val before = database.chapterDao().getChaptersOnce(book.novelId)
        assertEquals(2, before.size)
        database.chapterDao().setRead(before.first().id, true)
        database.chapterDao().setReadProgress(before.last().id, .4f)
        importer.deleteSourceDownload(source, url, "b".repeat(64), confirmed = true)
        assertEquals(BookLockerSync.DeleteWarning.UNKNOWN, importer.deleteSourceDownload(source, url, file.sha256())?.warning)
        assertTrue(files.original(key) != null)
        importer.deleteSourceDownload(source, url, file.sha256(), confirmed = true)
        assertTrue(files.original(key) == null)
        assertTrue(database.novelDao().original(book.novelId) == null)
        assertArrayEquals(file.readBytes(), files.original(imported.url)!!.readBytes())
        val after = database.chapterDao().getChaptersOnce(book.novelId)
        assertEquals(before.map { it.id }, after.map { it.id })
        assertTrue(after.first().read)
        assertEquals(.4f, after.last().readProgress, .001f)
        after.forEach { assertTrue(database.chapterDao().getContent(it.id) == null) }
    }

    /** The text of a source EPUB is deleted, and what comes next is another edition of it. */
    @Test fun marksAndPlacesStayWithTheirChaptersWhenAnotherEditionComes() = runBlocking {
        val source = 44L
        val url = "/book"
        fun bodies(vararg names: String) = epubEdition(*names.map { it.substringBefore('/') to "The text of $it.\nMore of $it." }.toTypedArray())
        val first = bodies("One", "Two", "Notes/a", "Notes/b", "Five", "Six")
        val chapters = database.chapterDao()
        val sql = database.openHelper.writableDatabase
        suspend fun fetch(bytes: ByteArray) = importer.importEpubBytes(bytes, source, url).getOrThrow().novelId
        val novel = fetch(first)
        suspend fun delete() = assertNull(importer.deleteSourceDownload(source, url, database.novelDao().original(novel)!!.sha256, confirmed = true))
        suspend fun row(id: Long) = chapters.getChaptersOnce(novel).singleOrNull { it.id == id }
        suspend fun text(id: Long): List<String?> = textOf(row(id)!!)
        val rows = chapters.getChaptersOnce(novel)
        val body = rows.associate { it.id to text(it.id) }
        assertEquals(6, body.values.distinct().size)
        // A mark or a place on every chapter, so that each of them can be missed.
        for (index in listOf(0, 3, 5)) chapters.setRead(rows[index].id, true)
        for (index in listOf(1, 2, 4)) chapters.setReadAnchor(rows[index].id, .1f * (index + 1), index, 7 * index)
        suspend fun marks() = rows.associate { row ->
            val now = row(row.id)!!
            row.id to listOf(now.read, now.readProgress, now.readAnchorItemIndex, now.readAnchorItemOffset)
        }
        val marked = marks()

        /** The list the reader and the novel page have, and that each chapter in it still has its own text. */
        suspend fun check(vararg expected: String) {
            assertEquals(marked, marks())
            val listed = chapters.getChapterMetadataOnce(novel)
            assertEquals(expected.toList(), listed.map { row -> rows.indexOfFirst { it.id == row.id }.let { if (it < 0) "new" else "$it" } })
            assertEquals(expected.indices.map { it + 1f }, listed.map { it.chapterNumber })
            assertTrue(listed.all { hasLastingAddress(it.url) })
            for (row in listed) body[row.id]?.let { assertEquals(it, text(row.id)) }
            for (row in chapters.getChaptersOnce(novel)) if (row.id !in rows.map { it.id }) {
                assertFalse(row.read)
                assertEquals(0f, row.readProgress)
            }
            assertEquals(expected.size, chapters.getStatsForNovel(novel).first()!!.total)
        }
        check("0", "1", "2", "3", "4", "5")
        delete()
        assertEquals(marked, marks())
        // One chapter before them, one between them, the equal titles the other way round, and the last one gone.
        fetch(bodies("Preface", "One", "Two", "Notes/b", "Notes/a", "Between", "Five"))
        check("new", "0", "1", "3", "2", "new", "4")
        delete()
        // Renamed as a whole, and another order.
        fetch(epubEdition(*listOf("Five", "Two", "One", "Six").map { "Part of $it" to "The text of $it.\nMore of $it." }.toTypedArray()))
        check("4", "1", "0", "5")
        delete()
        // An unlike book at the same address: nothing of the marks goes to it, and nothing is lost.
        fetch(bodies("Notes/x", "Notes/y", "Else"))
        check("new", "new", "new")
        delete()
        fetch(first)
        check("0", "1", "2", "3", "4", "5")

        // Rows of version 43 have no fingerprint. They get one before their text goes.
        sql.execSQL("DELETE FROM source_chapter_identities")
        delete()
        assertEquals(6, database.sourceChapterDao().ofNovel(novel).count { it.text.isNotEmpty() && it.listed })
        fetch(bodies("Preface", "One", "Notes/b", "Notes/a", "Two"))
        check("new", "0", "3", "2", "1")
    }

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

    @Test fun aFailedTextVersionWriteDoesNotReportACommittedBookAsMissing() = runBlocking {
        val file = epub(twice = false)
        val staged = importer.stage(Uri.fromFile(file)).getOrThrow()
        // Make only the final version marker unwritable, leaving book and database storage available.
        File(root, "books/text").writeText("occupied")
        val result = importer.commit(staged)
        val saved = database.novelDao().getBySourceUrl(LOCAL_SOURCE_ID, staged.url)

        assertEquals("The result should agree with the library", saved?.favorite == true, result.isSuccess)
        if (result.isSuccess) {
            assertArrayEquals(file.readBytes(), files.original(staged.url)?.readBytes())
            assertEquals(2, database.chapterDao().getChaptersOnce(result.getOrThrow().novelId).size)
        }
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
        storeTexts(id, "Some words here.", "The end.")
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

    /** The text of each chapter in turn, with an [image] in the first one wherever it is listed. Only by it can a file be known as an old book. */
    private suspend fun storeTexts(novel: Long, vararg texts: String, image: Boolean = false) =
        database.chapterDao().getChaptersOnce(novel).sortedBy { it.chapterNumber }.zip(texts).forEach { (row, text) ->
            val pages = listOfNotNull(PageContent.Text(text), PageContent.Image("local://epub-image").takeIf { image && text == texts.first() })
            database.chapterDao().setDownloadedContent(row.id, encodeChapterContent(pages.mapIndexed { page, content -> NovelPage(page, content) }), 3)
        }

    /** A book as it was stored before books were keyed by their file: a row for every entry of the reading order. */
    private suspend fun old(author: String? = "Author", read: Int = -1, illustrated: Boolean = false): NovelEntity {
        val titles = listOf("One", "Two", "One")
        val url = "epub:${UUID.randomUUID()}"
        val id = database.novelDao().upsert(NovelEntity(sourceId = LOCAL_SOURCE_ID, url = url, title = "A book", author = author, favorite = true))
        database.chapterDao().insertAll(titles.mapIndexed { n, name ->
            ChapterEntity(novelId = id, url = "$url/$n", name = name, chapterNumber = n + 1f, read = n == read, downloadStatus = 3)
        })
        storeTexts(id, "Some words here.", "The end.", "Some words here.", image = illustrated)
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
            ReadingHistoryEntity(sourcePackage = LOCAL_PKG, novelId = before.id, novelUrl = before.url, novelTitle = "A book",
                chapterUrl = "${before.url}/0", chapterName = "One", openedAt = 0),
        )
        database.readingHistoryDao().upsert(
            ReadingHistoryEntity(sourcePackage = LOCAL_PKG, novelId = before.id, novelUrl = before.url, novelTitle = "A book", chapterUrl = "${before.url}/2", chapterName = "One", openedAt = 1),
        )
        val keyed = import(epub())
        assertEquals(before.id, keyed.id)
        val chapters = database.chapterDao().getChaptersOnce(keyed.id)
        assertEquals(listOf("One" to true, "Two" to false), chapters.map { it.name to it.read })
        val only = database.readingHistoryDao().getAll(excludeHidden = false).first().single()
        assertEquals(chapters[0].url, only.chapterUrl)
        assertEquals(chapters[0].id, only.chapterId)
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
        val before = old(illustrated = true)
        images.saveLocalImages(before.id, "${before.url}/0", listOf(1 to { PNG }))
        val file = epub(illustrated = true)
        val keyed = import(file)
        try {
            assertEquals(before.id, keyed.id)
            val chapter = database.chapterDao().getChaptersOnce(keyed.id).first()
            val revision = database.chapterDownloadStateDao().find(chapter.id)?.cacheRevision
            assertArrayEquals(PNG, images.localImageFile(keyed.id, chapter.url, 1, revision)!!.readBytes())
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

    /** The Book Locker holds the same file, so nothing is asked, unless that changes before the file goes. */
    @Test fun aSourceDownloadGoesWithoutAQuestionOnlyWhileTheCloudKeepsTheSameFile() = runBlocking {
        val sql = database.openHelper.writableDatabase
        val bytes = epubEdition("One" to "The first text.")
        val novel = importer.importEpubBytes(bytes, 44, "/book").getOrThrow().novelId
        database.novelDao().upsert(database.novelDao().getById(novel)!!.copy(favorite = true))
        val original = database.novelDao().original(novel)!!
        val held = NovelFile(original.sha256, original.size, "epub", "application/epub+zip", null)
        val key = SyncIds.novelId(44, "/book")
        val sync = RoomSyncDatabase(database)
        var seq = 0L
        suspend fun cloud(file: NovelFile?) = SqlSyncStore(sync).transaction {
            put(SyncRecord.Novel(key, 44, "/book", true, 1, seq = ++seq, hlc = Hlc(1, 0, "dev"), file = file), 1)
        }
        SqlSyncStore(sync).transaction { saveState(SyncState("owner", "device", fullResync = false)) }
        var meanwhile: suspend () -> Unit = {}
        val remote = object : BookLockerRemote {
            override suspend fun status() = BookLockerStatus(true).also { meanwhile() }
            override suspend fun prepareDownload(novelId: String) = BookDownload("https://store.test", "", held)
            override suspend fun prepareUpload(file: NovelFile): BookUpload = error("unused")
            override suspend fun upload(file: NovelFile, open: () -> InputStream): Boolean = error("unused")
            override suspend fun download(novelId: String, target: File, expected: NovelFile?): NovelFile = error("unused")
            override suspend fun deleteFile(novelId: String): DeletedBookFile = error("unused")
        }
        val session = SyncSession("owner", "https://sync.test") { "token" }
        val locker = BookLockerSync(sync, { remote }, files::original, files::place, { _, _ -> error("unused") }, { session })
        suspend fun delete() = importer.deleteSourceDownload(44, "/book", original.sha256, copies = locker.copyChecks { it == "owner" })

        cloud(held)
        for ((name, change) in listOf<Pair<String, suspend () -> Unit>>(
            "another edition came" to { cloud(held.copy(sha256 = "f".repeat(64))) },
            "removed from the Book Locker" to { cloud(null) },
            "the record changed" to { cloud(held) },
            "the file here changed" to { files.original(original.storedAs)!!.appendText("x") },
        )) {
            meanwhile = change
            assertEquals(name, BookLockerSync.DeleteWarning.UNKNOWN, delete()?.warning)
            assertEquals(name, original, database.novelDao().original(novel))
            assertTrue(name, files.original(original.storedAs) != null)
            files.original(original.storedAs)!!.writeBytes(bytes)
            cloud(held)
        }
        meanwhile = {}
        assertNull(delete())
        assertNull(files.original(original.storedAs))
        assertNull(database.novelDao().original(novel))
        assertEquals(1, database.chapterDao().getChaptersOnce(novel).size)
    }

    @Test fun aRedownloadThatCannotBeStoredLeavesTheOldFileAndItsMarks() = runBlocking {
        val sql = database.openHelper.writableDatabase
        val first = epubEdition("One" to "The first text.", "Two" to "The second text.")
        val novel = importer.importEpubBytes(first, 44, "/book", "owner").getOrThrow().novelId
        database.chapterDao().setRead(database.chapterDao().getChaptersOnce(novel).last().id, true)
        val original = database.novelDao().original(novel)!!
        val rows = database.chapterDao().getChaptersOnce(novel)
        val texts = rows.map { textOf(it) }
        fun kept() = File(root, "books").walk().filter { it.isFile }.toList()
        val before = kept()

        val next = epubEdition("Preface" to "Something new.", "One" to "The first text.", "Two" to "The second text.")
        for (fault in listOf("INSERT ON chapters", "UPDATE ON novels", "UPDATE ON novel_files")) {
            sql.execSQL("CREATE TRIGGER fault BEFORE $fault BEGIN SELECT RAISE(ABORT, 'fault'); END")
            val stored = importer.importEpubBytes(next, 44, "/book", "owner")
            sql.execSQL("DROP TRIGGER fault")
            if (stored.isSuccess) fail("$fault did not happen")
            assertEquals(original, database.novelDao().original(novel))
            assertEquals(before, kept())
            assertArrayEquals(first, files.original(original.storedAs)!!.readBytes())
            assertEquals(rows, database.chapterDao().getChaptersOnce(novel))
            assertEquals(texts, database.chapterDao().getChaptersOnce(novel).map { textOf(it) })
        }
        assertEquals(novel, importer.importEpubBytes(next, 44, "/book", "owner").getOrThrow().novelId)
        assertEquals(listOf("Two"), database.chapterDao().getChaptersOnce(novel).filter { it.read }.map { it.name })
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

    @Test fun aRepeatedEpubChapterWithDifferentTextKeepsItsOwnBook() = runBlocking {
        val previous = old(read = 2)
        val chapters = database.chapterDao()
        val last = chapters.getChaptersOnce(previous.id).maxBy { it.chapterNumber }
        val text = "Different words here."
        chapters.setDownloadedContent(last.id, encodeChapterContent(listOf(NovelPage(0, PageContent.Text(text)))), 3)
        val next = import(epub())
        assertNotEquals(previous.id, next.id)
        assertEquals(listOf<String?>(text), textOf(last))
        assertTrue(chapters.getChaptersOnce(next.id).none { it.read })
    }

    @Test fun differentTextWithTheSameNameAndWordCountLeavesTheOldBookAlone() = runBlocking {
        val old = "txt:${UUID.randomUUID()}"
        val id = database.novelDao().upsert(
            NovelEntity(sourceId = LOCAL_SOURCE_ID, url = old, title = "Book", favorite = true),
        )
        val chapters = database.chapterDao()
        val row = ChapterEntity(novelId = id, url = "$old/0", name = "Chapter 1", chapterNumber = 1f, read = true)
        val chapterId = chapters.insertAll(listOf(row)).single()
        val original = "The rain stopped."
        chapters.setDownloadedContent(chapterId, encodeChapterContent(listOf(NovelPage(0, PageContent.Text(original)))), 3)
        assertEquals(3, chapters.getChaptersOnce(id).single().wordCount)

        val added = import(txt(text = "Chapter 1\nA train arrived.\n"))

        assertEquals(listOf<String?>(original), textOf(chapters.getChaptersOnce(id).single()))
        assertNotEquals(id, added.id)
        assertFalse(chapters.getChaptersOnce(added.id).single().read)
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
        storeTexts(id, "Some words here.", "The end.")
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

    private fun updater() = BookTextUpdater(database, files, BookChapterWriter(database, images), images)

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
