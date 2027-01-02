package io.grimoire.app.data.book

import android.net.Uri
import androidx.room.withTransaction
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.R
import io.grimoire.app.data.library.LibraryAccess
import io.grimoire.app.data.epub.EpubParser
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterContentEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import io.grimoire.app.data.local.entity.encodeChapterContent
import io.grimoire.app.data.sync.BookFileProblem
import io.grimoire.app.data.sync.BookLockerSync
import io.grimoire.app.data.sync.BookTransfer
import io.grimoire.app.data.sync.LOCKER_FILES
import io.grimoire.app.data.sync.LockerMarks
import io.grimoire.app.data.sync.RoomSyncDatabase
import io.grimoire.app.data.reading.ActiveReaderTracker
import io.grimoire.app.data.reading.resolveResume
import io.grimoire.app.data.reading.selectContinueChapter
import io.grimoire.app.data.sync.LibraryMirror
import io.grimoire.app.ui.screen.browse.continueAfterImport
import io.grimoire.app.ui.screen.library.BookImportFlow
import io.grimoire.app.ui.screen.library.BookImportMessage
import io.grimoire.app.ui.screen.reader.openingChapters
import io.grimoire.app.ui.screen.reader.readerTarget
import io.grimoire.app.di.AccountModule
import io.grimoire.app.testing.AndroidJvmTest
import io.grimoire.reading.sync.BookDownload
import io.grimoire.reading.sync.BookFetchResult
import io.grimoire.reading.sync.BookLockerRemote
import io.grimoire.reading.sync.BookLockerStatus
import io.grimoire.reading.sync.BookLockerUnavailableException
import io.grimoire.reading.sync.BookNotFoundException
import io.grimoire.reading.sync.BookUpload
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.DeletedBookFile
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.NovelFile
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncSchema
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.WantedBook
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.InputStream

/** "Delete download" of an import, and the same book coming back, with the real importer. */
class ImportDownloadTest : AndroidJvmTest() {
    private val epub = SourceShelf.epub(listOf("Kellynch" to "Sir Walter Elliot.", "Lyme" to "The Cobb."))
    private val sha = LocalBooks.sha256(epub.inputStream())
    private val url = "epub:sha256:$sha"
    private val id = LocalBooks.parse(url)!!.novelId
    private val file = NovelFile(sha, epub.size.toLong(), "epub", "application/epub+zip", "Persuasion.epub")
    private var held: NovelFile? = file
    private var during: suspend () -> Unit = {}
    private var answer: () -> BookLockerStatus = { BookLockerStatus(true, 0, 1_000_000) }
    private val wanted = WantedBook(id, sha, file.size, 0, 1, 1)

    private val locker = object : BookLockerRemote {
        override suspend fun status() = answer()
        override suspend fun prepareUpload(file: NovelFile): BookUpload = error("Not asked")
        override suspend fun upload(file: NovelFile, open: () -> InputStream): Boolean = error("Not asked")
        override suspend fun deleteFile(novelId: String): DeletedBookFile = error("Not asked")
        override suspend fun prepareDownload(novelId: String) =
            BookDownload("https://example.org/book", "", held ?: throw BookNotFoundException(novelId, "None"))
        override suspend fun download(novelId: String, target: File, expected: NovelFile?): NovelFile {
            target.writeBytes(epub)
            during()
            return file
        }
    }

    private fun SourceShelf.record(id: String, source: Long, url: String, file: NovelFile) = sql.execute(
        "INSERT INTO sync_novels (id, sourceId, url, inLibrary, membershipRevision, overrides, seq, hlc, generation, fileSha256, fileSize, fileFormat, fileMediaType, fileName) " +
            "VALUES (?, ?, ?, 1, 1, 0, 1, '1:0:d', 1, ?, ?, 'epub', 'application/epub+zip', 'Persuasion.epub')",
        listOf(id, source, url, file.sha256, file.size),
    )

    private fun SourceShelf.isMarked() = sql.query("SELECT 1 FROM sync_novels s WHERE ${LockerMarks.isDeleted("s")}") { true }.isNotEmpty()

    private fun checked(test: suspend (SourceShelf, BookLockerSync, NovelEntity) -> Unit) = SourceShelf(context).use { shelf ->
        runBlocking {
            val session = SyncSession("owner", "https://sync.test") { "token" }
            val books = BookLockerSync(
                RoomSyncDatabase(shelf.database), { locker }, shelf.files::original, shelf.files::place,
                imported = { address, name -> shelf.importer.importOriginal(address, name) },
                session = { session }, fileChanges = shelf.files.changes,
                importedByItself = { source, address, download, file, wanted -> shelf.importer.importByItself(source, address, download, file, wanted) },
            )
            SyncSchema.upgrade(shelf.sql)
            shelf.sql.execute(LOCKER_FILES)
            shelf.sql.execute("INSERT OR REPLACE INTO sync_state(id,account,deviceId,cursor,fullResync,generation) VALUES(1,'owner','d','c',0,1)")
            shelf.record(id, LocalBooks.SOURCE_ID, url, file)
            shelf.database.novelDao().upsert(NovelEntity(sourceId = LOCAL_SOURCE_ID, url = url, title = "My Persuasion", favorite = true, lastUpdated = 77))
            assertEquals(BookFetchResult.Fetched, books.fetchByItself(wanted))
            test(shelf, books, shelf.database.novelDao().getBySourceUrl(LOCAL_SOURCE_ID, url)!!)
        }
    }

    /** Whichever way a file comes, the marks of the account go on its chapters once they are stored, before it opens. */
    @Test fun theAccountsMarksFollowEveryWayABookComes() = SourceShelf(context).use { shelf ->
        runBlocking {
            val stored = ArrayList<Long>()
            val importer = BookImporter(context, shelf.database, shelf.images, shelf.files, applyPlaces = {
                stored += shelf.sql.query("SELECT COUNT(*) FROM chapters") { it.long(0)!! }.single()
            })
            val books = AccountModule.provideBookLockerSync(
                shelf.database, OkHttpClient(), shelf.files, importer,
                hidden = { error("Not asked") }, runner = { error("Not asked") }, account = { error("Not asked") },
            )
            @Suppress("UNCHECKED_CAST")
            fun <T> way(name: String) = BookLockerSync::class.java.getDeclaredField(name).apply { isAccessible = true }.get(books) as T
            val byItself = way<suspend (Long, String, File, NovelFile, (SyncSql) -> Boolean) -> Result<*>>("importedByItself")
            val byHand = way<suspend (String, String?) -> Result<*>>("imported")
            val ofSource = way<suspend (Long, String, File, String) -> Result<*>>("sourceImported")
            val folder = shelf.files.place(url)!!.parentFile!!.apply { mkdirs() }
            fun download(name: String) = File(folder, name).apply { writeBytes(epub) }
            SyncSchema.upgrade(shelf.sql)
            shelf.novel()

            byItself(LOCAL_SOURCE_ID, url, download("one.part"), file) { true }.getOrThrow()
            assertEquals(listOf(2L), stored)
            byHand(url, "Persuasion.epub").getOrThrow()
            assertEquals(listOf(2L, 2L), stored)
            ofSource(SourceShelf.SOURCE, SourceShelf.BOOK, download("two.part"), sha).getOrThrow()
            assertEquals(listOf(2L, 2L, 4L), stored)
        }
    }

    @Test fun firstTapWaitsForTheLocalPlace() = firstOpening(continued = false)

    @Test fun firstContinueRechecksTheChapterAndItsPlace() = firstOpening(continued = true)

    @Test fun continueAfterImportFinishesReplacesTheStaleChoice() = firstOpening(continued = true, finished = true)

    @Test fun theFirstOpeningKeepsARestoredItemAndOffer() = firstOpening(continued = true, restored = true)

    private fun firstOpening(continued: Boolean, restored: Boolean = false, finished: Boolean = false) = SourceShelf(context).use { shelf ->
        runBlocking {
            val room = RoomSyncDatabase(shelf.database)
            val reader = ActiveReaderTracker()
            val mirror = LibraryMirror(deferIfChapterActive = reader::deferIfActive, isChapterOpen = reader::isActive)
            val store = SqlSyncStore(room, mirror)
            val chapter = SyncIds.epubChapterUrl(url, "", "c1.xhtml")
            val target = SyncIds.chapterId(id, chapter)
            val at = Hlc(System.currentTimeMillis() - 5000, 0, "other")
            val resume = SyncRecord.Resume(id, target, seq = 3, hlc = at)
            SyncSchema.upgrade(shelf.sql)
            shelf.sql.execute(LOCKER_FILES)
            shelf.sql.execute("INSERT OR REPLACE INTO sync_state(id,account,deviceId,cursor,fullResync,generation) VALUES(1,'owner','d','c',0,1)")
            shelf.record(id, LocalBooks.SOURCE_ID, url, file)
            val novels = shelf.database.novelDao()
            novels.upsert(NovelEntity(sourceId = LOCAL_SOURCE_ID, url = url, title = "Book", favorite = true))
            val novel = novels.getBySourceUrl(LOCAL_SOURCE_ID, url)!!
            val dao = shelf.database.chapterDao()
            if (restored) {
                val row = dao.insertAll(listOf(ChapterEntity(novelId = novel.id, name = "Lyme", url = chapter,
                    chapterNumber = 2f, readAnchorItemIndex = 1, readAnchorItemOffset = 37))).single()
                shelf.sql.execute("INSERT INTO kept_places(chapterId,fraction,keptAt) VALUES(?,0.8,?)", listOf(row, at.wallMillis))
            }
            room.transaction { mirror.install(it) }
            mirror.seed(store)
            SqlSyncStore(room).transaction {
                if (!restored) put(SyncRecord.ChapterState(target, id, chapter, false, progress = ChapterProgress(.6), seq = 2, hlc = at), 1)
                put(resume, 1)
            }

            val committed = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val importer = BookImporter(context, shelf.database, shelf.images, shelf.files, applyPlaces = {
                committed.complete(Unit)
                release.await()
                mirror.seed(store, chunkSize = 1)
            })
            var requests = 0
            during = { requests++ }
            val books = BookLockerSync(room, { locker }, shelf.files::original, shelf.files::place,
                imported = { _, _ -> error("No second download") },
                session = { SyncSession("owner", "https://sync.test") { "token" } },
                importedByItself = importer::importByItself)
            val transfer = async { books.fetchByItself(wanted) }
            val opening = try {
                withTimeout(10_000) { committed.await() }
                val visible = withTimeout(10_000) { dao.getChapters(novel.id).first { it.size == 2 } }
                val tapped = visible.single { it.url == chapter }
                assertEquals(0f, tapped.readProgress)
                assertFalse(importer.awaitPlaces(novel.id + 1))
                val displayed = visible.first()
                if (continued) assertTrue(displayed.id != tapped.id)
                if (finished) {
                    release.complete(Unit)
                    assertEquals(BookFetchResult.Fetched, transfer.await())
                    assertFalse(importer.awaitPlaces(novel.id))
                    assertEquals(displayed, importer.continueAfterImport(displayed, readableBook = false) { error("Web chapter") })
                }
                async(start = CoroutineStart.UNDISPATCHED) {
                    val selected = if (continued) importer.continueAfterImport(displayed, readableBook = true) {
                        val rows = shelf.rows(novel)
                        selectContinueChapter(rows, resolveResume(LOCAL_SOURCE_ID, url, rows, null, null, resume))
                    } else tapped
                    val row = checkNotNull(selected)
                    val rows = LibraryAccess(shelf.database, MutableStateFlow(true)).openingChapters(row.novelId, importer)
                    val first = rows[checkNotNull(readerTarget(rows, row.url, row.id)).index]
                    reader.enter(first.id)
                    first
                }.also { opening ->
                    if (!finished) {
                        // Room serializes transactions. A premature classifiedList read would have run by now.
                        shelf.database.withTransaction { }
                        assertFalse(opening.isCompleted)
                        assertFalse(reader.isActive(tapped.id))
                    }
                }
            } finally {
                release.complete(Unit)
            }
            assertEquals(BookFetchResult.Fetched, transfer.await())
            val first = withTimeout(10_000) { opening.await() }
            assertEquals(chapter, first.url)
            if (restored) {
                assertEquals(1 to 37, first.readAnchorItemIndex to first.readAnchorItemOffset)
                assertEquals(.8, shelf.sql.query("SELECT fraction FROM kept_places WHERE chapterId=?", listOf(first.id)) { it.double(0)!! }.single(), 1e-6)
            } else assertEquals(.6f, first.readProgress, .0001f)
            assertEquals(1, requests)
            assertTrue(store.transaction { queued(0, 1000) }.none { ((it.edit as? SyncEdit.PutChapterState)?.progress?.fraction ?: 1.0) < .59 })
            reader.leave(first.id)
        }
    }

    @Test fun aFailedReconciliationLeavesNoWaitOrUnusableBook() = SourceShelf(context).use { shelf ->
        runBlocking {
            var attempted = false
            val importer = BookImporter(context, shelf.database, shelf.images, shelf.files, applyPlaces = { attempted = true; error("Offline") })
            val book = importer.importEpubBytes(epub, SourceShelf.SOURCE, SourceShelf.BOOK).getOrThrow()
            assertTrue(attempted)
            assertFalse(withTimeout(1_000) { importer.awaitPlaces(book.novelId) })
            assertEquals(2, shelf.database.chapterDao().getChaptersOnce(book.novelId).size)
        }
    }

    @Test fun aFailedRenameStillAppliesPlacesToTheCommittedChapters() = SourceShelf(context).use { shelf ->
        runBlocking {
            SyncSchema.upgrade(shelf.sql)
            val destination = shelf.files.place(url)!!
            assertTrue(destination.mkdir())
            val temp = File(destination.parentFile, "book.part").apply { writeBytes(epub) }
            var chapters = 0L
            val importer = BookImporter(context, shelf.database, shelf.images, shelf.files, applyPlaces = {
                chapters = shelf.sql.query("SELECT COUNT(*) FROM chapters") { it.long(0)!! }.single()
            })
            assertTrue(importer.importByItself(LOCAL_SOURCE_ID, url, temp, file) { true }.isFailure)
            assertEquals(2L, chapters)
        }
    }

    @Test fun aBookThatComesByItselfDoesNotMoveInTheLibrary() = checked { shelf, _, novel ->
        assertEquals("My Persuasion", novel.title)
        assertEquals(77L, novel.lastUpdated)
        assertEquals(0L, novel.lastReadAt)
        assertTrue(novel.favorite)
        assertEquals(2, shelf.rows(novel).size)
    }

    /** The chapters, the marks and the place stay with the deletion. The text has to be filled in again all the same. */
    @Test fun aDeletedImportKeepsItsChaptersAndGetsItsTextAgain() = checked { shelf, books, novel ->
        val chapters = shelf.database.chapterDao()
        val first = shelf.rows(novel).first()
        chapters.upsertAll(listOf(first.copy(read = true, readProgress = 0.4f)))
        val history = shelf.database.readingHistoryDao()
        history.upsert(ReadingHistoryEntity(sourcePackage = LOCAL_PKG, novelId = novel.id, novelUrl = url, novelTitle = "Persuasion",
            chapterUrl = first.url, chapterName = first.name, openedAt = 5, chapterId = first.id))
        assertEquals(first.id, history.getAll(false).first().single().chapterId)

        assertNull(shelf.importer.deleteImportDownload(url, books.copyChecks { it == "owner" }))
        assertNull(shelf.files.original(url))
        assertEquals(listOf(true, false), shelf.rows(novel).map { it.read })
        assertTrue(shelf.rows(novel).all { it.downloadStatus == 0 && shelf.text(it.id) == null })
        assertNull("History leads to the page of the book", history.getAll(false).first().single().chapterId)
        assertTrue(shelf.isMarked())
        assertEquals(BookFetchResult.Skipped, books.fetchByItself(wanted))

        assertTrue(books.download(url))
        val back = shelf.rows(novel)
        assertEquals(listOf(true, false), back.map { it.read })
        assertEquals(0.4f, back.first().readProgress)
        assertTrue(back.all { it.downloadStatus == 3 && shelf.text(it.id) != null })
        assertNotNull(shelf.files.original(url))
        assertEquals(first.id, history.getAll(false).first().single().chapterId)
        assertFalse(shelf.isMarked())
    }

    /** Another device removed the file from the Book Locker, or the rest of the library has not come yet. */
    @Test fun aDeletedImportKnowsWhetherItCanComeBack() = checked { shelf, books, _ ->
        assertNull(shelf.importer.deleteImportDownload(url, books.copyChecks { it == "owner" }))
        books.view(url)!!.let { assertTrue(it.cloudOnly && it.libraryKnown) }
        shelf.sql.execute("UPDATE sync_novels SET fileSha256=NULL, fileSize=NULL, fileFormat=NULL, fileMediaType=NULL, fileName=NULL")
        books.view(url)!!.let { assertTrue(!it.local && !it.inCloud && it.libraryKnown) }
        shelf.sql.execute("UPDATE sync_state SET fullResync=1")
        assertFalse(books.view(url)!!.libraryKnown)
    }

    /** What the reader does while the file is on its way is known when it is written. */
    @Test fun whatChangesMeanwhileLeavesNothingOfTheBook() = checked { shelf, books, _ ->
        for (change in listOf("UPDATE novels SET favorite=0", "DELETE FROM novels")) {
            shelf.files.original(url)?.delete()
            shelf.sql.execute("DELETE FROM chapter_content")
            shelf.sql.execute("DELETE FROM chapters")
            shelf.sql.execute("UPDATE novels SET favorite=1")
            during = { shelf.sql.execute(change) }
            assertEquals(change, BookFetchResult.Skipped, books.fetchByItself(wanted))
            assertNull(change, shelf.files.original(url))
            assertEquals(0, shelf.sql.query("SELECT 1 FROM chapters") { true }.size)
        }
        // A new row would have no category, and the book can be a hidden one.
        assertNull(shelf.database.novelDao().getBySourceUrl(LOCAL_SOURCE_ID, url))
    }

    /** Closed at any moment, the app has the whole book, or its next start finishes the deletion. */
    @Test fun theOriginalGoesOnlyOnceTheRestIsCommitted() = checked { shelf, books, novel ->
        val place = shelf.files.original(url)!!
        suspend fun restart() = BookFileStore(place.parentFile!!).reclaim(RoomSyncDatabase(shelf.database))
        shelf.sql.execute("CREATE TRIGGER stop BEFORE DELETE ON chapter_content BEGIN SELECT RAISE(ABORT, 'stop'); END")
        assertEquals(BookFileProblem.NOT_DELETED, shelf.importer.deleteImportDownload(url, books.copyChecks { it == "owner" }))
        shelf.sql.execute("DROP TRIGGER stop")
        restart()
        assertTrue(place.isFile)
        assertTrue(shelf.rows(novel).all { it.downloadStatus == 3 && shelf.text(it.id) != null })
        assertFalse(shelf.isMarked())

        assertNull(shelf.importer.deleteImportDownload(url, books.copyChecks { it == "owner" }))
        assertFalse(place.exists())
        // As if it was closed right before the file went.
        place.writeBytes(epub)
        restart()
        assertFalse(place.exists())
        assertTrue(shelf.isMarked())
    }

    @Test fun anImportThatFailsEndsTheDeletionAllTheSame() = checked { shelf, books, _ ->
        assertNull(shelf.importer.deleteImportDownload(url, books.copyChecks { it == "owner" }))
        val picked = File(context.cacheDir, "persuasion.epub").apply { writeBytes(epub) }
        val staged = shelf.importer.stage(Uri.fromFile(picked)).getOrThrow()
        staged.file!!.file.delete()
        assertTrue(shelf.importer.commit(staged).isFailure)
        assertFalse(shelf.isMarked())
        assertEquals(BookFetchResult.Fetched, books.fetchByItself(wanted))
    }

    /** Files picked on the page of this book, whose file is not here. */
    private suspend fun picking(shelf: SourceShelf, books: BookLockerSync, test: suspend (BookImportFlow) -> Unit) {
        assertNull(shelf.importer.deleteImportDownload(url, books.copyChecks { it == "owner" }))
        importing(shelf, asked = url, onStored = { books.localChanged(LOCAL_SOURCE_ID, it) }, test = test)
    }

    /** On one thread with the [test], as in the app. Without a book that is [asked] for, as in the library. */
    private suspend fun importing(
        shelf: SourceShelf, asked: String?, unlocked: MutableStateFlow<Boolean> = MutableStateFlow(false),
        onStored: (String) -> Unit = {}, test: suspend (BookImportFlow) -> Unit,
    ) {
        val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
        try {
            withTimeout(30_000) { test(BookImportFlow(scope, shelf.importer, LibraryAccess(shelf.database, unlocked), asked, onStored)) }
        } finally {
            scope.cancel()
        }
    }

    private suspend fun BookImportFlow.pick(bytes: ByteArray, name: String = "picked.epub") {
        stage(Uri.fromFile(File(context.cacheDir, name).apply { writeBytes(bytes) }))
        staging.first { !it }
        importing.first { !it }
    }

    /** Every file of the books, also one that waits for an answer. */
    private fun SourceShelf.bookFiles() = files.place(url)!!.parentFile!!.walkTopDown().filter { it.isFile }.toSet()

    @Test fun theRightFileBringsTheTextBackToItsPage() = checked { shelf, books, novel ->
        val before = shelf.rows(novel)
        shelf.database.chapterDao().upsertAll(listOf(before.first().copy(read = true, readProgress = 0.4f)))
        picking(shelf, books) { flow ->
            during = { throw BookNotFoundException(id, "None") }
            assertFalse(books.download(url))
            assertEquals(BookTransfer.Failed(BookFileProblem.NOT_FOUND, upload = false), books.view(url)!!.transfer)
            val version = books.version.value

            flow.pick(epub)
            assertNull("No question for the book itself", flow.pending.value)
            assertNull(flow.message.value)
            assertTrue("The page looks again", books.version.value > version)
            books.view(url)!!.let { assertTrue(it.local && it.transfer == null) }
            val after = shelf.rows(novel)
            assertEquals(before.map { it.id }, after.map { it.id })
            assertEquals(listOf(true, false), after.map { it.read })
            assertEquals(0.4f, after.first().readProgress)
            assertTrue(after.all { it.downloadStatus == 3 && shelf.text(it.id) != null })
            assertFalse(shelf.isMarked())
        }
    }

    @Test fun anotherFileIsImportedAndThePageStays() = checked { shelf, books, novel ->
        val other = SourceShelf.epub(listOf("Longbourn" to "Mr. Bennet."))
        val otherUrl = "epub:sha256:" + LocalBooks.sha256(other.inputStream())
        val novels = shelf.database.novelDao()
        picking(shelf, books) { flow ->
            flow.pick(other)
            assertEquals(otherUrl, flow.pending.value?.url)
            assertNull("It is asked about first", novels.getBySourceUrl(LOCAL_SOURCE_ID, otherUrl))
            flow.confirm()
            flow.importing.first { !it }
            val message = flow.message.value as BookImportMessage.Imported
            assertEquals(otherUrl to false, message.url to message.alreadyInLibrary)
            assertEquals(context.getString(R.string.library_import_added, message.title), message.text(context.resources))
            assertTrue(novels.getBySourceUrl(LOCAL_SOURCE_ID, otherUrl)!!.favorite)

            assertFalse(books.view(url)!!.local)
            assertTrue(shelf.rows(novel).all { it.downloadStatus == 0 && shelf.text(it.id) == null })
            assertTrue(shelf.isMarked())
        }
    }

    /** An import from before a file was its key. Title and length do not show that it is the picked file. */
    @Test fun aFileJoinsAnOldImportOnlyByItsText() = checked { shelf, books, _ ->
        val novels = shelf.database.novelDao()
        val chapters = shelf.database.chapterDao()
        picking(shelf, books) { flow ->
            for ((title, stored) in listOf("Notes" to null, "Diary" to "The rain stopped.")) {
                val old = "txt:$title"
                val id = novels.upsert(NovelEntity(sourceId = LOCAL_SOURCE_ID, url = old, title = title))
                val row = chapters.insertAll(listOf(ChapterEntity(novelId = id, url = "$old/0", name = title, chapterNumber = 1f,
                    read = true, readProgress = 0.4f, wordCount = 3))).single()
                if (stored != null) chapters.setDownloadedContent(row, encodeChapterContent(listOf(NovelPage(0, PageContent.Text(stored)))), 3)
                shelf.database.readingHistoryDao().upsert(ReadingHistoryEntity(sourcePackage = LOCAL_PKG, novelId = id, novelUrl = old, novelTitle = title,
                    chapterUrl = "$old/0", chapterName = title, openedAt = 1))
                fun entry() = shelf.sql.query("SELECT novelUrl, chapterUrl FROM reading_history WHERE novelId = ?", listOf(id)) { it.text(0) to it.text(1) }.single()
                val before = Triple(novels.getById(id), chapters.getChaptersOnce(id), entry())

                flow.pick((stored ?: "A train arrived.").toByteArray(), "$title.txt")
                flow.confirm()
                flow.importing.first { !it }
                val added = novels.getBySourceUrl(LOCAL_SOURCE_ID, (flow.message.value as BookImportMessage.Imported).url)!!
                val marks = shelf.rows(added).map { it.read to it.readProgress }
                if (stored == null) {
                    assertTrue("A book of its own", added.id != id)
                    assertEquals(listOf(false to 0f), marks)
                    assertEquals("The old one is left alone", before, Triple(novels.getById(id), chapters.getChaptersOnce(id), entry()))
                } else {
                    assertEquals(id, added.id)
                    assertEquals(listOf(true to 0.4f), marks)
                    assertEquals(added.url to "${added.url}/1", entry())
                }
            }
        }
    }

    /** An EPUB from before a file was its key. Its text is what the file gives now, so only the addresses change. */
    @Test fun anOldImportKeepsItsPictures() = SourceShelf(context).use { shelf ->
        runBlocking {
            val bytes = SourceShelf.epub(listOf("Kellynch" to "Sir Walter Elliot.", "Lyme" to "The Cobb."), picture = "Lyme")
            val picked = File(context.cacheDir, "persuasion.epub").apply { writeBytes(bytes) }
            val parsed = EpubParser.parse(picked, null)
            val chapters = shelf.database.chapterDao()
            val old = "epub:old"
            val id = shelf.database.novelDao().upsert(NovelEntity(sourceId = LOCAL_SOURCE_ID, url = old, title = parsed.title, author = parsed.author, favorite = true))
            parsed.readingOrder().forEachIndexed { n, entry ->
                val chapter = parsed.chapters[entry.chapter!!]
                val row = chapters.insertAll(listOf(ChapterEntity(novelId = id, url = "$old/$n", name = entry.title, chapterNumber = n + 1f, downloadStatus = 3))).single()
                chapters.upsertContent(ChapterContentEntity(row, encodeChapterContent(chapter.novelPages())))
                shelf.images.saveLocalImages(id, "$old/$n", chapter.illustrations())
            }
            fun pictures(chapter: ChapterEntity, revision: String?) =
                (0..5).count { shelf.images.localImageFile(id, chapter.url, it, revision) != null }
            val before = chapters.getChaptersOnce(id)
            assertEquals(1, before.sumOf { pictures(it, null) })

            val staged = shelf.importer.stage(Uri.fromFile(picked)).getOrThrow()
            assertEquals(id, shelf.importer.commit(staged).getOrThrow().novelId)
            val after = chapters.getChaptersOnce(id)
            assertEquals(before.map { it.id }, after.map { it.id })
            assertEquals(1, after.sumOf { pictures(it, shelf.database.chapterDownloadStateDao().find(it.id)?.cacheRevision) })
            assertEquals("Nothing is left at the old addresses", 0, before.sumOf { pictures(it, null) })
        }
    }

    /** In the library and on the page of another book. */
    @Test fun whileSomethingIsLockedTheMessageTellsNothingOfIt() = checked { shelf, _, _ ->
        val novels = shelf.database.novelDao()
        val hidden = shelf.database.categoryDao().upsert(CategoryEntity(name = "Private", isHidden = true))
        for (asked in listOf(null, url)) {
            val unlocked = MutableStateFlow(true)
            importing(shelf, asked, unlocked) { flow ->
                suspend fun add(bytes: ByteArray): BookImportMessage.Imported {
                    flow.pick(bytes)
                    flow.confirm()
                    flow.importing.first { !it }
                    return flow.message.value as BookImportMessage.Imported
                }
                val (inside, outside, new) = listOf("Inside", "Outside", "New").map { SourceShelf.epub(listOf(it to "For $asked.")) }
                val named = add(inside)
                assertEquals(context.getString(R.string.library_import_added, named.title), named.text(context.resources))
                novels.updateCategory(novels.getBySourceUrl(LOCAL_SOURCE_ID, named.url)!!.id, hidden)
                add(outside)
                assertEquals(context.getString(R.string.library_import_already_added), add(outside).text(context.resources))

                unlocked.value = false
                for (file in listOf(new, inside, outside)) {
                    val message = add(file)
                    assertEquals(BookImportMessage.Imported(null, message.url, alreadyInLibrary = false), message)
                    assertEquals(context.getString(R.string.content_description_in_library), message.text(context.resources))
                }
                assertEquals(hidden, novels.getBySourceUrl(LOCAL_SOURCE_ID, named.url)!!.categoryId)
            }
        }
    }

    /** It closes for a book that is not hidden too, or closing would tell which one is. */
    @Test fun lockingClosesThePreviewOfAnyFile() = checked { shelf, _, _ ->
        val novels = shelf.database.novelDao()
        val hidden = shelf.database.categoryDao().upsert(CategoryEntity(name = "Private", isHidden = true))
        val (inside, new) = listOf("Inside", "New").map { SourceShelf.epub(listOf(it to "Some text.")) }
        importing(shelf, asked = null) { flow ->
            flow.pick(inside)
            flow.confirm()
            flow.importing.first { !it }
            novels.updateCategory(novels.getBySourceUrl(LOCAL_SOURCE_ID, (flow.message.value as BookImportMessage.Imported).url)!!.id, hidden)
        }
        val files = shelf.bookFiles()
        val unlocked = MutableStateFlow(false)
        for (asked in listOf(null, url)) for (file in listOf(inside, new)) importing(shelf, asked, unlocked) { flow ->
            unlocked.value = true
            flow.pick(file)
            assertNotNull(flow.pending.value)
            unlocked.value = false
            flow.pending.first { it == null }
            assertEquals(files, shelf.bookFiles())

            unlocked.value = true
            flow.stage(Uri.fromFile(File(context.cacheDir, "picked.epub")))
            unlocked.value = false
            flow.staging.first { !it }
            assertNull("Locked while it was read", flow.pending.value)
            assertEquals(files, shelf.bookFiles())

            flow.pick(file)
            assertNotNull("Picked while locked", flow.pending.value)
            flow.cancel()
            assertNull(flow.message.value)
        }
    }

    /** The lock closes the preview of the first one, so the second can be picked while that is written. */
    @Test fun aFilePickedDuringAnImportComesAfterIt() = checked { shelf, _, _ ->
        val (one, two) = listOf("One", "Two").map { SourceShelf.epub(listOf(it to "Some text.")) }
        val unlocked = MutableStateFlow(true)
        importing(shelf, asked = null, unlocked) { flow ->
            flow.pick(one)
            val first = flow.pending.value!!.url
            flow.confirm()
            flow.writing.first { it }
            unlocked.value = false
            flow.pending.first { it == null }
            flow.pick(two)
            assertEquals("epub:sha256:" + LocalBooks.sha256(two.inputStream()), flow.pending.value?.url)
            val novel = shelf.database.novelDao().getBySourceUrl(LOCAL_SOURCE_ID, first)!!
            assertTrue(shelf.rows(novel).all { shelf.text(it.id) != null })
            flow.confirm()
            flow.importing.first { !it }
            assertTrue(shelf.database.novelDao().getBySourceUrl(LOCAL_SOURCE_ID, (flow.message.value as BookImportMessage.Imported).url)!!.id != novel.id)
        }
    }

    /** Leaving for the picker can lock the categories. The file of the page's own book shows nothing and still arrives. */
    @Test fun lockingDoesNotStopTheFileThatWasAskedFor() = checked { shelf, books, novel ->
        assertNull(shelf.importer.deleteImportDownload(url, books.copyChecks { it == "owner" }))
        val unlocked = MutableStateFlow(true)
        importing(shelf, url, unlocked) { flow ->
            flow.stage(Uri.fromFile(File(context.cacheDir, "picked.epub").apply { writeBytes(epub) }))
            unlocked.value = false
            flow.staging.first { !it }
            flow.importing.first { !it }
            assertTrue(shelf.rows(novel).all { shelf.text(it.id) != null })
        }
    }

    @Test fun aCancelledImportLeavesNothing() = checked { shelf, books, novel ->
        val other = SourceShelf.epub(listOf("Longbourn" to "Mr. Bennet."))
        picking(shelf, books) { flow ->
            val files = shelf.bookFiles()
            flow.pick(other)
            assertEquals("The picked file waits", files.size + 1, shelf.bookFiles().size)
            flow.cancel()
            assertNull(flow.pending.value)
            assertNull(flow.message.value)
            assertEquals(files, shelf.bookFiles())
            assertEquals(listOf(novel.url), shelf.sql.query("SELECT url FROM novels") { it.text(0)!! })
            assertFalse(books.view(url)!!.local)
        }
    }

    /** The page tells it, and the next file can still bring the book back. */
    @Test fun anImportThatFailsOnThePageCanBeTriedAgain() = checked { shelf, books, novel ->
        picking(shelf, books) { flow ->
            flow.pick("No book".toByteArray())
            assertNull((flow.message.value as BookImportMessage.Failed).url)

            shelf.sql.execute("CREATE TRIGGER stop BEFORE INSERT ON chapter_content BEGIN SELECT RAISE(ABORT, 'stop'); END")
            flow.pick(epub)
            assertEquals(url, (flow.message.value as BookImportMessage.Failed).url)
            assertNull(flow.pending.value)
            assertNull("A file without its text would leave the page empty", shelf.files.original(url))
            shelf.sql.execute("DROP TRIGGER stop")

            flow.pick(epub)
            assertNull(flow.message.value)
            assertTrue(shelf.rows(novel).all { shelf.text(it.id) != null })
        }
    }

    /** The question said that the Book Locker has another edition. Yes means neither of them. */
    @Test fun aConfirmedDeletionIsAlsoOfTheEditionTheQuestionNamed() = checked { shelf, books, _ ->
        val source = shelf.novel()
        shelf.fetch(epub)
        val other = file.copy(sha256 = "f".repeat(64))
        held = other
        val checks = books.copyChecks { it == "owner" }
        val question = shelf.importer.deleteSourceDownload(SourceShelf.SOURCE, source.url, sha, copies = checks)!!
        assertEquals(BookLockerSync.DeleteQuestion(BookLockerSync.DeleteWarning.OTHER_EDITION, other.sha256), question)
        assertNull(shelf.importer.deleteSourceDownload(SourceShelf.SOURCE, source.url, sha, confirmed = true, copies = checks, holds = question.holds))
        // A sync with the old record ends before the one that brings it.
        LockerMarks.settle(shelf.sql)
        shelf.record(SyncIds.novelId(SourceShelf.SOURCE, source.url), SourceShelf.SOURCE, source.url, other)
        assertTrue(shelf.isMarked())
    }

    @Test fun theOnlyCopyIsNotDeleted() = checked { shelf, books, novel ->
        held = null
        assertEquals(BookFileProblem.NOT_FOUND, shelf.importer.deleteImportDownload(url, books.copyChecks { it == "owner" }))
        held = file.copy(size = file.size + 1)
        assertEquals(BookFileProblem.DAMAGED, shelf.importer.deleteImportDownload(url, books.copyChecks { it == "owner" }))
        held = file
        assertEquals(BookFileProblem.NOT_DELETED, shelf.importer.deleteImportDownload(url, books.copyChecks { false }))
        for ((status, reason) in listOf<Pair<() -> BookLockerStatus, BookFileProblem>>(
            { BookLockerStatus(false, 0, 0) } to BookFileProblem.UNAVAILABLE,
            { throw BookLockerUnavailableException("No storage") } to BookFileProblem.UNAVAILABLE,
            { throw SyncRemoteException(RemoteFailure.ACCOUNT_UNAVAILABLE, "Refused") } to BookFileProblem.UNAVAILABLE,
            { throw IOException("No network") } to BookFileProblem.FAILED,
        )) {
            answer = status
            assertEquals(reason, shelf.importer.deleteImportDownload(url, books.copyChecks { it == "owner" }))
        }
        assertNotNull(shelf.files.original(url))
        assertFalse(shelf.rows(novel).any { shelf.text(it.id) == null })
    }
}
