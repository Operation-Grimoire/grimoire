package io.grimoire.app.data.sync

import io.grimoire.app.data.book.BookFileStore
import io.grimoire.app.data.book.BookImportFailure
import io.grimoire.app.data.book.BookNotWantedException
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.book.UnreadableBookException
import io.grimoire.app.data.book.newSourceFile
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.BookDownload
import io.grimoire.reading.sync.BookFetchQueue
import io.grimoire.reading.sync.BookFetchResult
import io.grimoire.reading.sync.BookFetchRule
import io.grimoire.reading.sync.BookFetchState
import io.grimoire.reading.sync.BookFileMismatchException
import io.grimoire.reading.sync.BookLockerRemote
import io.grimoire.reading.sync.BookLockerStatus
import io.grimoire.reading.sync.BookNotFoundException
import io.grimoire.reading.sync.BookNotWrittenException
import io.grimoire.reading.sync.BookRest
import io.grimoire.reading.sync.BookTransferException
import io.grimoire.reading.sync.BookUpload
import io.grimoire.reading.sync.DeletedBookFile
import io.grimoire.reading.sync.FetchPause
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.NovelFile
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Random

/** What comes by itself from the Book Locker, on the app's tables: `docs/sync.md`, "By itself". */
class LockerShelfTest {
    @get:Rule val folder = TemporaryFolder()

    private val install = LibraryInstall(StandInRemote(), Random(1), Random(2))
    private val root by lazy { folder.newFolder("books") }
    private val files by lazy { BookFileStore(root) }
    private val locker = Locker()
    private var session: SyncSession? = SyncSession("owner", "https://sync.test") { "token" }
    private var unlocked = true
    private var unreadable: Throwable? = null
    private var free = 50_000_000_000L
    private var online = true
    private var outOfTime = false
    private var on = true
    private var beforeStoring: suspend () -> Unit = {}
    private var synced = 1L
    private var time = 1_000_000L
    private var seq = 0L

    /** Which of the two importers took each book. */
    private val quietly = ArrayList<String>()
    private val asked = ArrayList<String>()

    private val books by lazy {
        BookLockerSync(
            install.database, { locker }, files::original, files::place,
            imported = { url, _ -> asked += url; store(LOCAL_SOURCE_ID, url) },
            session = { session },
            sourceImported = { source, url, file, sha -> asked += url; storeSource(source, url, file, sha) },
            unlocked = { unlocked },
            // As `BookImporter.importByItself`: the question comes again with the write.
            importedByItself = { source, url, temp, file, wanted ->
                withContext(NonCancellable) {
                    beforeStoring()
                    if (!install.database.transaction { wanted(it) }) Result.failure<Unit>(Exception(BookNotWantedException()))
                    else if (source != LOCAL_SOURCE_ID) storeSource(source, url, temp, file.sha256).also { quietly += url }
                    else store(source, url).onSuccess { temp.renameTo(files.place(url)!!) }.also { quietly += url }
                }
            },
        )
    }

    private val shelf by lazy {
        LockerShelf(
            install.database, files::original, { books.transfers.value }, { books.fetchByItself(it) }, { books.fetchFailed() },
            free = { free }, hasNetwork = { online }, goesOn = { on && session != null }, syncedAt = { synced }, isOutOfTime = { outOfTime }, now = { time },
        )
    }

    private fun run() = runBlocking { withTimeout(30_000) { BookFetchQueue(shelf, { time }, { 1.0 }).run() } }
    private fun look() = runBlocking { BookFetchQueue(shelf, { time }, { 1.0 }).look() }

    private fun store(source: Long, url: String): Result<Unit> = runCatching {
        unreadable?.let { throw it }
        val novel = install.long("SELECT id FROM novels WHERE sourceId=? AND url=?", source, url)!!
        val chapter = install.long("SELECT id FROM chapters WHERE novelId=?", novel)
            ?: install.save(ChapterEntity(novelId = novel, name = "One", url = "$url/1"))
        install.exec("INSERT OR REPLACE INTO chapter_content(chapterId,content) VALUES(?,'text')", chapter)
        install.exec("UPDATE chapters SET downloadStatus=3 WHERE id=?", chapter)
    }

    private fun storeSource(source: Long, url: String, file: File, sha: String): Result<Unit> = runCatching {
        unreadable?.let { throw it }
        val name = newSourceFile()
        file.copyTo(files.place(name)!!.also { it.parentFile!!.mkdirs() })
        install.exec(
            "INSERT OR REPLACE INTO novel_files(novelId,sha256,size,format,mediaType,autoUpload,storedAs) " +
                "SELECT id,?,?,'epub','application/epub+zip',0,? FROM novels WHERE sourceId=? AND url=?", sha, file.length(), name, source, url,
        )
        store(source, url).getOrThrow()
    }

    private inner class Book(name: String, val source: Long = LocalBooks.SOURCE_ID, content: String = "The text of $name") {
        var bytes = content.toByteArray()
        var file = fileOf(bytes)
        val url = if (source == LocalBooks.SOURCE_ID) "epub:sha256:${file.sha256}" else "/$name"
        val id = SyncIds.novelId(source, url)
        val row get() = if (source == LocalBooks.SOURCE_ID) LOCAL_SOURCE_ID else source

        val isReadable get() = install.long(
            "SELECT 1 FROM chapter_content t JOIN chapters c ON c.id=t.chapterId JOIN novels n ON n.id=c.novelId WHERE n.sourceId=? AND n.url=?", row, url,
        ) != null && original?.readBytes()?.contentEquals(bytes) == true
        val original get() = if (source == LocalBooks.SOURCE_ID) files.original(url) else
            install.text("SELECT f.storedAs FROM novel_files f JOIN novels n ON n.id=f.novelId WHERE n.sourceId=? AND n.url=?", source, url)?.let(files::original)

        /** As a sync brings it. */
        fun arrives(at: Long = 1, inLibrary: Boolean = true) = apply {
            install.sync { put(SyncRecord.Novel(id, source, url, inLibrary, 1, seq = ++seq, hlc = Hlc(at, 0, "dev"), file = file), 1) }
            if (install.long("SELECT 1 FROM novels WHERE sourceId=? AND url=?", row, url) == null) {
                install.save(NovelEntity(sourceId = row, url = url, title = url, favorite = inLibrary))
            }
            locker.holds[id] = file to bytes
        }

        /** Another device opened it, and this one has no chapters to show that on. */
        fun lastReadElsewhere(at: Long) = apply {
            install.sync { put(SyncRecord.Resume(id, SyncIds.chapterId(id, "$url/1"), null, ++seq, Hlc(at, 0, "other"), "One", null), 1) }
        }

        fun lastRead(at: Long) = apply { install.exec("UPDATE novels SET lastReadAt=? WHERE sourceId=? AND url=?", at, row, url) }
        fun member(now: Boolean) = install.exec("UPDATE novels SET favorite=? WHERE sourceId=? AND url=?", if (now) 1 else 0, row, url)

        /** "Delete download", as `BookImporter` does it. */
        fun deleteDownload(known: Boolean = true) = runBlocking {
            val here = original
            install.database.transaction { sql ->
                LockerMarks.deleted(sql, id, here?.let { LocalBooks.sha256(it.inputStream()) }, known)
                sql.execute("DELETE FROM chapter_content WHERE chapterId IN (SELECT c.id FROM chapters c JOIN novels n ON n.id=c.novelId WHERE n.sourceId=? AND n.url=?)", listOf(row, url))
                sql.execute("DELETE FROM novel_files WHERE novelId IN (SELECT id FROM novels WHERE sourceId=? AND url=?)", listOf(row, url))
            }
            here?.delete()
        }

        /** Another device sends another edition. */
        fun changesTo(content: String) {
            bytes = content.toByteArray()
            file = fileOf(bytes)
            arrives(at = 2)
        }
    }

    private fun fileOf(bytes: ByteArray) = NovelFile(LocalBooks.sha256(bytes.inputStream()), bytes.size.toLong(), "epub", "application/epub+zip", "Book.epub")

    private fun signIn(account: String = "owner") {
        session = SyncSession(account, "https://sync.test") { "token" }
        install.sync { saveState(SyncState(account, "device", cursor = "c", fullResync = false)) }
    }

    private fun marks(sql: (SyncSql) -> Unit) = runBlocking { install.database.transaction { sql(it) } }
    private fun synced(completedPull: Boolean) = runBlocking { books.synced(SyncReport(completedPull = completedPull)) }
    private fun leftovers() = root.walk().filter { it.isFile && it.name.endsWith(".part") }.toList()
    private fun problem(book: Book) = runBlocking { (books.view(book.url, book.row)?.transfer as? BookTransfer.Failed)?.problem }

    @Test fun theBooksComeInTheirOrderAndAreReadable() {
        signIn()
        val old = Book("old").arrives(at = 10)
        val new = Book("new", source = 7).arrives(at = 90)
        val read = Book("read").arrives(at = 1).lastRead(500)
        assertEquals(BookFetchState.Done(null), run())
        assertEquals(listOf(read, new, old).map { it.id }, locker.calls)
        for (book in listOf(old, new, read)) assertTrue(book.url, book.isReadable)
        assertEquals(listOf(read, new, old).map { it.url }, quietly)
        assertTrue(asked.isEmpty())
        assertTrue(books.transfers.value.isEmpty())
        run()
        assertEquals("Nothing is asked for twice", 3, locker.calls.size)
    }

    @Test fun aBookReadOnAnotherDeviceComesBeforeOneAddedLater() {
        signIn()
        val read = Book("read").arrives(at = 10).lastReadElsewhere(900)
        val added = Book("added").arrives(at = 500)
        run()
        assertEquals(listOf(read.id, added.id), locker.calls)
    }

    @Test fun halfALibraryBringsNothing() {
        install.sync { saveState(SyncState("owner", "device", cursor = "c", fullResync = true)) }
        Book("a").arrives()
        assertEquals(BookFetchState.Done(null), run())
        signIn()
        assertTrue(look() is BookFetchState.Next)
    }

    @Test fun aDeletedBookStaysAwayUntilAnotherFileComesOrSomebodyAsks() {
        signIn()
        for (book in listOf(Book("import").arrives(), Book("source", source = 7).arrives())) {
            run()
            assertTrue(book.isReadable)
            book.deleteDownload()
            fun staysAway(why: String) {
                synced(completedPull = true)
                assertEquals(why, BookFetchState.Done(null), run())
                assertFalse(why, book.isReadable)
            }
            staysAway("sync")
            book.arrives(at = 50)
            staysAway("another change of the record")
            marks(LockerMarks::signedOut)
            signIn("other")
            staysAway("another account")
            signIn()
            book.member(false)
            staysAway("removed")
            book.member(true)
            staysAway("added")

            // A tap counts, also when nothing comes of it.
            locker.failure = { BookTransferException(503, "store") }
            assertFalse(runBlocking { books.download(if (book.source == LocalBooks.SOURCE_ID) book.url else book.id) })
            locker.failure = { null }
            run()
            assertTrue(book.isReadable)
        }
        val source = Book("source", source = 7)
        source.deleteDownload()
        source.changesTo("Second edition")
        run()
        assertTrue(source.isReadable)
    }

    @Test fun aDeletionNamesTheFileHereAndTheOneInTheBookLocker() {
        signIn()
        val book = Book("source", source = 7).arrives()
        run()
        book.changesTo("Second edition")
        assertEquals("A file here is never replaced", BookFetchState.Done(null), run())
        book.deleteDownload()
        run()
        assertFalse(book.isReadable)
        assertNull(book.original)
    }

    @Test fun aDeletionWhileTheRecordIsOldIsCompletedByTheNextSync() {
        signIn()
        val book = Book("source", source = 7).arrives()
        run()
        book.deleteDownload(known = false)
        // Another device sent this one before the deletion here. Only a pull to its end is sure to bring it.
        synced(completedPull = false)
        book.changesTo("Second edition")
        assertEquals(BookFetchState.Done(null), run())
        synced(completedPull = true)
        assertEquals(BookFetchState.Done(null), run())
        book.changesTo("Third edition")
        run()
        assertTrue(book.isReadable)
    }

    @Test fun theUpdateBringsWhatIsMissingAndLeavesWhatWasDeleted() {
        signIn()
        val deleted = Book("deleted", source = 7).arrives()
        install.save(ChapterEntity(novelId = 1, name = "One", url = "/deleted/1", read = true))
        val never = Book("never", source = 7).arrives()
        val import = Book("import").arrives()
        install.save(ChapterEntity(novelId = 3, name = "One", url = "${import.url}/1"))
        val here = Book("here", source = 7).arrives()
        storeSource(7, here.url, File(root, "x").apply { writeBytes(here.bytes) }, here.file.sha256).getOrThrow()

        // The start after the update spreads the devices over an hour.
        install.exec("DROP TABLE locker_marks")
        repeat(2) { marks { LockerMarks.update(it, { time }, { 1.0 }) } }
        assertEquals(BookFetchState.Paused(time + 3_600_000), run())
        time += 3_600_000
        run()
        assertFalse(deleted.isReadable)
        assertTrue(never.isReadable)
        assertTrue(import.isReadable)
        assertEquals(setOf(never.id, import.id), locker.calls.toSet())
        synced(completedPull = true)
        deleted.changesTo("Second edition")
        run()
        assertTrue("Another file is another book", deleted.isReadable)
    }

    @Test fun theUpdateAlsoMarksABookOutsideTheLibrary() {
        signIn()
        val book = Book("source", source = 7).arrives()
        install.save(ChapterEntity(novelId = 1, name = "One", url = "/source/1"))
        book.member(false)
        install.exec("DROP TABLE locker_marks")
        marks { LockerMarks.update(it, { time }, { 0.0 }) }
        book.member(true)
        assertEquals(BookFetchState.Done(null), run())
        assertFalse(book.isReadable)
    }

    /** The version before did not know of the second edition when the book was deleted there. */
    @Test fun theFirstPullAfterTheUpdateBringsNoDeletedBookBack() {
        signIn()
        val book = Book("source", source = 7).arrives()
        val first = String(book.bytes)
        install.save(ChapterEntity(novelId = 1, name = "One", url = "/source/1"))
        install.exec("DROP TABLE locker_marks")
        marks { LockerMarks.update(it, { time }, { 0.0 }) }
        book.changesTo("Second edition")
        synced(completedPull = true)
        run()
        assertFalse(book.isReadable)
        book.changesTo(first)
        run()
        assertFalse("The file it knew then", book.isReadable)
        book.changesTo("Third edition")
        run()
        assertTrue(book.isReadable)
    }

    @Test fun anotherAccountEndsNoDeletionWhoseFileIsNotKnown() {
        signIn()
        install.save(NovelEntity(sourceId = 7, url = "/unknown", title = "Unknown", favorite = true))
        install.save(ChapterEntity(novelId = 1, name = "One", url = "/unknown/1"))
        install.exec("DROP TABLE locker_marks")
        marks { LockerMarks.update(it, { time }, { 0.0 }) }
        signIn("other")
        synced(completedPull = true)
        install.exec("DELETE FROM sync_novels")
        signIn()
        val unknown = Book("unknown", source = 7).arrives()
        run()
        assertFalse(unknown.isReadable)
        synced(completedPull = true)
        run()
        assertFalse(unknown.isReadable)
        unknown.changesTo("Another edition")
        run()
        assertTrue(unknown.isReadable)
    }

    /** A backup or a slow first sync can fill the library before anything here is asked. */
    @Test fun aNewInstallIsNoUpdateWhateverItsLibraryHolds() {
        signIn()
        val book = Book("source", source = 7).arrives()
        install.save(ChapterEntity(novelId = 1, name = "One", url = "/source/1"))
        marks { LockerMarks.update(it, { time }, { 1.0 }) }
        run()
        assertTrue(book.isReadable)
    }

    @Test fun aNewDeviceWaitsAMinuteAtMostAndOnlyOnce() {
        signIn()
        marks { LockerMarks.begin(it, now = time, random = 1.0) }
        Book("a").arrives()
        assertEquals(BookFetchState.Paused(time + 60_000), look())
        time += 60_000
        marks { LockerMarks.begin(it, now = time, random = 1.0) }
        assertTrue(look() is BookFetchState.Next)
    }

    @Test fun aLockedHiddenBookComesAndNobodyIsTold() {
        signIn()
        val book = Book("secret", source = 7).arrives()
        val shelfId = install.save(CategoryEntity(name = "Shelf", isHidden = true))
        install.exec("UPDATE novels SET categoryId=?", shelfId)
        unlocked = false
        assertFalse(runBlocking { shelf.isAnyWaiting(unlocked = false) })
        assertTrue(runBlocking { shelf.isAnyWaiting(unlocked = true) })
        assertFalse("A tap needs the lock open", runBlocking { books.download(book.id) })
        run()
        assertTrue(book.isReadable)
        assertNull(runBlocking { books.view(book.url, 7) })
        Book("open").arrives()
        assertTrue(runBlocking { shelf.isAnyWaiting(unlocked = false) })
    }

    @Test fun nothingIsSaidOfABookWhoseCategoryIsStillComing() {
        signIn()
        val book = Book("secret").arrives()
        install.exec("UPDATE sync_novels SET categoryId='cat_private' WHERE id=?", book.id)
        install.exec("UPDATE sync_state SET scanDirty=1")
        free = 0
        assertEquals("No line for a full device", BookFetchState.Done(null), look())
        free = 50_000_000_000L
        assertEquals(BookFetchState.Done(null), run())
        assertTrue(locker.calls.isEmpty())

        // The page with the category comes, and another one is missing yet.
        unlocked = false
        val category = install.save(CategoryEntity(name = "Private", isHidden = true))
        install.exec("INSERT INTO sync_category_rows(localId,id) VALUES(?,'cat_private')", category)
        install.exec("UPDATE novels SET categoryId=?", category)
        assertFalse(runBlocking { shelf.isAnyWaiting(unlocked = false) })
        run()
        assertTrue(book.isReadable)
    }

    @Test fun aBookWhoseCategoryIsGoneComesAfterTheLastPage() {
        signIn()
        val book = Book("a").arrives()
        install.exec("UPDATE sync_novels SET categoryId='cat_gone' WHERE id=?", book.id)
        run()
        assertTrue(book.isReadable)
    }

    @Test fun aFullDeviceStopsAllAndKeepsNothing() {
        signIn()
        val book = Book("a").arrives()
        free = BookFetchRule.KEPT_FREE_BYTES + 3 * book.file.size - 1
        assertEquals(listOf(book.id), (run() as BookFetchState.Full).waiting.map { it.novelId })
        assertTrue(locker.calls.isEmpty())
        free++
        locker.failure = { BookNotWrittenException(IOException("ENOSPC")) }
        assertTrue(run() is BookFetchState.Full)
        assertNull(book.original)
        assertTrue(leftovers().isEmpty())
        locker.failure = { null }
        assertEquals(BookFetchState.Done(null), run())
        assertTrue(book.isReadable)
    }

    @Test fun theWrongFileIsTriedOnceMoreAfterASyncAndThenRests() {
        signIn()
        val bad = Book("bad").arrives(at = 9)
        val good = Book("good").arrives(at = 1)
        locker.failure = { id -> BookFileMismatchException("hash").takeIf { id == bad.id } }
        run()
        assertTrue("The next book goes on", good.isReadable)
        assertNull("Once can be an old record", problem(bad))
        assertEquals(1, locker.calls.count { it == bad.id })
        time += 1000
        synced = time
        assertEquals(BookFetchState.Done(time + 3_600_000), run())
        assertEquals(2, locker.calls.count { it == bad.id })
        assertEquals(BookFileProblem.DAMAGED, problem(bad))
        assertTrue(leftovers().isEmpty())
        // For a person it is tried at once.
        locker.failure = { null }
        assertTrue(runBlocking { books.download(bad.url) })
        assertNull(problem(bad))
    }

    @Test fun aFileThatIsNoBookSaysWhyAndIsNotAskedForAgain() {
        signIn()
        val book = Book("a").arrives()
        val source = Book("b", source = 7).arrives()
        unreadable = UnreadableBookException(BookImportFailure.NO_TEXT, "empty")
        // An open page reads the book again with each change that is told.
        val page = CoroutineScope(Dispatchers.Default)
        val shown = MutableStateFlow<BookFileProblem?>(null)
        page.launch { books.version.collect { shown.value = problem(source) } }
        assertEquals(BookFetchState.Done(null), run())
        runBlocking { withTimeout(5000) { shown.first { it == BookFileProblem.NO_TEXT } } }
        page.cancel()
        for (each in listOf(book, source)) {
            assertEquals(BookFileProblem.NO_TEXT, problem(each))
            assertNull(each.original)
        }
        time += 90L * 24 * 3_600_000
        synced = time
        run()
        assertEquals(2, locker.calls.size)
    }

    @Test fun aMissingFileWaitsForAnotherRecord() {
        signIn()
        val book = Book("a").arrives()
        locker.failure = { BookNotFoundException(it, "None") }
        run()
        assertNull(problem(book))
        synced = ++time
        assertEquals(BookFetchState.Done(null), run())
        book.arrives(at = 5)
        locker.failure = { null }
        run()
        assertTrue(book.isReadable)
    }

    @Test fun withoutANetworkNothingFailed() {
        signIn()
        Book("a").arrives()
        online = false
        locker.failure = { BookTransferException(null, "gone") }
        assertEquals(BookFetchState.Stopped, run())
        online = true
        assertTrue(look() is BookFetchState.Next)
        // A silent service is one that everybody waits for.
        assertEquals(BookFetchState.Paused(time + 2000), run())
        assertEquals(FetchPause.Reason.BUSY, runBlocking { shelf.pause() }?.reason)
    }

    @Test fun aBookThatLeavesMeanwhileIsNotStored() {
        signIn()
        for (book in listOf(Book("import"), Book("source", source = 7))) {
            book.arrives()
            locker.during = { book.member(false) }
            run()
            assertFalse(book.isReadable)
            assertNull(book.original)
        }
        assertTrue(leftovers().isEmpty())
        assertTrue(quietly.isEmpty())
    }

    @Test fun theAccountThatLeavesEndsIt() {
        signIn()
        val book = Book("a").arrives()
        Book("b").arrives()
        locker.during = { session = null; books.reset(); awaitCancellation() }
        assertEquals(BookFetchState.Stopped, run())
        assertEquals(1, locker.calls.size)
        assertNull(book.original)
    }

    /** The switch, a metered network and the battery saver all end the worker. */
    @Test fun aStoppedRunKeepsNothingAndIsNoFailedTry() = runBlocking {
        signIn()
        val book = Book("a").arrives()
        val begun = CompletableDeferred<Unit>()
        // The socket is closed under the read, which looks like a broken connection.
        locker.during = { begun.complete(Unit); try { awaitCancellation() } finally { throw BookTransferException(null, "Socket closed") } }
        val worker = async(Dispatchers.Default) { BookFetchQueue(shelf, { time }, { 1.0 }).run() }
        begun.await()
        assertEquals(mapOf(book.url to BookTransfer.Downloading), books.transfers.value)
        withTimeout(5000) { worker.cancelAndJoin() }
        assertTrue(books.transfers.value.isEmpty())
        assertTrue(leftovers().isEmpty())
        assertNull(book.original)
        assertTrue(look() is BookFetchState.Next)
    }

    /** The switch goes off while a large book is read: it cannot be cancelled there, and is not stored. */
    @Test fun aRunThatIsStoppedBeforeTheBookIsStoredKeepsNothing() = runBlocking {
        signIn()
        for (book in listOf(Book("import"), Book("source", source = 7))) {
            book.arrives()
            val begun = CompletableDeferred<Unit>()
            val goOn = CompletableDeferred<Unit>()
            beforeStoring = { begun.complete(Unit); goOn.await() }
            val worker = async(Dispatchers.Default) { BookFetchQueue(shelf, { time }, { 1.0 }).run() }
            withTimeout(5000) { begun.await() }
            worker.cancel()
            delay(300)
            goOn.complete(Unit)
            withTimeout(5000) { worker.join() }
            assertFalse(book.isReadable)
            assertNull(book.original)
            book.member(false)
        }
        assertTrue(quietly.isEmpty())
        assertTrue(leftovers().isEmpty())
    }

    @Test fun aBookThatTakesLongerThanTheSystemGivesRests() = runBlocking {
        signIn()
        val large = Book("large").arrives(at = 9)
        val small = Book("small").arrives(at = 1)
        val begun = CompletableDeferred<Unit>()
        locker.during = { begun.complete(Unit); awaitCancellation() }
        val worker = async(Dispatchers.Default) { BookFetchQueue(shelf, { time }, { 1.0 }).run() }
        begun.await()
        outOfTime = true
        withTimeout(5000) { worker.cancelAndJoin() }
        outOfTime = false
        locker.during = {}
        assertEquals(BookFetchState.Done(time + 3_600_000), run())
        assertTrue(small.isReadable)
        assertFalse(large.isReadable)
    }

    @Test fun aTapTakesTheTransferOver() = runBlocking {
        signIn()
        for (book in listOf(Book("import"), Book("source", source = 7))) {
            book.arrives()
            val begun = CompletableDeferred<Unit>()
            val goOn = CompletableDeferred<Unit>()
            locker.during = { begun.complete(Unit); goOn.await() }
            locker.calls.clear()
            quietly.clear()
            val worker = async(Dispatchers.Default) { BookFetchQueue(shelf, { time }, { 1.0 }).run() }
            begun.await()
            assertTrue(books.view(book.url, book.row)!!.byItself)
            val tap = async(Dispatchers.Default) { books.download(if (book.source == LocalBooks.SOURCE_ID) book.url else book.id) }
            withTimeout(5000) { while (!books.isTakenOver) delay(5) }
            // The network is metered now, and the worker has to go.
            withTimeout(5000) { worker.cancelAndJoin() }
            goOn.complete(Unit)
            assertTrue(withTimeout(5000) { tap.await() })
            assertTrue(book.isReadable)
            assertEquals(listOf(book.id), locker.calls)
            assertEquals(listOf(book.url), quietly)
            locker.during = {}
        }
    }

    /** What is stored is the file of the record, whoever waits for it, and a deletion after the tap is the last word. */
    @Test fun aTransferThatWasTakenOverIsAskedAboutOnceMore() = runBlocking {
        signIn()
        suspend fun tapped(book: Book, meanwhile: () -> Unit): Boolean {
            book.arrives()
            val begun = CompletableDeferred<Unit>()
            val goOn = CompletableDeferred<Unit>()
            locker.during = { begun.complete(Unit); goOn.await() }
            locker.calls.clear()
            val worker = async(Dispatchers.Default) { BookFetchQueue(shelf, { time }, { 1.0 }).run() }
            withTimeout(5000) { begun.await() }
            val tap = async(Dispatchers.Default) { books.download(if (book.source == LocalBooks.SOURCE_ID) book.url else book.id) }
            withTimeout(5000) { while (!books.isTakenOver) delay(5) }
            worker.cancelAndJoin()
            meanwhile()
            goOn.complete(Unit)
            return withTimeout(5000) { tap.await() }.also { locker.during = {} }
        }
        val replaced = Book("replaced", source = 7)
        assertTrue(tapped(replaced) { replaced.changesTo("Second edition") })
        assertTrue("The current file", replaced.isReadable)
        assertEquals(2, locker.calls.size)
        for (book in listOf(Book("import"), Book("source", source = 7))) {
            assertFalse(tapped(book) { book.deleteDownload() })
            assertFalse(book.isReadable)
            assertEquals(1, locker.calls.size)
        }
        assertTrue(leftovers().isEmpty())
    }

    @Test fun aDeletionDuringADownloadByHandWins() = runBlocking {
        signIn()
        for (book in listOf(Book("import"), Book("source", source = 7))) {
            book.arrives()
            locker.during = { book.deleteDownload() }
            assertFalse(books.download(if (book.source == LocalBooks.SOURCE_ID) book.url else book.id))
            assertFalse(book.isReadable)
            assertNull(book.original)
        }
        assertTrue(asked.isEmpty())
        assertTrue(leftovers().isEmpty())
    }

    @Test fun anotherBookThatIsTappedStartsAtOnce() = runBlocking {
        signIn()
        val first = Book("first").arrives(at = 9)
        val second = Book("second").arrives(at = 1)
        val begun = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        locker.during = { id -> if (id == first.id) { begun.complete(Unit); goOn.await() } }
        val worker = async(Dispatchers.Default) { BookFetchQueue(shelf, { time }, { 1.0 }).run() }
        begun.await()
        val goOnSecond = CompletableDeferred<Unit>()
        val begunSecond = CompletableDeferred<Unit>()
        locker.during = { begunSecond.complete(Unit); goOnSecond.await() }
        val tap = async(Dispatchers.Default) { books.download(second.url) }
        withTimeout(5000) { begunSecond.await() }
        assertFalse(books.view(second.url, second.row)!!.byItself)
        goOnSecond.complete(Unit)
        assertTrue(withTimeout(5000) { tap.await() })
        assertTrue(second.isReadable)
        goOn.complete(Unit)
        withTimeout(5000) { worker.await() }
        assertTrue(first.isReadable)
        assertEquals(listOf(first.id, second.id), locker.calls)
    }

    /** Chapters from before the app kept the file, and a file that lost its chapters, are for the reader to repair. */
    @Test fun whatIsHereInAnyWayIsLeftAsItIs() {
        signIn()
        val text = Book("text", source = 7).arrives()
        store(7, text.url).getOrThrow()
        text.changesTo("Second edition")
        val file = Book("file").arrives()
        files.place(file.url)!!.also { it.parentFile!!.mkdirs() }.writeBytes(file.bytes)
        assertEquals(BookFetchState.Done(null), run())
        assertTrue(locker.calls.isEmpty())
        assertEquals("text", install.text("SELECT content FROM chapter_content"))
        assertNull(text.original)
        assertFalse(file.isReadable)
    }

    @Test fun aFileThatIsReplacedMeanwhileIsNotKeptAndTheNewOneIsChosen() {
        signIn()
        for ((name, storing) in listOf("request" to false, "write" to true)) {
            val book = Book(name, source = 7).arrives(at = 1)
            val first = book.file
            var changed = false
            val change: suspend () -> Unit = { if (!changed) { changed = true; book.changesTo("A larger second edition of $name") } }
            if (storing) beforeStoring = change else locker.during = { change() }
            locker.calls.clear()
            run()
            assertTrue(name, book.isReadable)
            assertEquals(name, 2, locker.calls.size)
            assertTrue(name, book.original!!.length() > first.size)
        }
        assertTrue(leftovers().isEmpty())
    }

    /** The space was checked for the smaller one. */
    @Test fun aLargerFileThatTakesItsPlaceIsMeasuredAgain() {
        signIn()
        val book = Book("source", source = 7).arrives()
        free = BookFetchRule.KEPT_FREE_BYTES + 3 * book.file.size
        locker.during = { book.changesTo("A much longer second edition of the source") }
        assertTrue(run() is BookFetchState.Full)
        assertNull(book.original)
        assertEquals(1, locker.calls.size)
    }

    @Test fun aDeletionWinsOverADownloadThatWasChosenBefore() = runBlocking {
        signIn()
        for (source in listOf(LocalBooks.SOURCE_ID, 7L)) {
            val before = Book("before", source).arrives()
            val chosen = shelf.books().single { it.novelId == before.id }
            before.deleteDownload()
            locker.calls.clear()
            assertEquals(BookFetchResult.Skipped, shelf.fetch(chosen))
            assertTrue(locker.calls.isEmpty())

            for (storing in listOf(false, true)) {
                val during = Book("during $storing", source).arrives()
                if (storing) beforeStoring = { during.deleteDownload() } else locker.during = { during.deleteDownload() }
                run()
                beforeStoring = {}
                locker.during = {}
                assertFalse(during.isReadable)
                assertNull(during.original)
            }
        }
        assertTrue(quietly.isEmpty())
        assertTrue(leftovers().isEmpty())
    }

    @Test fun aLateAnswerTakesBackNoDeletionAndReachesNoOtherAccount() = runBlocking {
        signIn()
        val book = Book("a").arrives()
        locker.during = { book.deleteDownload() }
        locker.failure = { BookFileMismatchException("hash") }
        run()
        locker.during = {}
        locker.failure = { null }
        time += 30L * 24 * 3_600_000
        synced = time
        run()
        assertFalse(book.isReadable)
        assertNull(problem(book))

        // The account leaves: its waits go, and what was on its way for it is not written down for the next one.
        val other = Book("b").arrives()
        val chosen = shelf.books().single()
        shelf.setPause(FetchPause(FetchPause.Reason.REFUSED, 1, time, null))
        install.exec("DELETE FROM sync_state")
        install.exec("DELETE FROM sync_novels")
        marks(LockerMarks::signedOut)
        shelf.setPause(FetchPause(FetchPause.Reason.REFUSED, 1, time, null))
        val late = BookRest(BookRest.Reason.UNREADABLE, 1, time, chosen.recordSeq)
        shelf.rest(chosen, late)
        signIn("other")
        book.arrives()
        other.arrives()
        shelf.rest(chosen, late)
        run()
        assertTrue(other.isReadable)
        assertFalse("A deletion is of the device", book.isReadable)
    }

    @Test fun anImportAndASourceBookWithTheSameBytesAreTwoBooks() {
        signIn()
        val import = Book("import", content = "Same").arrives()
        val source = Book("source", source = 7, content = "Same").arrives()
        run()
        assertTrue(import.isReadable && source.isReadable)
        assertEquals(2, root.walk().count { it.isFile })
    }

    @Test fun whatSomebodyTookOutOfTheBookLockerIsNotAskedFor() {
        signIn()
        val book = Book("source", source = 7).arrives()
        install.exec(LOCKER_FILES)
        install.exec("INSERT INTO book_locker_files(account,novelId,state,deletedThrough) VALUES('owner',?,'local',?)", book.id, seq)
        assertEquals(BookFetchState.Done(null), run())
        book.arrives(at = 3)
        run()
        assertTrue(book.isReadable)
    }

    private inner class Locker : BookLockerRemote {
        val holds = HashMap<String, Pair<NovelFile, ByteArray>>()

        /** The sync id of each download asked for. */
        val calls: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())
        var failure: (String) -> Exception? = { null }
        var during: suspend (String) -> Unit = {}

        override suspend fun status() = BookLockerStatus(true, 0, 1_000_000)
        override suspend fun prepareUpload(file: NovelFile): BookUpload = error("Not asked")
        override suspend fun upload(file: NovelFile, open: () -> InputStream): Boolean = error("Not asked")
        override suspend fun prepareDownload(novelId: String): BookDownload = error("Not asked")
        override suspend fun deleteFile(novelId: String): DeletedBookFile = error("Not asked")

        override suspend fun download(novelId: String, target: File, expected: NovelFile?): NovelFile {
            calls += novelId
            val (file, bytes) = holds.getValue(novelId)
            during(novelId)
            failure(novelId)?.let { throw it }
            if (expected != null && expected != file) throw BookFileMismatchException("Another file")
            target.writeBytes(bytes)
            return file
        }
    }
}
