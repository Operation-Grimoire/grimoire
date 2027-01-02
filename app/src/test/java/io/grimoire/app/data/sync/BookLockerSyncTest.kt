package io.grimoire.app.data.sync

import io.grimoire.app.data.book.BookImportFailure
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.sync.BookLockerSync.DeleteWarning
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.auth.account.AccountCells
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.auth.account.CellStore
import io.grimoire.app.auth.account.FakeIdentity
import io.grimoire.reading.sync.BookFetchResult
import io.grimoire.reading.sync.FetchPause
import io.grimoire.reading.sync.BookFileChangedException
import io.grimoire.reading.sync.BookFileConflict
import io.grimoire.reading.sync.SyncBootstrap
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncFeatures
import io.grimoire.reading.sync.SyncState
import io.grimoire.reading.sync.WantedBook
import io.grimoire.app.data.book.BookFileStore
import io.grimoire.app.data.storage.RemovedBookFiles
import io.grimoire.app.data.storage.RemovedBookObserver
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncPause
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.EditResult
import io.grimoire.reading.sync.Rejection
import io.grimoire.reading.sync.BookFileTransport
import io.grimoire.reading.sync.SyncHttpResponse
import io.grimoire.reading.sync.SyncTransport
import io.grimoire.reading.sync.HttpBookLocker
import io.grimoire.reading.sync.BookDownload
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.ui.screen.browse.canUploadToBookLocker
import io.grimoire.app.ui.screen.browse.bookLockerCardState
import io.grimoire.app.ui.screen.browse.bookLockerCardVisible
import io.grimoire.reading.sync.BookFileBlockedException
import io.grimoire.reading.sync.BookFileMismatchException
import io.grimoire.reading.sync.BookFileRefusal
import io.grimoire.reading.sync.BookLockerRemote
import io.grimoire.reading.sync.BookLockerStatus
import io.grimoire.reading.sync.BookLockerUnavailableException
import io.grimoire.reading.sync.BookStorageExceededException
import io.grimoire.reading.sync.BookTransferException
import io.grimoire.reading.sync.BookUpload
import io.grimoire.reading.sync.DeletedBookFile
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.NovelFile
import io.grimoire.reading.sync.SourceFileConsent
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Random

/** [BookLockerSync] on the app's tables: what it uploads after a sync, and what a download makes of a book. */
class BookLockerSyncTest {
    @get:Rule val folder = TemporaryFolder()

    private val remote = StandInRemote()
    private val install: LibraryInstall = LibraryInstall(
        remote, Random(1), Random(2), sourceFileConsent = { sourceSync.sourceFileConsent("owner", it) },
    )
    private val locker = Locker()
    private var session: SyncSession? = SyncSession("owner", "https://sync.test") { "token" }
    private val imported = ArrayList<Pair<String, String?>>()
    private var importFailure: Throwable? = null
    private var changes = 0
    private var whileImporting: suspend () -> Unit = {}
    private val books by lazy { folder.newFolder("books") }

    private val sync = BookLockerSync(
        database = install.database,
        lockerFor = { locker },
        original = { url -> place(url)?.takeIf { it.isFile } },
        place = ::place,
        imported = { url, name ->
            whileImporting()
            importFailure?.let { failure ->
                if (failure is CancellationException) throw failure
                return@BookLockerSync Result.failure<Unit>(failure)
            }
            imported += url to name
            Result.success(Unit)
        },
        session = { session },
        changed = { changes++ },
        importedByItself = { _, url, temp, file, wanted ->
            check(install.database.transaction { wanted(it) })
            imported += url to file.fileName
            check(temp.renameTo(place(url)!!))
            Result.success(Unit)
        },
    )

    private fun place(url: String): File? = LocalBooks.parse(url)?.let { File(books, "${it.sha256}.${it.format.wire}") }

    private val bytes = "The whole of a book".toByteArray()
    private val sha = LocalBooks.sha256(bytes.inputStream())
    private val url = "epub:sha256:$sha"
    private val novelId = SyncIds.novelId(-1, url)
    private val file = NovelFile(sha, bytes.size.toLong(), "epub", "application/epub+zip", "Book 1.epub")
    private var seq = 0L

    private fun row(url: String = this.url, favorite: Boolean = true, title: String = "Book 1") =
        install.save(NovelEntity(sourceId = LOCAL_SOURCE_ID, url = url, title = title, favorite = favorite))

    private fun record(file: NovelFile? = null, inLibrary: Boolean = true, url: String = this.url) = install.sync {
        put(SyncRecord.Novel(SyncIds.novelId(-1, url), -1, url, inLibrary, 1, seq = ++seq, hlc = Hlc(1, 0, "dev"), file = file), 1)
    }

    private fun keep(content: ByteArray = bytes, url: String = this.url) = place(url)!!.writeBytes(content)

    private val wanted get() = WantedBook(novelId, sha, file.size, 0, 1, seq)

    /** With all of the account's library here. */
    private fun signedIn() = install.sync { saveState(SyncState("owner", "device", cursor = "c", fullResync = false)) }

    private fun upload(): List<SyncEdit> = runBlocking {
        val queued = ArrayList<SyncEdit>()
        sync.upload(session!!) { queued += it }
        queued
    }

    private fun view() = runBlocking { sync.view(url)!! }

    @Test fun aBookTheServiceHoldsWithoutItsFileIsUploadedAndItsFileQueued() {
        row()
        record()
        keep()
        assertEquals(listOf(SyncEdit.PutNovel(novelId, -1, url, file = file)), upload())
        assertEquals(listOf(file), locker.uploads)
        assertArrayEquals(bytes, locker.sent.single())
        assertNull(view().transfer)
        assertEquals(true, view().lockerEnabled)

        // Queued already: not again.
        install.sync { enqueue(SyncEdit.PutNovel(novelId, -1, url, file = file), Hlc(2, 0, "dev"), null) }
        assertEquals(emptyList<SyncEdit>(), upload())
        // Kept by the service: in the cloud, and not again.
        install.sync { dequeue(queued(0, 10).map { it.position }) }
        record(file)
        assertEquals(emptyList<SyncEdit>(), upload())
        assertTrue(view().inCloud)
        assertTrue(view().local)
        assertEquals(1, locker.uploads.size)
    }

    @Test fun onlyBooksInTheLibraryThatTheServiceKnowsAndThatAreHereGoUp() {
        // Not yet known to the service.
        row()
        keep()
        assertEquals(emptyList<SyncEdit>(), upload())
        // Known, but out of the library.
        record(inLibrary = false)
        assertEquals(emptyList<SyncEdit>(), upload())
        // In the library, and its file not here.
        record()
        place(url)!!.delete()
        assertEquals(emptyList<SyncEdit>(), upload())
        // A book from before keys is never asked about.
        row(url = "epub:legacy")
        assertEquals(emptyList<String>(), locker.calls)
        assertNull(runBlocking { sync.view("epub:legacy") })
    }

    @Test fun nothingGoesWhileTheAccountsLockerIsOff() {
        row(); record(); keep()
        locker.status = BookLockerStatus(false)
        assertEquals(emptyList<SyncEdit>(), upload())
        assertTrue(locker.uploads.isEmpty())
        assertEquals(false, view().lockerEnabled)
        assertNull(view().transfer)
        // A failure to ask is no reason to fail anything either.
        locker.statusFailure = BookTransferException(null, "No answer")
        assertEquals(emptyList<SyncEdit>(), upload())
    }

    @Test fun aFileThatCannotGoUpSaysWhyAndWaitsForAPerson() {
        row(); record(); keep()
        locker.uploadFailure = BookStorageExceededException(99, 100, "Full")
        assertEquals(emptyList<SyncEdit>(), upload())
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), view().transfer)
        // The next sync leaves it.
        locker.uploadFailure = null
        assertEquals(emptyList<SyncEdit>(), upload())
        assertTrue(locker.uploads.isEmpty())
        // Asked again, it goes.
        runBlocking { sync.uploadAgain(url) }
        assertEquals(1, changes)
        assertEquals(1, upload().size)

        for ((failure, problem) in listOf(
            BookFileBlockedException(novelId, "Taken down") to BookFileProblem.BLOCKED,
            BookLockerUnavailableException("Off") to BookFileProblem.UNAVAILABLE,
            BookTransferException(500, "Store") to BookFileProblem.FAILED,
            BookTransferException(503, "Store") to BookFileProblem.FAILED,
        )) {
            runBlocking { sync.uploadAgain(url) }
            locker.uploadFailure = failure
            assertEquals(emptyList<SyncEdit>(), upload())
            assertEquals(BookTransfer.Failed(problem, upload = true), view().transfer)
        }
    }

    @Test fun aFileTooLargeOrNotTheBooksIsNeverSent() {
        // 100 MB and one byte, as a sparse file.
        val big = "f".repeat(64)
        val bigUrl = "txt:sha256:$big"
        row(url = bigUrl); record(url = bigUrl)
        RandomAccessFile(place(bigUrl)!!, "rw").use { it.setLength(LocalBooks.MAX_FILE_SIZE + 1) }
        // The original here changed since it was imported: its name is no longer its hash.
        row(); record(); keep("Changed since".toByteArray())
        assertEquals(emptyList<SyncEdit>(), upload())
        assertTrue(locker.uploads.isEmpty())
        assertEquals(BookTransfer.Failed(BookFileProblem.TOO_LARGE, upload = true), sync.transfers.value[bigUrl])
        assertEquals(BookTransfer.Failed(BookFileProblem.DAMAGED, upload = true), view().transfer)
    }

    @Test fun aFileThatDoesNotFitTheLimitIsNotSent() {
        row(); record(); keep()
        locker.status = BookLockerStatus(true, 100, 100 + bytes.size.toLong() - 1)
        assertEquals(emptyList<SyncEdit>(), upload())
        assertTrue(locker.uploads.isEmpty())
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), view().transfer)
    }

    @Test fun aFileTheServiceRefusedSaysWhy() = runBlocking {
        sync.synced(SyncReport(fileRefusals = listOf(BookFileRefusal(novelId, file, BookFileRefusal.Reason.STORAGE_EXCEEDED, "book_storage"))))
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), sync.transfers.value[url])
        sync.synced(SyncReport(fileRefusals = listOf(BookFileRefusal(novelId, file, BookFileRefusal.Reason.INVALID_FILE, "invalid_file"))))
        assertEquals(BookTransfer.Failed(BookFileProblem.DAMAGED, upload = true), sync.transfers.value[url])
    }

    @Test fun importsWaitOnlyWhileInTheLibraryWithAnOriginalAndNoCloudCopy() {
        row(favorite = false)
        keep()
        assertFalse(view().uploadPending)
        install.exec("UPDATE novels SET favorite = 1")
        assertTrue(view().uploadPending)
        record(file)
        assertFalse(view().uploadPending)
        record(null)
        place(url)!!.delete()
        assertFalse(view().uploadPending)
    }

    @Test fun aFileThatLeftTheCloudIsNotUploadedAgainUntilAPersonAsks() {
        row(); keep()
        record(file)
        assertEquals(emptyList<SyncEdit>(), upload())
        // Deleted from the cloud on another device or the portal: the copy here stays, and stays here.
        record(null)
        assertEquals(emptyList<SyncEdit>(), upload())
        assertTrue(view().keptLocal)
        assertFalse(view().uploadPending)
        assertTrue(view().local)
        assertFalse(view().inCloud)
        assertTrue(locker.uploads.isEmpty())
        runBlocking { sync.uploadAgain(url) }
        assertFalse(view().keptLocal)
        assertEquals(1, upload().size)
    }

    /**
     * A restore on the website can return a book without its file. The page says so as soon
     * as the record is here, also when it came with a fetch, which uploads nothing.
     */
    @Test fun aBookRestoredWithoutItsFileCanBeUploadedAgainAtOnce() {
        row(); keep()
        record(file)
        assertEquals(emptyList<SyncEdit>(), upload())
        // Removed from the library, then restored to a version without a file.
        record(file, inLibrary = false)
        assertFalse(canUploadToBookLocker(view()))
        record(null)
        assertTrue(canUploadToBookLocker(view()))
        runBlocking { sync.uploadAgain(url) }
        assertEquals(1, changes)
        assertEquals(listOf(SyncEdit.PutNovel(novelId, -1, url, file = file)), upload())
        record(file)
        assertFalse(canUploadToBookLocker(view()))
    }

    @Test fun aFailedDownloadLeavesTheOriginalImportedWhileItWasWaiting() = runBlocking {
        row(); record(file)
        val store = BookFileStore(books)
        locker.onDownload = {
            // The picker commits the same file while the store is still deciding the GET.
            val staged = store.stage(bytes.inputStream())
            assertEquals(url, staged.novelUrl)
            assertTrue(store.keep(staged))
        }
        locker.downloadFailure = BookTransferException(503, "Unavailable")
        assertFalse(sync.download(url))
        assertArrayEquals(bytes, store.original(url)?.readBytes())
    }

    @Test fun requestingAnotherUploadBeforeTheNextPullDoesNotPromiseADeletedCopy() = runBlocking {
        row()
        keep()
        record(file)
        assertTrue(sync.removeFromCloud(url, displayed = view()))
        val removed = view()
        assertTrue(canUploadToBookLocker(removed))
        // There has been no pull since DELETE, and no upload can finish while offline.
        sync.uploadAgain(url, displayed = removed)
        assertTrue(locker.uploads.isEmpty())
        assertFalse(view().inCloud)
        assertTrue(view().uploadPending)
        assertTrue(upload().isEmpty())
        assertFalse(view().inCloud)
        seq = 8
        record(null)
        assertEquals(1, upload().size)
        assertFalse(view().inCloud)
        record(file)
        assertTrue(view().inCloud)
        assertFalse(view().uploadPending)
    }

    @Test fun aConfirmedImportDeletionOverridesTheOlderMirrorUntilTheNextPull() = runBlocking {
        row(); keep(); record(file)
        assertTrue(sync.removeFromCloud(url, displayed = view()))
        assertFalse(view().inCloud)
        assertTrue(view().keptLocal)
        assertTrue(canUploadToBookLocker(view()))
        seq = 9
        record(file)
        assertTrue(view().inCloud)
    }

    @Test fun removingFromTheCloudKeepsTheCopyHere() = runBlocking {
        row(); keep(); record(file)
        assertTrue(sync.removeFromCloud(url))
        assertEquals(listOf("delete $novelId"), locker.calls.filter { it.startsWith("delete") })
        assertEquals(1, changes)
        // The next pull clears the file; the copy here is not touched, nor uploaded again.
        record(null)
        assertEquals(emptyList<SyncEdit>(), upload())
        assertArrayEquals(bytes, place(url)!!.readBytes())
        assertTrue(view().keptLocal)
        assertFalse(view().uploadPending)
        // Gone already is as good.
        locker.deleteFailure = io.grimoire.reading.sync.BookNotFoundException(novelId, "None")
        assertTrue(sync.removeFromCloud(url))
        locker.deleteFailure = BookTransferException(null, "No answer")
        assertFalse(sync.removeFromCloud(url))
        assertEquals(BookTransfer.Failed(BookFileProblem.FAILED, upload = false), view().transfer)
    }

    @Test fun aDownloadMakesTheBookReadableOnlyFromTheRightBytes() = runBlocking {
        row(); record(file)
        assertTrue(view().cloudOnly)
        locker.downloadFailure = BookFileMismatchException("Another hash")
        assertFalse(sync.download(url))
        assertEquals(BookTransfer.Failed(BookFileProblem.DAMAGED, upload = false), view().transfer)
        assertTrue(imported.isEmpty())
        assertFalse(place(url)!!.exists())

        locker.downloadFailure = null
        assertTrue(sync.download(url))
        assertArrayEquals(bytes, place(url)!!.readBytes())
        assertEquals(listOf(url to "Book 1.epub"), imported)
        assertEquals(file, locker.expected)
        assertNull(view().transfer)
        assertFalse(view().cloudOnly)
        assertTrue(view().local)

        // Signed out: nothing moves.
        session = null
        assertFalse(sync.download(url))
        assertFalse(view().syncing)
    }

    private val bytes2 = "Another book, a little longer".toByteArray()
    private val sha2 = LocalBooks.sha256(bytes2.inputStream())
    private val url2 = "txt:sha256:$sha2"

    /** Two books waiting, this one first. */
    private fun twoBooks() {
        row(); record(); keep()
        row(url = url2); record(url = url2); keep(bytes2, url2)
    }

    @Test fun aLockerThatIsDownStopsTheRestUntried() {
        twoBooks()
        locker.failFor[sha] = BookLockerUnavailableException("Off")
        assertEquals(emptyList<SyncEdit>(), upload())
        assertEquals(BookTransfer.Failed(BookFileProblem.UNAVAILABLE, upload = true), sync.transfers.value[url])
        assertNull(sync.transfers.value[url2])
        assertEquals(listOf("status", "upload $sha"), locker.calls)
        // The next sync tries the other.
        assertEquals(listOf(url2), upload().map { (it as SyncEdit.PutNovel).novelUrl })
    }

    @Test fun eachUploadCountsTowardsTheLimitOfTheNext() {
        twoBooks()
        locker.status = BookLockerStatus(true, 0, bytes.size + bytes2.size - 1L)
        assertEquals(listOf(url), upload().map { (it as SyncEdit.PutNovel).novelUrl })
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), sync.transfers.value[url2])
        assertEquals(1, locker.uploads.size)
    }

    @Test fun aFileTheLockerHasAlreadyIsNotCountedTwice() {
        twoBooks()
        // The locker counts the first book's bytes already; the second fits exactly.
        locker.held += sha
        locker.status = BookLockerStatus(true, bytes.size.toLong(), bytes.size + bytes2.size.toLong())
        assertEquals(listOf(url, url2), upload().map { (it as SyncEdit.PutNovel).novelUrl })
        assertEquals(listOf(sha2), locker.uploads.map { it.sha256 })
        assertNull(sync.transfers.value[url2])
    }

    @Test fun aDownloadWhoseImportFailsRemovesThePlacedFileAndStaysCloudOnly() = runBlocking {
        row(); record(file)
        assertTrue(view().cloudOnly)
        importFailure = IllegalStateException("parse failed")
        assertFalse(sync.download(url))
        assertFalse(place(url)!!.exists())
        assertTrue(view().cloudOnly)
        assertEquals(BookTransfer.Failed(BookFileProblem.FAILED, upload = false), view().transfer)

        // Retrying once the import succeeds downloads and keeps the file.
        importFailure = null
        assertTrue(sync.download(url))
        assertTrue(place(url)!!.isFile)
        assertFalse(view().cloudOnly)
        assertNull(view().transfer)
    }

    @Test fun aDownloadGoesOnWhenThePageIsLeft() = runBlocking {
        row(); record(file)
        val begun = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        whileImporting = { begun.complete(Unit); goOn.await() }
        val page = launch(Dispatchers.Default) { sync.download(url) }
        begun.await()
        page.cancelAndJoin()
        goOn.complete(Unit)
        withTimeout(5_000) { sync.transfers.first { url !in it } }
        assertTrue(place(url)!!.isFile)
        assertEquals(listOf(url), imported.map { it.first })
    }

    @Test fun signingOutEndsADownload() = runBlocking {
        row(); record(file)
        val begun = CompletableDeferred<Unit>()
        whileImporting = { begun.complete(Unit); awaitCancellation() }
        val page = launch(Dispatchers.Default) { sync.download(url) }
        begun.await()
        sync.reset()
        withTimeout(5_000) { page.join() }
        assertEquals(emptyList<String>(), imported.map { it.first })
        assertFalse(place(url)!!.exists())
        assertEquals(emptyMap<String, BookTransfer>(), sync.transfers.value)
    }

    @Test fun ofTwoDownloadsOfABookThatComeAtOnceOneBegins() = runBlocking {
        row(); record(file)
        repeat(50) {
            val finish = CompletableDeferred<Unit>()
            whileImporting = { finish.await() }
            val refused = Channel<Unit>(Channel.UNLIMITED)
            val asked = List(4) { async(Dispatchers.Default) { sync.download(url).also { if (!it) refused.trySend(Unit) } } }
            withTimeout(5_000) { repeat(3) { refused.receive() } }
            finish.complete(Unit)
            assertEquals(1, asked.awaitAll().count { it })
            assertTrue(place(url)!!.isFile)
        }
    }

    @Test fun aCancelledImportDuringDownloadRemovesThePlacedFileAndClearsTransfer() = runBlocking {
        row(); record(file)
        importFailure = CancellationException("cancelled")
        var caught = false
        try {
            sync.download(url)
        } catch (_: CancellationException) {
            caught = true
        }
        assertTrue(caught)
        assertFalse(place(url)!!.exists())
        assertTrue(view().cloudOnly)
        assertNull(view().transfer)
    }

    @Test fun aFileTheLockerHasAlreadyStillLinksEvenAtTheStorageLimit() {
        twoBooks()
        // At 100% quota already: book 1 already exists on the locker so it still links; book 2 exceeds quota.
        locker.held += sha
        locker.status = BookLockerStatus(true, bytes.size.toLong(), bytes.size.toLong())
        assertEquals(listOf(url), upload().map { (it as SyncEdit.PutNovel).novelUrl })
        assertTrue(locker.uploads.isEmpty())
        assertNull(sync.transfers.value[url])
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), sync.transfers.value[url2])
    }

    @Test fun aStorageFullFailureStopsTheRestUntried() {
        twoBooks()
        locker.status = BookLockerStatus(true, 100, 100)
        assertEquals(emptyList<SyncEdit>(), upload())
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), sync.transfers.value[url])
        assertNull(sync.transfers.value[url2])
        assertEquals(BookLockerUsage(100, 100), view().storageUsage)
        assertEquals(listOf("status", "upload $sha"), locker.calls)

        // Subsequent background syncs do not hammer /v1/books/upload with remaining waiting books while storage is still full.
        assertEquals(emptyList<SyncEdit>(), upload())
        assertEquals(listOf("status", "upload $sha", "status"), locker.calls)
        assertNull(sync.transfers.value[url2])

        // Once fresh GET /v1/account shows room (e.g. plan upgrade or remote deletion), the latch clears automatically.
        locker.status = BookLockerStatus(true, 100, 100 + bytes2.size.toLong())
        assertEquals(listOf(url2), upload().map { (it as SyncEdit.PutNovel).novelUrl })
        assertEquals(BookLockerUsage(100, 100 + bytes2.size.toLong()), view().storageUsage)
    }

    @Test fun storageFullLatchClearsOnRemoveFromCloudAndResetClearsInMemoryState() = runBlocking {
        twoBooks()
        locker.status = BookLockerStatus(true, 100, 100)
        assertEquals(emptyList<SyncEdit>(), upload())
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), sync.transfers.value[url])
        assertEquals(true, view().lockerEnabled)
        assertEquals(BookLockerUsage(100, 100), view().storageUsage)

        // While latched at 100/100, another upload pass stops after status without attempting book 2.
        assertEquals(emptyList<SyncEdit>(), upload())
        assertEquals(listOf("status", "upload $sha", "status"), locker.calls)

        // Removing a book from cloud clears the latch and updates usage from DeletedBookFile.bookBytes,
        // even when GET /v1/account status has not changed from 100/100 yet.
        locker.deleteBookBytes = 40
        assertTrue(sync.removeFromCloud(url))
        assertEquals(BookLockerUsage(40, 100), view().storageUsage)
        assertEquals(emptyList<SyncEdit>(), upload())
        assertTrue("removeFromCloud must clear the latch so upload $sha2 is attempted", "upload $sha2" in locker.calls)

        // Reset (on sign-out / account switch) clears transfers, lockerEnabled, usage, and storage-full latch.
        sync.reset()
        assertTrue(sync.transfers.value.isEmpty())
        assertNull(view().lockerEnabled)
        assertNull(view().storageUsage)
        assertNull(view().transfer)
        locker.status = BookLockerStatus(true, 0, 1000)
        assertEquals(listOf(url2), upload().map { (it as SyncEdit.PutNovel).novelUrl })
    }

    @Test fun aSmallerBookStillUploadsWhenALargerBookExceedsStorage() {
        val largeBytes = ByteArray(60) { 'a'.code.toByte() }
        val largeSha = LocalBooks.sha256(largeBytes.inputStream())
        val largeUrl = "epub:sha256:$largeSha"
        val smallBytes = ByteArray(10) { 'b'.code.toByte() }
        val smallSha = LocalBooks.sha256(smallBytes.inputStream())
        val smallUrl = "txt:sha256:$smallSha"
        row(url = largeUrl, title = "Large"); record(url = largeUrl); keep(largeBytes, largeUrl)
        row(url = smallUrl, title = "Small"); record(url = smallUrl); keep(smallBytes, smallUrl)

        locker.status = BookLockerStatus(true, 50, 100)
        // Pass 1: Large (60 bytes) fails STORAGE_FULL at 50/100, breaking before Small (10 bytes).
        assertEquals(emptyList<SyncEdit>(), upload())
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), sync.transfers.value[largeUrl])
        assertNull(sync.transfers.value[smallUrl])

        // Pass 2: Status is still 50/100, but Small (10 bytes) fits (50 + 10 <= 100), so it uploads cleanly.
        assertEquals(listOf(smallUrl), upload().map { (it as SyncEdit.PutNovel).novelUrl })
        assertNull(sync.transfers.value[smallUrl])
    }

    @Test fun switchingAccountsInUploadClearsPriorInMemoryStateAndLatch() = runBlocking {
        twoBooks()
        locker.status = BookLockerStatus(true, 100, 100)
        assertEquals(emptyList<SyncEdit>(), upload())
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), sync.transfers.value[url])
        assertEquals(true, view().lockerEnabled)
        assertEquals(BookLockerUsage(100, 100), view().storageUsage)

        // Switching to a different account inside upload() clears the prior account's transfers, usage, and latch.
        val otherSession = SyncSession("other", "https://sync.test") { "other-token" }
        session = otherSession
        locker.status = BookLockerStatus(true, 0, 1000)
        val queued = ArrayList<SyncEdit>()
        sync.upload(otherSession) { queued += it }
        assertEquals(listOf(url, url2), queued.map { (it as SyncEdit.PutNovel).novelUrl })
        assertTrue(sync.transfers.value.isEmpty())
        assertEquals(BookLockerUsage(0, 1000), view().storageUsage)
    }

    @Test fun aRepeatedPauseRefreshesTheCardAfterALateStorageRefusal() = runBlocking {
        row(); keep(); record()
        locker.status = BookLockerStatus(true, 0, 0)
        assertTrue(sync.refreshStatus())
        val refusal = BookFileRefusal(novelId, file, BookFileRefusal.Reason.STORAGE_EXCEEDED, "book_storage")
        sync.synced(SyncReport(fileRefusals = listOf(refusal)))
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), view().transfer)
        val version = sync.version.value
        assertTrue(sync.refreshStatus())
        assertNull(view().transfer)
        assertTrue(sync.version.value > version)
    }

    @Test fun aStorageExceededPushRefusalLatchesUntilRoomOpens() = runBlocking {
        twoBooks()
        locker.status = BookLockerStatus(true, 100, 100)
        sync.synced(SyncReport(fileRefusals = listOf(BookFileRefusal(novelId, file, BookFileRefusal.Reason.STORAGE_EXCEEDED, "book_storage"))))
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), sync.transfers.value[url])

        // Next sync checks status, sees no room for book 2, and does not call /v1/books/upload.
        assertEquals(emptyList<SyncEdit>(), upload())
        assertEquals(listOf("status"), locker.calls)

        // Once room opens, book 2 uploads cleanly.
        locker.status = BookLockerStatus(true, 0, 1000)
        assertEquals(listOf(url2), upload().map { (it as SyncEdit.PutNovel).novelUrl })
    }

    @Test fun aTitleWithASlashIsOneFileName() {
        assertEquals("Fate-Zero.epub", BookLockerSync.uploadName("Fate/Zero", url))
        assertEquals("A-B-C.txt", BookLockerSync.uploadName("A\\B/C", url2))
        assertNull(BookLockerSync.uploadName("  ", url))
        assertNull(BookLockerSync.uploadName("Book", "epub:legacy"))
        row(title = "Fate/Zero")
        record()
        keep()
        val edits = upload()
        assertEquals("Fate-Zero.epub", (edits.single() as SyncEdit.PutNovel).file?.fileName)
        assertEquals("Fate-Zero.epub", locker.uploads.single().fileName)
    }

    @Test fun accountStorageRefreshesAfterUploadAndKeepsLastKnownOffline() = runBlocking {
        // Before any check, storage is unknown (null, never 0).
        assertNull(sync.accountStorage.value)

        // Initial page open fetches current status.
        locker.status = BookLockerStatus(true, 100_000L, 500_000_000L)
        assertTrue(sync.refreshStatus())
        assertEquals(
            AccountBookLocker("owner", enabled = true, usage = BookLockerUsage(100_000L, 500_000_000L)),
            sync.accountStorage.value,
        )

        // Idle sync with no upload and no pull does NOT poll status again.
        val callsBeforeIdle = locker.calls.count { it == "status" }
        sync.synced(SyncReport(pushed = 0, pulled = 0))
        assertEquals(callsBeforeIdle, locker.calls.count { it == "status" })

        // Upload a book, then synced(kept) immediately refreshes the new total from the server.
        row(); record(); keep()
        assertEquals(1, upload().size)
        locker.status = BookLockerStatus(true, 389_000L, 500_000_000L)
        record(file)
        sync.synced(SyncReport(pushed = 1, pulled = 0))
        assertEquals(
            AccountBookLocker("owner", enabled = true, usage = BookLockerUsage(389_000L, 500_000_000L)),
            sync.accountStorage.value,
        )

        // Going offline keeps the last known value instead of resetting to 0.
        locker.statusFailure = BookTransferException(null, "Offline")
        assertFalse(sync.refreshStatus())
        assertEquals(
            AccountBookLocker("owner", enabled = true, usage = BookLockerUsage(389_000L, 500_000_000L)),
            sync.accountStorage.value,
        )

        // Signing out clears accountStorage completely.
        sync.reset()
        assertNull(sync.accountStorage.value)
    }

    @Test fun disabledLockerClearsUsageAndDoesNotShowOnAccountPage() = runBlocking {
        locker.status = BookLockerStatus(enabled = false, bookBytes = null, bookStorageLimitBytes = null)
        assertTrue(sync.refreshStatus())
        assertEquals(AccountBookLocker("owner", enabled = false, usage = null), sync.accountStorage.value)
    }

    @Test fun signOutDuringInFlightRefreshDoesNotResurrectStaleStorageOrLeakAcrossAccounts() = runBlocking {
        row(); keep(); record()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<BookLockerStatus>()
        locker.onStatus = {
            started.complete(Unit)
            release.await()
        }

        val refreshJob = async { sync.refreshStatus() }
        started.await()
        // Account A signs out while GET /v1/account is in flight.
        session = null
        sync.reset()
        release.complete(BookLockerStatus(enabled = true, bookBytes = 420_000L, bookStorageLimitBytes = 500_000_000L))
        assertFalse(refreshJob.await())

        // Stale Account A response must not resurrect accountStorage or leak into Account B's BookFileView.
        assertNull(sync.accountStorage.value)
        session = SyncSession("account-b", "https://sync.test") { "token-b" }
        val viewForB = view()
        assertNull(viewForB.lockerEnabled)
        assertNull(viewForB.storageUsage)
    }

    @Test fun signOutDuringInFlightStorageExceededUploadDoesNotWriteStaleUsage() = runBlocking {
        row(); keep(); record()
        locker.status = BookLockerStatus(enabled = true, bookBytes = 0L, bookStorageLimitBytes = 500_000_000L)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        locker.onUpload = {
            started.complete(Unit)
            release.await()
            throw BookStorageExceededException(499_000_000L, 500_000_000L, "Full")
        }

        val uploadJob = async { sync.upload(session!!) {} }
        started.await()
        // User signs out while upload is in flight.
        session = null
        sync.reset()
        release.complete(Unit)
        uploadJob.await()

        assertNull(sync.accountStorage.value)
        session = SyncSession("account-b", "https://sync.test") { "token-b" }
        assertNull(view().storageUsage)
    }

    private var busy = false
    private var online = true
    private var afterConfirmation: () -> Unit = {}
    private val removed by lazy {
        RemovedBookFiles(install.database, BookFileStore(books), folder.root, sync,
            busy = { _, _, _ -> busy }, repair = { false })
    }

    private fun removedBook() {
        row(favorite = false)
        keep()
        install.exec("INSERT INTO sync_state(id,account,deviceId,fullResync,generation) VALUES(1,'owner','d',0,0)")
        record(file, inLibrary = false)
        install.save(ChapterEntity(novelId = 1, name = "First", url = "/1", read = true, readProgress = .38f, downloadStatus = 3))
        install.exec("INSERT INTO chapter_content(chapterId,content) VALUES(1,'text')")
        File(folder.root, "chapter_images/1").apply { mkdirs() }.resolve("picture").writeText("image")
        install.exec("UPDATE novels SET userRating = 8")
    }

    @Test fun activeTrialComesFromTheAccountAndClearsOnTheNextPaidStatus() = runBlocking {
        locker.status = BookLockerStatus(true, 20, 500_000_000, trial = true)
        assertTrue(sync.refreshStatus())
        assertEquals(true, sync.accountStorage.value?.usage?.trial)
        locker.status = locker.status.copy(trial = false)
        assertTrue(sync.refreshStatus())
        assertEquals(false, sync.accountStorage.value?.usage?.trial)
    }

    @Test fun disabledLockerAndWrongAccountBothKeepTheLocalCopy() = runBlocking {
        removedBook()
        removed.install()
        locker.status = BookLockerStatus(false)
        removed.sweep()
        assertTrue(place(url)!!.exists())
        install.exec("UPDATE novels SET favorite=1")
        install.exec("UPDATE novels SET favorite=0")
        locker.status = BookLockerStatus(true)
        session = SyncSession("other", "https://sync.test") { "token" }
        removed.sweep()
        assertTrue(place(url)!!.exists())
        assertEquals(0, locker.calls.count { it == "check" })
    }

    @Test fun aReaderKeepsTheWholeBookAcrossChapterChangesUntilItsLastWindowCloses() {
        val reader = io.grimoire.app.data.reading.ActiveReaderTracker()
        reader.openBook(url)
        reader.openBook(url)
        reader.enter(1)
        reader.leave(1)
        reader.closeBook(url)
        assertTrue(reader.bookIsOpen(url))
        reader.closeBook(url)
        assertFalse(reader.bookIsOpen(url))
    }

    @Test fun cloudDeletionReservesTheLocalCopyBeforeSendingAndUntilTheRemovalIsPulled() = runBlocking {
        removedBook()
        val deleting = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        locker.onDelete = { deleting.complete(Unit); finish.await() }
        val deletion = async { sync.removeFromCloud(url) }
        deleting.await()
        try {
            upload() // The previous cloud snapshot still shows a file.
            removed.sweep()
            assertTrue(place(url)!!.isFile)
            assertEquals("text", install.text("SELECT content FROM chapter_content"))
        } finally {
            finish.complete(Unit)
        }
        assertTrue(deletion.await())
    }

    @Test fun onlyAnUploadAfterConfirmedDeletionReleasesTheLocalCopy() = runBlocking {
        removedBook()
        install.exec("UPDATE novels SET favorite=1")
        removed.install()
        // Upgrading an existing installation must also protect the last local copy.
        install.exec("DROP TABLE book_locker_files")
        install.exec("CREATE TABLE book_locker_files (account TEXT, url TEXT, state TEXT, PRIMARY KEY(account,url))")
        assertTrue(sync.removeFromCloud(url)) // The service confirms revision 9.
        record(file) // A delayed pre-deletion edit to another field, still carrying the file.
        upload()
        install.exec("UPDATE novels SET favorite=0")
        removed.sweep()
        assertTrue(place(url)!!.isFile)
        assertFalse("check" in locker.calls)

        install.exec("UPDATE novels SET favorite=1")
        seq = 9
        record(file) // Another device puts the same file back at revision 10.
        upload()
        assertTrue(view().inCloud)
        install.exec("UPDATE novels SET favorite=0")
        removed.sweep()
        assertEquals(1, locker.calls.count { it == "check" })
        assertFalse(place(url)!!.exists())
    }

    @Test fun anUnansweredCloudDeletionKeepsTheReservationEvenIfAnotherEditArrives() = runBlocking {
        removedBook()
        locker.deleteFailure = BookTransferException(null, "No answer")
        assertFalse(sync.removeFromCloud(url))
        record(file, inLibrary = false)
        upload()
        removed.sweep()
        assertTrue(place(url)!!.isFile)
        assertFalse("check" in locker.calls)
    }

    @Test fun cloudDeletionCannotUseAStaleDialogAfterAutomaticCleanup() = runBlocking {
        removedBook()
        removed.sweep()
        assertFalse(place(url)!!.exists())
        assertFalse(sync.removeFromCloud(url))
        assertFalse("delete $novelId" in locker.calls)
    }

    @Test fun unrelatedTransfersDoNotRetryAFailedRemovalCheck() = runTest {
        removedBook()
        row(url = url2)
        record(file.copy(sha256 = sha2, size = bytes2.size.toLong(), format = "txt", mediaType = "text/plain"), url = url2)
        val synced = MutableSharedFlow<Unit>()
        val observer = RemovedBookObserver(removed, sync, flowOf(true), synced) { testScheduler.currentTime }
        afterConfirmation = { throw SyncRemoteException(RemoteFailure.UNAVAILABLE, retryAfterSeconds = 90) }
        backgroundScope.launch { observer.observe() }
        runCurrent()
        assertEquals(1, locker.calls.count { it == "check" })
        repeat(3) {
            assertTrue(sync.download(url2))
            runCurrent()
            sync.fetchFailed()
            runCurrent()
        }
        synced.emit(Unit)
        advanceTimeBy(89_999)
        runCurrent()
        assertEquals(1, locker.calls.count { it == "status" })
        assertEquals(1, locker.calls.count { it == "check" })
        assertTrue(place(url)!!.isFile)
        afterConfirmation = {}
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, locker.calls.count { it == "check" })
        assertFalse(place(url)!!.exists())
    }

    @Test fun aLastingRemovalFailureWaitsForSync() = lastingRemovalFailure(null)

    @Test fun aLastingRemovalFailureHonorsTheServiceWaitOncePerSync() = lastingRemovalFailure(90L)

    private fun lastingRemovalFailure(retryAfter: Long?) = runTest {
        removedBook()
        val synced = MutableSharedFlow<Unit>()
        val observer = RemovedBookObserver(removed, sync, flowOf(true), synced) { testScheduler.currentTime }
        afterConfirmation = { throw SyncRemoteException(RemoteFailure.UNAVAILABLE, retryAfterSeconds = retryAfter) }
        backgroundScope.launch { observer.observe() }
        runCurrent()
        assertEquals(1, locker.calls.count { it == "check" })
        if (retryAfter != null) {
            synced.emit(Unit)
            advanceTimeBy(retryAfter * 1000)
            assertEquals(1, locker.calls.count { it == "check" })
            runCurrent() // The one retry permitted by this sync also fails.
        }
        val attempts = if (retryAfter == null) 1 else 2
        advanceTimeBy(3_600_000)
        runCurrent()
        assertEquals(attempts, locker.calls.count { it == "check" })
        assertTrue(place(url)!!.isFile)
        afterConfirmation = {}
        synced.emit(Unit)
        runCurrent()
        assertEquals(attempts + 1, locker.calls.count { it == "check" })
        assertFalse(place(url)!!.exists())
    }

    @Test fun syncCanRetryButAnOldWaitCannotFollowAReaddedBook() = runTest {
        removedBook()
        val synced = MutableSharedFlow<Unit>()
        val observer = RemovedBookObserver(removed, sync, flowOf(true), synced) { testScheduler.currentTime }
        afterConfirmation = { throw SyncRemoteException(RemoteFailure.UNAVAILABLE) }
        backgroundScope.launch { observer.observe() }
        runCurrent()
        sync.fetchFailed()
        runCurrent()
        assertEquals(1, locker.calls.count { it == "check" })
        synced.emit(Unit)
        runCurrent()
        assertEquals(2, locker.calls.count { it == "check" })
        install.exec("UPDATE novels SET favorite=1")
        afterConfirmation = {}
        assertTrue(place(url)!!.isFile)
        // No sweep saw the return. Only the new removal serial distinguishes this request.
        install.exec("UPDATE novels SET favorite=0")
        sync.fetchFailed()
        runCurrent()
        assertEquals(3, locker.calls.count { it == "check" })
        assertFalse(place(url)!!.exists())
    }

    @Test fun anOlderRemovalIsCheckedOnceAndOnlyItsFilesGo() = runBlocking {
        removedBook()
        removed.install()
        assertEquals(bytes.size + 9L, removed.measure().bytes)
        removed.sweep()
        removed.install()
        removed.sweep()
        assertFalse(place(url)!!.exists())
        assertFalse(File(folder.root, "chapter_images/1").exists())
        assertEquals(0L, install.long("SELECT COUNT(*) FROM chapter_content"))
        assertEquals(1L, install.long("SELECT read FROM chapters"))
        assertEquals(38L, install.long("SELECT ROUND(readProgress * 100) FROM chapters"))
        assertEquals(8L, install.long("SELECT userRating FROM novels"))
        assertEquals(1, locker.calls.count { it == "check" })
        assertEquals(0L, removed.measure().bytes)
    }

    @Test fun removalWaitsForUseAndAnOldConfirmationCannotClearANewRemoval() = runBlocking {
        removedBook()
        install.exec("UPDATE novels SET favorite=1")
        removed.install()
        install.exec("UPDATE novels SET favorite=0")
        val first = removed.measure()
        busy = true
        removed.sweep()
        removed.clear(first)
        assertTrue(place(url)!!.isFile)
        busy = false
        afterConfirmation = { install.exec("UPDATE novels SET favorite=1") }
        removed.sweep()
        assertTrue(place(url)!!.isFile)
        install.exec("UPDATE novels SET favorite=0")
        removed.clear(first)
        assertTrue(place(url)!!.isFile)
        removed.clear(removed.measure())
        assertFalse(place(url)!!.exists())
    }

    @Test fun aChangedCloudRevisionNeedsItsOwnDownloadCheckEvenWithTheSameHash() = runBlocking {
        removedBook()
        afterConfirmation = { record(file, inLibrary = false) }
        removed.sweep()
        assertTrue(place(url)!!.isFile)
        afterConfirmation = {}
        removed.sweep()
        assertFalse(place(url)!!.exists())
        assertEquals(2, locker.calls.count { it == "check" })
    }

    @Test fun staleCloudMetadataAndChangedAccountsNeverAuthorizeCleanup() = runBlocking {
        removedBook()
        removed.install()
        online = false
        removed.sweep()
        assertTrue(place(url)!!.isFile)
        online = true
        afterConfirmation = { session = SyncSession("another", "https://sync.test") { "token" } }
        removed.sweep()
        assertTrue(place(url)!!.isFile)
        session = null
        removed.sweep()
        assertTrue(place(url)!!.isFile)
        assertEquals(bytes.size + 9L, removed.measure().bytes)
    }

    @Test fun sameLengthReplacementDuringConfirmationIsNeverDeleted() = runBlocking {
        removedBook()
        removed.install()
        afterConfirmation = { place(url)!!.writeBytes(ByteArray(bytes.size)) }
        removed.sweep()
        assertTrue(place(url)!!.isFile)
        assertEquals("text", install.text("SELECT content FROM chapter_content"))
    }

    @Test fun anUnconfirmedOrDamagedOriginalIsKeptUntilExplicitlyCleared() = runBlocking {
        removedBook()
        removed.install()
        place(url)!!.writeBytes(ByteArray(bytes.size))
        removed.sweep()
        assertTrue(place(url)!!.exists())
        assertEquals(0, locker.calls.count { it == "check" })
        removed.clear(removed.measure())
        assertFalse(place(url)!!.exists())
    }

    @Test fun noUploadNoAutomaticClearEvenOnLaterLaunches() = runBlocking {
        removedBook()
        record(null, inLibrary = false)
        removed.install()
        removed.sweep()
        removed.install()
        removed.sweep()
        assertEquals(0, locker.calls.count { it == "check" })
        assertTrue(place(url)!!.isFile)
        removed.clear(removed.measure())
        assertFalse(place(url)!!.exists())
    }

    @Test fun databaseFailureLeavesFilesAndTextTogetherAndAReaddCancelsCleanup() = runBlocking {
        removedBook()
        removed.install()
        install.exec("CREATE TRIGGER full BEFORE DELETE ON chapter_content BEGIN SELECT RAISE(ABORT, 'disk full'); END")
        assertTrue(runCatching { removed.sweep() }.isFailure)
        assertTrue(place(url)!!.isFile)
        assertEquals("text", install.text("SELECT content FROM chapter_content"))
        install.exec("DROP TRIGGER full")
        install.exec("UPDATE novels SET favorite=1")
        removed.sweep()
        assertTrue(place(url)!!.isFile)
    }

    @Test fun anotherBookUsingTheSameFileKeepsItEvenOnManualClear() = runBlocking {
        removedBook()
        removed.install()
        val question = removed.measure()
        install.save(NovelEntity(sourceId = 8, url = url, title = "Shared", favorite = true))
        removed.sweep()
        removed.clear(question)
        assertTrue(place(url)!!.isFile)
        assertEquals("text", install.text("SELECT content FROM chapter_content"))
    }

    @Test fun readdedAfterInterruptedClearRepairsFromTheOriginalEvenBeforeSignInIsReady() = runBlocking {
        removedBook()
        removed.install()
        install.exec("DELETE FROM chapter_content")
        install.exec("UPDATE removed_book_files SET state='clearing'")
        install.exec("UPDATE novels SET favorite=1")
        val offline = RemovedBookFiles(install.database, BookFileStore(books), folder.root, sync,
            busy = { _, _, _ -> false }, repair = { key ->
                assertEquals(url, key)
                assertArrayEquals(bytes, place(key)!!.readBytes())
                install.exec("INSERT INTO chapter_content(chapterId,content) VALUES(1,'repaired')")
                true
            })
        offline.sweep(ready = false)
        assertEquals("repaired", install.text("SELECT content FROM chapter_content"))
        assertEquals(0L, install.long("SELECT COUNT(*) FROM removed_book_files"))
        assertTrue(locker.calls.isEmpty())
    }

    @Test fun onlyAnOldAddressIsReplacedAtOnceAndOnlyOnAFreeNetwork() = runBlocking {
        row(); record(file)
        signedIn()
        var free = true
        suspend fun requests(
            failure: BookTransferException, byHand: Boolean = false, result: BookFetchResult = BookFetchResult.Pauses(FetchPause.Reason.BUSY),
        ): Int {
            locker.calls.clear()
            locker.downloadFailure = failure
            if (byHand) assertFalse(sync.download(url))
            else {
                assertEquals(result, sync.fetchByItself(wanted) { free })
                // The screen says nothing of a book that nobody asked for.
                assertNull(view().transfer)
            }
            assertFalse(place(url)!!.isFile)
            return locker.calls.count { it.startsWith("download ") }
        }
        val expired = BookTransferException(403, "Expired")
        val offline = BookTransferException(null, "Offline")
        assertEquals(2, requests(expired))
        locker.onDownload = { free = false }
        assertEquals("On mobile data nobody asked for it", 1, requests(expired, result = BookFetchResult.Stopped))
        assertEquals(0, requests(expired, result = BookFetchResult.Stopped))
        locker.onDownload = {}
        free = true
        assertEquals("All of them wait now", 1, requests(offline))
        assertEquals(2, requests(expired, byHand = true))
        assertEquals(2, requests(offline, byHand = true))
    }

    @Test fun incompletePullAndUncommittedUploadCannotSettleARemoval() = runBlocking {
        removedBook()
        install.exec("UPDATE sync_state SET fullResync=1")
        removed.sweep()
        assertTrue(place(url)!!.isFile)
        install.exec("UPDATE sync_state SET fullResync=0")
        record(null, inLibrary = false)
        install.sync { enqueue(SyncEdit.PutNovel(novelId, -1, url, file = file), Hlc(2, 0, "dev"), null) }
        removed.sweep()
        assertTrue(place(url)!!.isFile)
        install.exec("DELETE FROM sync_outbox")
        record(file, inLibrary = false)
        removed.sweep()
        assertFalse(place(url)!!.isFile)
    }

    @Test fun storageDoesNotWaitOnTheNetworkAndAPermanentRefusalIsCheckedOnce() = runBlocking {
        removedBook()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        locker.onStatus = { started.complete(Unit); release.await(); locker.status }
        afterConfirmation = { throw io.grimoire.reading.sync.BookNotFoundException(novelId, "Gone") }
        val sweep = async { removed.sweep() }
        started.await()
        try {
            assertTrue(withTimeout(2000) { removed.measure() }.bytes > 0)
        } finally {
            release.complete(Unit)
        }
        sweep.await()
        removed.sweep()
        assertEquals(1, locker.calls.count { it == "check" })
        assertTrue(place(url)!!.isFile)
    }

    @Test fun aClearedBookThatReturnsComesLikeAnyOtherAndKeepsItsPlace() = runBlocking {
        removedBook()
        removed.install()
        removed.sweep()
        assertFalse(place(url)!!.exists())
        record(file)
        install.exec("UPDATE novels SET favorite=1")
        removed.sweep()
        assertFalse("A clean-up asks for no file", place(url)!!.isFile)
        signedIn()
        assertEquals(BookFetchResult.Fetched, sync.fetchByItself(wanted))
        removed.sweep()
        assertTrue(place(url)!!.isFile)
        assertEquals(38L, install.long("SELECT ROUND(readProgress * 100) FROM chapters"))
    }

    private val source = 71L
    private val address = "/lantern"
    private val sourceKey = SyncIds.novelId(source, address)
    private val originals by lazy { BookFileStore(books) }
    private var unlocked = false
    private var fetched: String? = null
    private val sourceSync by lazy {
        BookLockerSync(
            install.database, { locker }, originals::original, originals::place,
            { _, _ -> error("Not an import") }, { session }, { changes++ },
            sourceImported = { id, url, temp, hash ->
                check(id == source && url == address && temp.isFile)
                fetched = hash
                Result.success(Unit)
            },
            unlocked = { unlocked },
        )
    }

    private fun setupSource(owner: String? = "owner", hidden: Boolean = false, localOnly: Boolean = false) {
        val category = install.save(CategoryEntity(name = "Shelf", isHidden = hidden))
        val row = install.save(NovelEntity(sourceId = source, url = address, title = "Book 1", favorite = true, categoryId = category))
        originals.keep(originals.stage(bytes.inputStream()), sourceFileKey(source, address, sha))
        install.exec(
            "INSERT INTO novel_files(novelId,sha256,size,format,mediaType,fileName,autoUpload,uploadAccount,storedAs) " +
                "VALUES (?,?,?,'epub','application/epub+zip',?,?,?,?)",
            row, sha, file.size, file.fileName, if (owner == null) 0 else 1, owner, sourceFileKey(source, address, sha),
        )
        if (localOnly) return
        flags(true)
        sourceRecord(null)
        install.exec("UPDATE novels SET categoryId=? WHERE id=?", category, row)
    }

    private fun flags(enabled: Boolean, account: String = "owner") = install.sync {
        saveState(SyncState(account, "device", fullResync = false, features = SyncFeatures(sourceBookFiles = enabled)))
    }

    private fun sourceRecord(held: NovelFile?) = install.sync {
        put(SyncRecord.Novel(sourceKey, source, address, true, 1, seq = ++seq, hlc = Hlc(1, 0, "dev"), file = held), 1)
    }

    private suspend fun sendSource() = sourceSync.upload(session!!) {
        assertEquals(SyncEdit.PutNovel(sourceKey, source, address, file = file), it)
    }

    @Test fun aMissingOriginalRefreshesTheCardAndOffersAnyLockerCopyWithoutSyncing() = runBlocking {
        setupSource(owner = null)
        val key = sourceFileKey(source, address, sha)
        for (held in listOf(null, file)) {
            sourceRecord(held)
            assertTrue(sourceSync.view(address, source)!!.local)
            val before = sourceSync.version.value
            assertTrue(originals.original(key)!!.delete())
            sourceSync.repairFailed(BookImportFailure.MISSING_ORIGINAL)
            assertTrue(sourceSync.version.value > before)
            val card = sourceSync.view(address, source)!!
            assertFalse(card.local)
            assertEquals(held != null, card.cloudOnly)
            if (held == null) originals.keep(originals.stage(bytes.inputStream()), key)
        }
        assertEquals(0, changes)
        assertTrue(locker.calls.isEmpty())
    }

    @Test fun earlierDownloadsWaitForAnExplicitUploadByTheirOwner() = runBlocking {
        setupSource(owner = null)
        assertFalse(sourceSync.view(address, source)!!.uploadPending)
        assertFalse(sendSource())
        session = null
        assertFalse(sourceSync.view(address, source)!!.canUpload)
        session = SyncSession("owner", "https://sync.test") { "token" }
        sourceSync.uploadAgain(address, source, sourceSync.view(address, source))
        flags(false)
        assertFalse(sendSource())
        session = SyncSession("other", "https://sync.test") { "token" }
        flags(true, "other")
        assertFalse(sendSource())
        session = SyncSession("owner", "https://sync.test") { "token" }
        flags(true)
        assertTrue(sendSource())
        assertArrayEquals(bytes, locker.sent.single())
        assertEquals(file.size, originals.usage())
    }

    @Test fun aStoreThatIsAwayKeepsTheChoiceForTheNextSync() = runBlocking {
        setupSource()
        for (status in listOf(403, 404, 503, 500, null)) {
            locker.uploadFailure = BookTransferException(status, "Store")
            assertFalse(sendSource())
            assertEquals(BookTransfer.Failed(BookFileProblem.FAILED, upload = true), sourceSync.view(address, source)!!.transfer)
            assertEquals("After $status", "owner", install.text("SELECT uploadAccount FROM novel_files"))
        }
        assertEquals("Each sync asks once", 5, locker.calls.count { it.startsWith("upload") })
        locker.uploadFailure = null
        assertTrue(sendSource())
        assertNull(sourceSync.view(address, source)!!.transfer)
    }

    @Test fun hiddenAndRemovedBooksNeverSendTheirOriginal() = runBlocking {
        setupSource(hidden = true)
        assertNull(sourceSync.view(address, source))
        assertFalse(sendSource())
        unlocked = true
        install.exec("UPDATE novels SET favorite=0")
        assertFalse(sendSource())
        install.exec("UPDATE novels SET favorite=1")
        assertTrue(sendSource())
        assertEquals(1, locker.sent.size)
    }

    @Test fun twoMissingPushesExhaustTheOneRetryAcrossRestarts() = runBlocking {
        setupSource()
        val refusal = BookFileRefusal(sourceKey, file, BookFileRefusal.Reason.FILE_MISSING, null)
        repeat(2) {
            assertTrue(sendSource())
            install.database.transaction { BookLockerSync.remember(it, "owner", refusal, SyncFeatures(sourceBookFiles = true)) }
            sourceSync.synced(SyncReport(fileRefusals = listOf(refusal)))
            sourceSync.reset()
        }
        assertFalse(sendSource())
        assertEquals(2, locker.sent.size)
        assertTrue(sourceSync.view(address, source)!!.local)
    }

    @Test fun aRefusalDoesNotDeleteOrAutomaticallyRetryTheOriginal() = runBlocking {
        setupSource()
        locker.uploadFailure = BookFileBlockedException(sourceKey, "blocked")
        assertFalse(sendSource())
        assertEquals(BookTransfer.Failed(BookFileProblem.BLOCKED, true), sourceSync.view(address, source)!!.transfer)
        locker.uploadFailure = null
        sourceSync.reset()
        assertFalse(sendSource())
        assertTrue(sourceSync.view(address, source)!!.local)
    }

    @Test fun theWinningEditionWaitsUntilTheReaderDeletesTheDownloadEvenWhenTheSwitchGoesOff() = runBlocking {
        setupSource()
        assertTrue(sendSource())
        val winner = file.copy(sha256 = "b".repeat(64))
        sourceRecord(winner)
        sourceSync.synced(SyncReport(pushed = 1, fileConflicts = listOf(BookFileConflict(sourceKey, file, winner))))
        val seen = sourceSync.view(address, source)!!
        assertTrue(seen.local && seen.inCloud)
        assertEquals(sha, seen.localHash)
        assertEquals(winner.sha256, seen.cloudHash)
        assertFalse(sourceSync.download(sourceKey))
        sourceRecord(file)
        flags(false)
        locker.deleteFailure = BookFileChangedException("file_changed")
        assertFalse(sourceSync.removeFromCloud(address, source, seen))
        assertEquals(winner.sha256, locker.deletionHash)
        assertEquals(1, changes)
        sourceRecord(null)
        flags(true)
        assertFalse(sendSource())
        assertTrue(originals.original(sourceFileKey(source, address, sha))!!.delete())
        install.exec("DELETE FROM novel_files")
        sourceRecord(winner)
        flags(false)
        assertTrue(sourceSync.download(sourceKey))
        assertEquals(winner, locker.expected)
        assertEquals(winner.sha256, fetched)
    }

    @Test fun removedSourceBooksKeepTheirOnlyEditionUntilExplicitlyCleared() = runBlocking {
        setupSource()
        removed.install()
        sourceRecord(file.copy(sha256 = "a".repeat(64)))
        install.exec("UPDATE novels SET favorite=0")
        removed.sweep()
        assertEquals(file.size, removed.measure().originals)
        assertEquals(null, install.text("SELECT uploadAccount FROM novel_files"))
        removed.clear(removed.measure())
        assertEquals(0L, originals.usage())
        assertEquals(0L, install.long("SELECT COUNT(*) FROM novel_files"))
        assertEquals(1L, install.long("SELECT COUNT(*) FROM novels"))
    }

    @Test fun removedSourceBooksMayClearOnlyAfterTheExactEditionWasConfirmed() = runBlocking {
        setupSource()
        removed.install()
        sourceRecord(file)
        install.exec("UPDATE novels SET favorite=0")
        removed.sweep()
        assertEquals(1, locker.calls.count { it == "check" })
        assertEquals(0L, originals.usage())
    }

    @Test fun reviewDeletionReceiptMustNotPermitSilentLossOfTheLastCopy() = runBlocking {
        setupSource(owner = null)
        sourceRecord(file)
        val shown = sourceSync.view(address, source)!!
        assertTrue(sourceSync.removeFromCloud(address, source, shown))
        // Hold the next pull. This is the value NovelDetailScreen uses to skip confirmation.
        val afterDelete = sourceSync.view(address, source)!!
        assertTrue(afterDelete.local)
        assertFalse("DELETE succeeded but Delete download would still skip the warning", afterDelete.inCloud)
    }

    @Test fun lastCopyProofExpiresOnRevisionChangeAndCloudRemoval() = runBlocking {
        setupSource(owner = null)
        sourceRecord(file)
        val checks = sourceSync.copyChecks { it == "owner" }
        suspend fun proof() = checks.confirm(address, file.size, source, sha, requireRemoved = false)
        val first = checkNotNull(proof())
        assertTrue(install.database.read(first))
        sourceRecord(file.copy(sha256 = "f".repeat(64)))
        assertFalse(install.database.read(first))
        assertNull(proof())
        sourceRecord(file)
        val next = checkNotNull(proof())
        assertTrue(sourceSync.removeFromCloud(address, source, sourceSync.view(address, source)))
        assertFalse(install.database.read(next))
        assertNull(proof())
    }

    @Test fun theDeleteWarningSaysOnlyWhatIsKnown() = runBlocking {
        setupSource(owner = null)
        suspend fun find(hash: String? = sha) = sourceSync.copyChecks { it == "owner" }.find(source, address, hash, file.size)
        suspend fun warning(hash: String? = sha) = find(hash).also { assertNull(it.proof) }.warning
        val other = file.copy(sha256 = "f".repeat(64))

        // The service answers, and its answer counts, not what the last sync left here.
        for (known in listOf(null, file, other)) {
            sourceRecord(known)
            locker.cloudFile = { null }
            assertEquals(DeleteWarning.ONLY_COPY, warning())
            locker.cloudFile = { other }
            assertEquals(DeleteWarning.OTHER_EDITION, warning())
        }
        // The very file, of which sync has not heard yet: no proof, and no claim that it is the only copy.
        sourceRecord(null)
        locker.cloudFile = { file }
        assertEquals(DeleteWarning.UNKNOWN, warning())
        sourceRecord(file)
        assertTrue(install.database.read(checkNotNull(find().proof)))
        // What is here is not known, so nothing can be said of the edition there.
        assertEquals(DeleteWarning.UNKNOWN, warning(hash = null))
        locker.cloudFile = { null }
        assertEquals(DeleteWarning.ONLY_COPY, warning(hash = null))
        locker.cloudFile = { file }
        locker.status = BookLockerStatus(false)
        assertEquals(DeleteWarning.UNKNOWN, warning())
        // Nobody answers: the caller says that it could not find out.
        online = false
        assertTrue(runCatching { find() }.isFailure)
        // Another account than the one the page showed.
        assertEquals(DeleteWarning.UNKNOWN, sourceSync.copyChecks { false }.find(source, address, sha, file.size).warning)
    }

    @Test fun withoutAnAccountTheDeleteWarningDependsOnWhetherOneHadTheBook() = runBlocking {
        setupSource(owner = null)
        session = null
        suspend fun warning() = sourceSync.copyChecks { false }.find(source, address, sha, file.size).warning
        // An account is set up, and its session is not there yet.
        assertEquals(DeleteWarning.UNKNOWN, warning())
        install.exec("DELETE FROM sync_state")
        assertEquals(DeleteWarning.ONLY_COPY, warning())
        install.exec("INSERT INTO book_locker_files(account,novelId,state) VALUES('owner',?,'cloud')", sourceKey)
        assertEquals("Uploaded before the sign-out", DeleteWarning.UNKNOWN, warning())
        install.exec("UPDATE book_locker_files SET state='local'")
        assertEquals("Removed from the Book Locker again", DeleteWarning.ONLY_COPY, warning())
        install.exec("UPDATE novel_files SET uploadAccount='owner'")
        assertEquals("It may have gone up", DeleteWarning.UNKNOWN, warning())
        assertEquals(emptyList<String>(), locker.calls)
    }

    @Test fun reviewMissingCloudFileMustReleaseTheSourceDownloadAction() = runBlocking {
        setupSource(owner = null)
        sourceRecord(file)
        originals.original(sourceFileKey(source, address, sha))!!.delete()
        install.exec("DELETE FROM novel_files")
        locker.downloadFailure = io.grimoire.reading.sync.BookNotFoundException(sourceKey, "gone")
        assertFalse(sourceSync.download(sourceKey))
        sourceRecord(null)
        sourceSync.synced(SyncReport(pulled = 1, completedPull = true))
        val view = sourceSync.view(address, source)
        assertFalse("No copies left, but card hides Download EPUB: ${view?.let(::bookLockerCardState)}",
            view?.let(::bookLockerCardVisible) == true)
    }

    @Test fun reviewRemovedBookMustNotOfferADeadContinueButton() = runBlocking {
        setupSource(owner = null)
        removed.install()
        sourceRecord(file)
        install.exec("UPDATE novels SET favorite=0")
        removed.sweep()
        assertEquals(0L, originals.usage())
        val view = sourceSync.view(address, source)
        assertFalse("Cloud-only Continue offered, but fetch rejected with no message",
            view?.cloudOnly == true && !sourceSync.download(sourceKey) && sourceSync.view(address, source)?.transfer == null)
    }

    @Test fun reviewLockBetweenPreparationAndPutMustKeepBytesHere() = runBlocking {
        setupSource(hidden = true)
        unlocked = true
        val sent = mutableListOf<ByteArray>()
        val store = object : BookFileTransport {
            override suspend fun put(url: String, headers: Map<String, String>, length: Long, body: () -> InputStream): Int {
                check(!unlocked)
                sent += body().use { it.readBytes() }
                return 200
            }
            override suspend fun <T> get(url: String, read: suspend (Int, Long?, InputStream) -> T): T = error("GET")
        }
        val wire = SyncTransport { request ->
            check(request.url.endsWith("/v1/books/upload") && unlocked)
            unlocked = false
            SyncHttpResponse(200,
                """{"exists":false,"uploadUrl":"https://store.example/p","requiredHeaders":{}}""")
        }
        val remote = object : BookLockerRemote by HttpBookLocker(session!!, wire, store) {
            override suspend fun status() = locker.status
        }
        val client = BookLockerSync(install.database, { remote }, originals::original, originals::place,
            { _, _ -> error("import") }, { session }, unlocked = { unlocked })
        assertFalse(client.upload(session!!) { error("queued while locked") })
        assertFalse(unlocked)
        assertEquals("Bytes delivered after lock", 0, sent.sumOf { it.size })
    }

    @Test fun sourceIdMigrationKeepsOriginalThroughStartupReclaim() = runBlocking {
        val old = NovelEntity(id = 1, sourceId = source, url = "https://books.example/lantern", title = "Book", favorite = true)
        install.save(old)
        val key = sourceFileKey(source, old.url, sha)
        originals.keep(originals.stage(bytes.inputStream()), key)
        install.exec("INSERT INTO novel_files(novelId,sha256,size,format,mediaType,autoUpload,storedAs) VALUES(1,?,?,'epub','application/epub+zip',0,?)", sha, file.size, key)
        // An unresolved legacy novel keeps this startup migration pending across launches.
        val unresolved = NovelEntity(id = 2, sourceId = 99, url = "/old", title = "Legacy")
        val previous = io.grimoire.app.data.local.InstalledSourceIdentity(source, "https://books.example")
        val next = previous.copy(id = source + 1)
        assertFalse(io.grimoire.app.data.local.planSourceIdMigration(listOf(old, unresolved), listOf(previous)).complete)
        val change = io.grimoire.app.data.local.planSourceIdMigration(listOf(old, unresolved), listOf(next)).changes.single()
        // SourceIdMigrator.migrateIfNeeded calls this exact NovelDao statement.
        install.exec("UPDATE novels SET sourceId=? WHERE id=?", change.sourceId, change.novelId)
        val restart = BookFileStore(books)
        assertTrue(restart.original(key)!!.isFile)
        restart.reclaim(install.database)
        assertEquals(sha, install.text("SELECT sha256 FROM novel_files WHERE novelId=1"))
        assertEquals("Originals still on disk after source id changed", file.size, restart.usage())
    }

    @Test fun removedFilesConfirmationMustNotApplyToAnUnseenReplacement() = runBlocking {
        setupSource(owner = null)
        removed.install()
        install.exec("UPDATE novels SET favorite=0")
        val question = removed.measure()
        assertEquals(file.size, question.originals)
        // Delete download, then fetch again outside the library, without changing membership.
        install.exec("DELETE FROM novel_files")
        originals.original(sourceFileKey(source, address, sha))!!.delete()
        val replacement = originals.stage("Replacement edition".byteInputStream())
        val key = sourceFileKey(source, address, replacement.sha256)
        originals.keep(replacement, key)
        val copy = originals.original(key)!!
        install.exec("INSERT INTO novel_files(novelId,sha256,size,format,mediaType,autoUpload,storedAs) VALUES(1,?,?,'epub','application/epub+zip',0,?)",
            replacement.sha256, copy.length(), key)
        removed.clear(question)
        assertTrue("An old storage prompt deleted a different edition", copy.isFile)
    }

    @Test fun lockDuringTokenLookupMustNotSendTheHiddenBooksDetails() = runBlocking {
        setupSource(hidden = true)
        unlocked = true
        session = SyncSession("owner", "https://sync.test") { unlocked = false; "test" }
        val bodies = mutableListOf<String>()
        val wire = SyncTransport { request ->
            check(!unlocked)
            check(request.url.endsWith("/v1/books/upload"))
            bodies += request.body.orEmpty()
            SyncHttpResponse(200, """{"exists":true}""")
        }
        val remote = object : BookLockerRemote by HttpBookLocker(session!!, wire, object : GetOnly() {
            override suspend fun <T> get(url: String, read: suspend (Int, Long?, InputStream) -> T): T = error("GET")
        }) {
            override suspend fun status() = locker.status
        }
        val client = BookLockerSync(install.database, { remote }, originals::original, originals::place,
            { _, _ -> error("import") }, { session }, unlocked = { unlocked })
        assertFalse(client.upload(session!!) { error("queued while locked") })
        assertFalse(unlocked)
        assertTrue("Book address, filename and hash sent after lock: $bodies", bodies.none { address in it || sha in it })
    }

    @Test fun restartAfterRefusalButBeforePullMustStillSpendTheRetry() = runBlocking {
        setupSource()
        install.exec("UPDATE sync_state SET cursor='c1.1.1'")
        val features = SyncFeatures(sourceBookFiles = true)
        var reject = false
        var interrupted = false
        val service = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse {
                check((edits.single().edit as SyncEdit.PutNovel).file == file)
                reject = true
                return PushResponse(listOf(EditResult.Rejected(Rejection.ID_MISMATCH, detail = "file_missing")),
                    System.currentTimeMillis(), features = features)
            }
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                if (reject && !interrupted) {
                    interrupted = true
                    throw CancellationException("App stopped after the refusal was committed")
                }
                return PullResponse(emptyList(), "c1.1.1", true, System.currentTimeMillis(), features = features)
            }
        }
        repeat(3) { attempt ->
            val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1"), install.store, service,
                sourceFileConsent = { sourceSync.sourceFileConsent("owner", it) })
            sourceSync.synced(engine.sync())
            if (sourceSync.upload(session!!) { engine.queue(it) }) {
                try {
                    sourceSync.synced(engine.sync())
                } catch (_: CancellationException) {
                    assertEquals(0, attempt)
                    assertTrue(interrupted)
                    assertEquals(0L, install.long("SELECT COUNT(*) FROM sync_outbox"))
                    sourceSync.reset()
                }
            }
        }
        assertTrue(interrupted)
        assertEquals("Only the first pull was interrupted", 2, locker.sent.size)
    }

    @Test fun removalBetweenTheConsentReadAndDispatchStopsTheAttachment() =
        withdrawnBeforeDispatch("UPDATE novels SET favorite=0")

    @Test fun takingBackThePermissionOfOneBookBeforeDispatchStopsTheAttachment() =
        withdrawnBeforeDispatch("UPDATE novel_files SET uploadAccount=NULL")

    private fun withdrawnBeforeDispatch(change: String) = runBlocking {
        setupSource()
        removed.install()
        val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1"), install.store, remote,
            sourceFileConsent = { edits ->
                val answer = sourceSync.sourceFileConsent("owner", edits)
                // The transaction has returned. A writer commits before the suspended caller resumes.
                install.exec(change)
                assertNull(install.text("SELECT uploadAccount FROM novel_files"))
                answer
            })
        assertTrue(sourceSync.upload(session!!) { engine.queue(it) })
        engine.sync()
        val sent = remote.sent.mapNotNull { (it.edit as? SyncEdit.PutNovel)?.file }
        assertTrue("$change committed before the push, sent $sent", sent.isEmpty())
    }

    @Test fun theFirstOfTwoFilesMustStillBeAllowedAtDispatch() = runBlocking {
        setupSource(hidden = true)
        unlocked = true
        val second = "/public"
        locker.otherSource = second
        val id = SyncIds.novelId(source, second)
        val row = install.save(NovelEntity(sourceId = source, url = second, title = "Second", favorite = true))
        originals.keep(originals.stage(bytes.inputStream()), sourceFileKey(source, second, sha))
        install.exec("INSERT INTO novel_files SELECT ?,sha256,size,format,mediaType,fileName,autoUpload,uploadAccount,? FROM novel_files",
            row, sourceFileKey(source, second, sha))
        install.sync { put(SyncRecord.Novel(id, source, second, true, 1, seq = ++seq, hlc = Hlc(1, 0, "dev")), 1) }
        val checks = mutableListOf<List<String>>()
        val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), install.store, remote,
            sourceFileConsent = { edits ->
                checks += edits.map { it.novelUrl }
                val answer = sourceSync.sourceFileConsent("owner", edits)
                // Lock after the first look at the hidden one, before its push leaves.
                if (edits.any { it.novelUrl == address }) unlocked = false
                answer
            })
        assertTrue(sourceSync.upload(session!!) { engine.queue(it) })
        engine.sync()
        assertEquals(2, locker.sent.size)
        assertEquals("Each goes alone, and the hidden one is looked at again once the lock is seen",
            mapOf(listOf(address) to 2, listOf(second) to 1), checks.groupingBy { it }.eachCount())
        assertFalse(unlocked)
        assertEquals("Sent after lock. Push calls " + remote.calls, listOf(second),
            remote.sent.mapNotNull { (it.edit as? SyncEdit.PutNovel)?.takeIf { it.file != null }?.novelUrl })
    }

    @Test fun signOutAfterQueuingDoesNotDispatchTheAttachment() = runBlocking {
        setupSource()
        assertTrue(sourceSync.upload(session!!) { install.engine.queue(it) })
        session = null
        install.engine.sync()
        assertFalse(remote.sent.any { (it.edit as? SyncEdit.PutNovel)?.file != null })
    }

    @Test fun reviewLockAfterQueueMustPreventFirstAttachmentPush() = runBlocking {
        setupSource(hidden = true)
        unlocked = true
        assertTrue(sourceSync.upload(session!!) { install.engine.queue(it) })
        unlocked = false
        assertNull(sourceSync.view(address, source))
        install.engine.sync()
        assertFalse("Attached a hidden book while locked",
            remote.sent.any { (it.edit as? SyncEdit.PutNovel)?.file != null })
    }

    @Test fun aWithdrawalWhileQueuedStripsOnlyTheAttachmentAndUnlockingCanOfferItAgain() = runBlocking {
        setupSource(hidden = true)
        unlocked = true
        assertTrue(sourceSync.upload(session!!) { install.engine.queue(it) })
        unlocked = false
        install.engine.sync()
        assertFalse(remote.sent.any { (it.edit as? SyncEdit.PutNovel)?.file != null })
        unlocked = true
        flags(true)
        sourceRecord(null)
        assertTrue(sourceSync.upload(session!!) { install.engine.queue(it) })
        install.exec("UPDATE novel_files SET uploadAccount=NULL")
        install.engine.sync()
        assertFalse(remote.sent.any { (it.edit as? SyncEdit.PutNovel)?.file != null })
        assertTrue(originals.original(sourceFileKey(source, address, sha))!!.isFile)
    }

    @Test fun reviewRemovalAfterQueueMustPreventFirstAttachmentPush() = runBlocking {
        setupSource()
        removed.install()
        install.install()
        assertTrue(sourceSync.upload(session!!) { install.engine.queue(it) })
        install.exec("UPDATE novels SET favorite=0")
        assertNull(install.text("SELECT uploadAccount FROM novel_files"))
        install.mirror.seed(install.store)
        install.engine.sync()
        assertFalse("Attached a book after removal", remote.sent.any { (it.edit as? SyncEdit.PutNovel)?.file != null })
    }

    @Test fun reviewPartialReadSurvivesRemovalCleanupAndTheNextBrowsePrune() = runBlocking {
        setupSource(owner = null)
        removed.install()
        session = null
        install.exec("DELETE FROM sync_state")
        install.exec("DELETE FROM sync_novels")
        val id = install.long("SELECT id FROM novels")!!
        install.save(ChapterEntity(novelId = id, url = "$address/0", name = "One", readProgress = 0.4f, downloadStatus = 3))
        install.open(id, "$address/0", 1000)
        install.exec("UPDATE novels SET favorite=0, lastAccessedAt=1000")
        removed.sweep()
        assertEquals(file.size, removed.measure().originals)
        removed.clear(removed.measure())
        assertEquals(0L, originals.usage())
        assertEquals(40L, install.long("SELECT ROUND(100*readProgress) FROM chapters"))
        // Use the actual Room statement, including its novel_files guard.
        val dao = File("src/main/java/io/grimoire/app/data/local/dao/NovelDao.kt").readText()
        val query = dao.substringBefore("suspend fun pruneTransient").substringAfterLast("@Query(\"\"\"").substringBefore("\"\"\"")
        install.exec(query.replace(":cutoff", "?"), 1001L)
        assertEquals(40L, install.long("SELECT ROUND(100*readProgress) FROM chapters"))
    }

    @Test fun reviewInterruptedLockerDownloadLeavesNoUnclaimedBytesOnRestart() = runBlocking {
        val destination = originals.place(sourceFileKey(source, address, sha))!!
        // Files present at process death inside HttpBookLocker.copyChecked.
        val target = File.createTempFile("source-", ".part", destination.parentFile)
        File(target.parentFile, ".${target.name}.${java.util.UUID.randomUUID()}.part").writeBytes(bytes)
        val restart = BookFileStore(books)
        restart.reclaim(install.database)
        restart.discard(restart.stage(bytes.inputStream()))
        assertEquals("Abandoned bytes still counted as books", 0L, restart.usage())
    }

    @Test fun reviewFinishedResumeLabelAgreesWithContinueAfterDownload() = runBlocking {
        setupSource(owner = null)
        sourceRecord(file)
        originals.original(sourceFileKey(source, address, sha))!!.delete()
        install.exec("DELETE FROM novel_files")
        val chapterId = SyncIds.chapterId(sourceKey, "$address/14")
        val resume = SyncRecord.Resume(sourceKey, chapterId, seq = ++seq, hlc = Hlc(1000, 0, "device"), chapterNumber = 15.0)
        install.sync {
            put(resume, 1)
            put(SyncRecord.ChapterState(chapterId, sourceKey, "$address/14", true, firstReadAt = 2000,
                seq = ++seq, hlc = Hlc(2000, 0, "device"), chapterNumber = 15.0), 1)
        }
        val view = sourceSync.view(address, source)!!
        check(view.cloudOnly)
        val label = io.grimoire.app.ui.screen.browse.cloudReadLabel(view)
        val rows = (1..16).map { number ->
            ChapterEntity(novelId = 1L, url = "$address/${number - 1}", name = "Chapter $number",
                chapterNumber = number.toFloat(), read = number == 15, firstReadAt = if (number == 15) 2000L else null)
        }
        val target = io.grimoire.app.data.reading.resolveResume(source, address, rows, null, null, resume)
        val next = io.grimoire.app.data.reading.selectContinueChapter(rows, target)!!
        assertEquals(16f, next.chapterNumber)
        // Before parsing we cannot know that 16 exists. Continue must not name 15.
        assertEquals(io.grimoire.app.R.string.novel_continue, label.text)
        assertNull(label.chapter)
    }

    @Test fun reviewMissingObjectStillHasOneRetryWhenFollowUpPullFails() = runBlocking {
        setupSource()
        install.exec("UPDATE sync_state SET cursor='c1.1.1'")
        val features = SyncFeatures(sourceBookFiles = true)
        var failNextPull = false
        val service = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse {
                check((edits.single().edit as SyncEdit.PutNovel).file == file)
                failNextPull = true
                return PushResponse(listOf(EditResult.Rejected(Rejection.ID_MISMATCH, detail = "file_missing")),
                    System.currentTimeMillis(), features = features)
            }
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                if (failNextPull) {
                    failNextPull = false
                    throw SyncRemoteException(RemoteFailure.UNAVAILABLE)
                }
                return PullResponse(emptyList(), "c1.1.1", true, System.currentTimeMillis(), features = features)
            }
        }
        val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1"), install.store, service)
        repeat(3) {
            // The two calls and partial report handling in SyncRunner.Session.sync.
            sourceSync.synced(engine.sync())
            if (sourceSync.upload(session!!) { engine.queue(it) }) {
                try {
                    sourceSync.synced(engine.sync())
                } catch (e: SyncRemoteException) {
                    assertEquals(RemoteFailure.UNAVAILABLE, e.failure)
                    e.report?.let { sourceSync.synced(it) }
                }
            }
        }
        assertEquals("A lost follow-up pull must not reset the missing-file retry budget", 2, locker.sent.size)
    }

    @Test fun reviewFreshAutomaticDownloadAfterCloudRemovalWaitsForExplicitConsent() = runBlocking {
        setupSource(owner = null)
        sourceRecord(file)
        assertTrue(sourceSync.removeFromCloud(address, source, sourceSync.view(address, source)))
        sourceRecord(null)
        sourceSync.synced(SyncReport(pulled = 1, completedPull = true))
        assertFalse(sendSource())
        // Delete download. Now enable automatic saving and download a new edition.
        originals.original(sourceFileKey(source, address, sha))!!.delete()
        val edition = originals.stage("New edition".byteInputStream())
        originals.keep(edition, sourceFileKey(source, address, edition.sha256))
        install.exec("UPDATE novel_files SET sha256=?,size=?,autoUpload=1,uploadAccount='owner',storedAs=?",
            edition.sha256, 11L, sourceFileKey(source, address, edition.sha256))
        sourceSync.localChanged(source, address)
        val local = sourceSync.view(address, source)!!
        assertTrue(local.keptLocal)
        assertFalse(local.uploadPending)
        assertFalse(sourceSync.upload(session!!) {})
        sourceSync.uploadAgain(address, source, local)
        assertTrue(sourceSync.upload(session!!) {})
    }

    @Test fun reviewIndependentBytesForTwoSourcesAndAnImport() {
        val first = sourceFileKey(source, address, sha)
        val second = sourceFileKey(source + 1, address, sha)
        for (key in listOf(first, second, url)) originals.keep(originals.stage(bytes.inputStream()), key)
        assertEquals(3 * file.size, originals.usage())
        assertTrue(originals.original(first)!!.delete())
        assertArrayEquals(bytes, originals.original(second)!!.readBytes())
        assertArrayEquals(bytes, originals.original(url)!!.readBytes())
    }

    @Test fun aNewDownloadDuringAPauseWaitsForItsOwnersRenewal() = runBlocking {
        locker.status = BookLockerStatus(true, 0, 0)
        assertTrue(sourceSync.refreshStatus())
        setupSource(owner = sourceSync.uploadOwner())
        assertTrue(sourceSync.view(address, source)!!.uploadPending)
        val stopped = runCatching { sendSource() }.exceptionOrNull() as BookStorageExceededException
        assertEquals(SyncPause.PLAN_ENDED, stopped.pause)
        assertEquals(listOf("status", "status"), locker.calls)
        assertNull(sourceSync.view(address, source)!!.transfer)

        locker.status = BookLockerStatus(true, 0, 1_000_000)
        session = SyncSession("other", "https://sync.test") { "token" }
        flags(true, "other")
        assertFalse(sendSource())
        session = SyncSession("owner", "https://sync.test") { "token" }
        flags(true)
        assertTrue(sendSource())
        assertArrayEquals(bytes, locker.sent.single())
    }

    @Test fun onlyAPauseAllowsNewChoicesWhileTheLockerIsOff() = runBlocking {
        locker.status = BookLockerStatus(false, null, null)
        assertTrue(sourceSync.refreshStatus())
        assertNull(sourceSync.uploadOwner())
        locker.status = BookLockerStatus(false, 0, 0)
        assertTrue(sourceSync.refreshStatus())
        assertEquals("owner", sourceSync.uploadOwner())
        session = null
        assertNull(sourceSync.uploadOwner())
    }

    @Test fun zeroCapacityDoesNotDisarmASourceOrLatchStorageFull() = runBlocking {
        setupSource()
        locker.status = BookLockerStatus(true, 0, 0)
        val stopped = runCatching { sendSource() }.exceptionOrNull() as BookStorageExceededException
        assertEquals(SyncPause.PLAN_ENDED, stopped.pause)
        assertTrue(sourceSync.view(address, source)!!.uploadPending)
        assertTrue(locker.sent.isEmpty())
        locker.status = BookLockerStatus(true, 0, 1000000)
        assertTrue(sendSource())
        assertArrayEquals(bytes, locker.sent.single())
    }

    @Test fun aChosenUploadSurvivesAPauseASignOutAndAnotherAccount() = runBlocking {
        setupSource()
        locker.status = BookLockerStatus(true, 0, 0)
        assertTrue(runCatching { sendSource() }.exceptionOrNull() is BookStorageExceededException)
        sourceSync.reset()
        session = null
        assertFalse(sourceSync.view(address, source)!!.uploadPending)
        // Another reader with a plan: the choice was not theirs.
        session = SyncSession("other", "https://sync.test") { "token" }
        flags(true, "other")
        locker.status = BookLockerStatus(true, 0, 1_000_000)
        assertFalse(sourceSync.view(address, source)!!.uploadPending)
        assertFalse(sendSource())
        assertTrue(locker.sent.isEmpty())
        sourceSync.reset()
        session = SyncSession("owner", "https://sync.test") { "token" }
        flags(true)
        assertTrue(sourceSync.view(address, source)!!.uploadPending)
        assertTrue(sendSource())
        assertArrayEquals(bytes, locker.sent.single())
    }

    @Test fun aRefusedDeviceStopsUploadsWithoutLosingTheChoice() = runBlocking {
        setupSource()
        for (at in listOf("status", "upload")) {
            val refusal = SyncRemoteException(RemoteFailure.QUOTA_EXCEEDED, quotaCode = "devices")
            if (at == "status") locker.statusFailure = refusal else locker.uploadFailure = refusal
            assertEquals(at, refusal, runCatching { sendSource() }.exceptionOrNull())
            assertNull(at, sourceSync.view(address, source)!!.transfer)
            assertTrue(at, sourceSync.view(address, source)!!.uploadPending)
            locker.statusFailure = null
            locker.uploadFailure = null
        }
        assertTrue(sendSource())
    }

    @Test fun aZeroLimitOnUploadLeavesTheImportReadyForRenewal() {
        row(); record(); keep()
        locker.uploadFailure = BookStorageExceededException(200, 0, "Paused")
        val stopped = runCatching { upload() }.exceptionOrNull() as BookStorageExceededException
        assertEquals(SyncPause.PLAN_ENDED, stopped.pause)
        assertNull(view().transfer)
        locker.uploadFailure = null
        assertEquals(1, upload().size)
    }

    @Test fun reviewImportStillAsksForExistingBytesAtZeroCapacity() {
        row(); record(); keep()
        locker.status = BookLockerStatus(true, 0, 0)
        locker.held += sha
        upload()
        assertEquals(listOf("status", "upload $sha"), locker.calls)
        assertTrue(locker.sent.isEmpty())
    }

    @Test fun reviewImportStillWaitsAfterAMissingObjectRefusal() = runBlocking {
        row(); record(); keep()
        assertEquals(1, upload().size)
        sync.synced(SyncReport(fileRefusals = listOf(BookFileRefusal(novelId, file, BookFileRefusal.Reason.FILE_MISSING, "file_missing"))))
        upload()
        assertEquals("The same import was sent twice without Try again", 1, locker.sent.size)
    }

    @Test fun reviewCrashAfterRenameBeforeRoomDoesNotLeakAnEditionOnRetry() = runBlocking {
        val abandoned = originals.stage(bytes.inputStream())
        originals.keep(abandoned, sourceFileKey(source, address, sha))
        // Process dies before the Room commit. A retry receives a different edition.
        val restart = BookFileStore(books)
        restart.reclaim(install.database)
        val next = restart.stage("Next".byteInputStream())
        restart.keep(next, sourceFileKey(source, address, next.sha256))
        assertEquals("The old edition has no Room owner", 4L, restart.usage())
    }

    @Test fun startupKeepsOwnedRemovedAndActivelyReservedEditionsEvenWhenTheDatabaseCannotBeRead() = runBlocking {
        setupSource()
        removed.install()
        install.exec("UPDATE novels SET favorite=0")
        val owned = originals.original(sourceFileKey(source, address, sha))!!
        val loose = File(books, "source-interrupted.part").apply { writeBytes(bytes) }
        val active = originals.place(sourceFileKey(source + 1, address, sha))!!.apply { writeBytes(bytes) }
        val restart = BookFileStore(books)
        restart.place(active.name)
        val staged = restart.stage(bytes.inputStream())
        install.exec("ALTER TABLE novel_files RENAME TO unavailable")
        assertTrue(runCatching { restart.reclaim(install.database) }.isFailure)
        assertTrue(owned.isFile && loose.isFile && active.isFile && staged.file.isFile)
        install.exec("ALTER TABLE unavailable RENAME TO novel_files")
        restart.reclaim(install.database)
        assertTrue(owned.isFile && active.isFile && staged.file.isFile)
        assertFalse(loose.exists())
    }

    private fun downloadReply(expected: NovelFile) = SyncHttpResponse(200,
        """{"downloadUrl":"https://store.example/private-object?sig=sample","expiresAt":"2026-12-01T12:15:00Z","file":{"sha256":"${expected.sha256}","size":${expected.size},"format":"epub","mediaType":"application/epub+zip","fileName":"Book 1.epub"}}""")

    private abstract class GetOnly : BookFileTransport {
        override suspend fun put(url: String, headers: Map<String, String>, length: Long, body: () -> InputStream): Int =
            error("Unexpected PUT")
    }

    @Test fun reviewSourceFailuresDoNotIncludeTheSignedPathOrQuery() = runBlocking {
        val store = object : GetOnly() {
            override suspend fun <T> get(url: String, read: suspend (Int, Long?, InputStream) -> T): T =
                throw IOException("GET $url interrupted")
        }
        val wire = SyncTransport { request ->
            if (request.method == "GET") downloadReply(file)
            else SyncHttpResponse(409, """{"reason":"file_changed","message":"https://source.example/private-book?edition=2"}""")
        }
        val client = HttpBookLocker(session!!, wire, store)
        val interrupted = runCatching { client.download(sourceKey, folder.newFile(), file) }.exceptionOrNull()
        val changed = runCatching { client.deleteFile(sourceKey, sha) }.exceptionOrNull()
        check(interrupted is BookTransferException && changed is BookFileChangedException)
        assertEquals(emptyList<String>(), listOfNotNull(interrupted.message, changed.message).filter { "/private-" in it })
    }

    @Test fun reviewSourceAtTheLimitStreamsAndChecksEveryByte() = runBlocking {
        fun stream() = object : InputStream() {
            var left = LocalBooks.MAX_FILE_SIZE
            override fun read(): Int = error("Expected buffered reads")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                check(buffer.size <= 65536)
                if (left == 0L) return -1
                val n = minOf(left, length.toLong()).toInt()
                buffer.fill(42, offset, offset + n)
                left -= n
                return n
            }
        }
        val expected = file.copy(sha256 = LocalBooks.sha256(stream()), size = LocalBooks.MAX_FILE_SIZE)
        val store = object : GetOnly() {
            override suspend fun <T> get(url: String, read: suspend (Int, Long?, InputStream) -> T): T =
                read(200, null, stream())
        }
        val client = HttpBookLocker(session!!, SyncTransport { downloadReply(expected) }, store)
        val target = folder.newFile()
        assertEquals(expected, client.download(sourceKey, target, expected))
        assertEquals(100_000_000L, target.length())
        assertEquals(expected.sha256, LocalBooks.sha256(target))
    }

    @Test fun reviewImportRequestBodyStillMatchesAndNoSourceHashIsSentOnDelete() = runBlocking {
        val requests = mutableListOf<io.grimoire.reading.sync.SyncHttpRequest>()
        val wire = SyncTransport { request ->
            requests.add(request)
            if (request.method == "POST") SyncHttpResponse(200, """{"exists":true}""")
            else SyncHttpResponse(404, "{}")
        }
        val store = object : GetOnly() {
            override suspend fun <T> get(url: String, read: suspend (Int, Long?, InputStream) -> T): T = error("Unexpected GET")
        }
        val client = HttpBookLocker(session!!, wire, store)
        assertEquals(BookUpload.Exists, client.prepareUpload(file))
        assertEquals("""{"novelId":"$novelId","sha256":"$sha","size":${file.size},"format":"epub","mediaType":"application/epub+zip","fileName":"Book 1.epub"}""",
            requests.single().body)
        runCatching { client.deleteFile(novelId) }
        assertEquals("https://sync.test/v1/books/$novelId/file", requests.last().url)
    }

    private inner class Locker : BookLockerRemote {
        var status = BookLockerStatus(true, 0, 1_000_000)
        var statusFailure: Exception? = null
        var onStatus: (suspend () -> BookLockerStatus)? = null
        var onUpload: (suspend () -> Unit)? = null
        var uploadFailure: Exception? = null
        var onDownload: () -> Unit = {}
        var downloadFailure: Exception? = null
        var deleteFailure: Exception? = null
        var onDelete: suspend () -> Unit = {}
        var deleteBookBytes: Long = 0L
        /** Upload failures by hash. */
        val failFor = HashMap<String, Exception>()
        /** Hashes the account's locker holds already. */
        val held = HashSet<String>()
        val moreSources = mutableSetOf<String>()
        var otherSource: String? = null
        val calls = ArrayList<String>()
        val uploads = ArrayList<NovelFile>()
        val sent = ArrayList<ByteArray>()
        var expected: NovelFile? = null

        /** What the service has of the book now, whatever sync knows of it. */
        var cloudFile: () -> NovelFile? = { file }

        override suspend fun status(): BookLockerStatus {
            calls += "status"
            onStatus?.let { return it() }
            statusFailure?.let { throw it }
            return status
        }

        override suspend fun prepareUpload(file: NovelFile): BookUpload = error("Not asked")

        var deletionHash: String? = null

        override suspend fun deleteFile(novelId: String, expectedSha256: String): DeletedBookFile {
            deletionHash = expectedSha256
            return deleteFile(novelId)
        }

        override suspend fun uploadIfAllowed(
            sourceId: Long, novelUrl: String, file: NovelFile, features: SyncFeatures,
            consent: suspend () -> SourceFileConsent, open: () -> InputStream,
        ): Boolean? {
            val answer = consent()
            if (SyncIds.novelId(sourceId, novelUrl) !in answer.novelIds || !answer.holds()) return null
            check(sourceId == source && (novelUrl == address || novelUrl == otherSource || novelUrl in moreSources) && features.sourceBookFiles)
            return upload(file, open)
        }

        override suspend fun upload(file: NovelFile, open: () -> InputStream): Boolean {
            calls += "upload ${file.sha256}"
            onUpload?.invoke()
            uploadFailure?.let { throw it }
            failFor[file.sha256]?.let { throw it }
            if (file.sha256 in held) return false
            val limit = status.bookStorageLimitBytes
            val used = (status.bookBytes ?: 0L) + uploads.sumOf { it.size }
            if (limit != null && used + file.size > limit) {
                throw BookStorageExceededException(used, limit, "Full")
            }
            uploads += file
            sent += open().use { it.readBytes() }
            return true
        }

        override suspend fun prepareDownload(novelId: String): BookDownload {
            calls += "check"
            check(online)
            afterConfirmation()
            return BookDownload("https://example.org/book", "", cloudFile() ?: throw io.grimoire.reading.sync.BookNotFoundException(novelId, "None"))
        }

        override suspend fun download(novelId: String, target: File, expected: NovelFile?): NovelFile {
            calls += "download $novelId"
            this.expected = expected
            onDownload()
            downloadFailure?.let { throw it }
            target.writeBytes(bytes)
            return if (novelId == sourceKey) checkNotNull(expected) else file
        }

        override suspend fun deleteFile(novelId: String): DeletedBookFile {
            calls += "delete $novelId"
            onDelete()
            deleteFailure?.let { throw it }
            if (novelId == sourceKey) {
                return DeletedBookFile(SyncRecord.Novel(novelId, source, address, true, 1, seq = ++seq, hlc = Hlc(1, 0, "server")), deleteBookBytes)
            }
            return DeletedBookFile(SyncRecord.Novel(novelId, -1, url, true, 1, seq = 9, hlc = Hlc(1, 0, "server")), deleteBookBytes)
        }
    }

    @Test fun automaticSaveSurvivesExpiryDuringDownloadAndRestartWithAManualRequest() = runBlocking {
        val owner = sourceSync.uploadOwner()
        locker.status = BookLockerStatus(false, 0, 0)
        assertTrue(sourceSync.refreshStatus())
        setupSource(owner)
        assertTrue(runCatching { sendSource() }.exceptionOrNull() is BookStorageExceededException)
        sourceSync.reset()
        locker.status = BookLockerStatus(true, 0, 1_000_000)
        sourceSync.uploadAgain(address, source, sourceSync.view(address, source))
        assertTrue(sourceSync.upload(session!!) { install.engine.queue(it) })
        assertFalse(sendSource())
        assertArrayEquals(bytes, locker.sent.single())
    }

    @Test fun automaticSaveDuringPauseDoesNotSurviveDeletion() = runBlocking {
        locker.status = BookLockerStatus(false, 0, 0)
        assertTrue(sourceSync.refreshStatus())
        setupSource(sourceSync.uploadOwner())
        assertTrue(sourceSync.view(address, source)!!.uploadPending)
        install.exec("DELETE FROM novel_files")
        sourceSync.reset()
        locker.status = BookLockerStatus(true, 0, 1_000_000)
        assertFalse(sendSource())
        assertEquals(listOf("status"), locker.calls)
    }

    @Test fun aPriorFullLockerDoesNotStrandAPausedDownloadOfBytesAlreadyHeldAfterRenewal() = runBlocking {
        // A different book was refused before expiry, and this process has not restarted.
        val other = requireNotNull(LocalBooks.file(url2, bytes2.size.toLong()))
        val refusal = BookFileRefusal(SyncIds.novelId(-1, url2), other, BookFileRefusal.Reason.STORAGE_EXCEEDED, "book_storage")
        sourceSync.synced(SyncReport(fileRefusals = listOf(refusal)))
        locker.status = BookLockerStatus(false, 0, 0)
        assertTrue(sourceSync.refreshStatus())
        setupSource(sourceSync.uploadOwner())
        assertTrue(sourceSync.view(address, source)!!.uploadPending)
        assertTrue(runCatching { sendSource() }.exceptionOrNull() is BookStorageExceededException)
        assertNull(sourceSync.transfers.value[url2])
        // A late answer to an earlier push can arrive during the pause.
        sourceSync.synced(SyncReport(fileRefusals = listOf(refusal)))
        // On renewal there is no unused space, but linking an existing object costs nothing.
        locker.status = BookLockerStatus(true, 100, 100)
        locker.held += sha
        assertTrue(sendSource())
        assertNull(sourceSync.transfers.value[url2])
        assertEquals(listOf("status", "status", "status", "upload $sha"), locker.calls)
        assertTrue(locker.sent.isEmpty())
    }

    @Test fun aDifferentAllowanceOrPlanGetsOneFreshAttemptEvenWhenFull() = runBlocking {
        setupSource()
        val other = requireNotNull(LocalBooks.file(url2, bytes2.size.toLong()))
        val refusal = BookFileRefusal(SyncIds.novelId(-1, url2), other, BookFileRefusal.Reason.STORAGE_EXCEEDED, "book_storage")
        locker.status = BookLockerStatus(true, 100, 100, trial = true)
        assertTrue(sourceSync.refreshStatus())
        locker.held += sha
        for (next in listOf(BookLockerStatus(true, 100, 100), BookLockerStatus(true, 200, 200))) {
            sourceSync.synced(SyncReport(fileRefusals = listOf(refusal)))
            locker.calls.clear()
            assertFalse(sendSource())
            assertEquals(listOf("status"), locker.calls)
            locker.status = next
            assertTrue(sendSource())
            assertEquals(listOf("status", "status", "upload $sha"), locker.calls)
            assertTrue(locker.sent.isEmpty())
        }
    }

    @Test fun aLongPauseWithManyBooksAndARestartSendsEachChoiceOnce() = runBlocking {
        locker.status = BookLockerStatus(false, 0, 0)
        assertTrue(sourceSync.refreshStatus())
        setupSource(sourceSync.uploadOwner())
        repeat(64) { index ->
            val url = "/waiting/$index"
            locker.moreSources += url
            val row = install.save(NovelEntity(sourceId = source, url = url, title = "Book $index", favorite = true))
            val key = sourceFileKey(source, url, sha)
            originals.keep(originals.stage(bytes.inputStream()), key)
            originals.original(key)!!.setLastModified(1L)
            install.exec("INSERT INTO novel_files SELECT ?,sha256,size,format,mediaType,fileName,autoUpload,?,? FROM novel_files LIMIT 1",
                row, sourceSync.uploadOwner(), key)
            install.sync { put(SyncRecord.Novel(SyncIds.novelId(source, url), source, url, true, 1, seq = ++seq, hlc = Hlc(1, 0, "dev")), 1) }
        }
        assertTrue(runCatching { sendSource() }.exceptionOrNull() is BookStorageExceededException)
        sourceSync.reset()
        locker.status = BookLockerStatus(true, 0, 1_000_000)
        val queued = mutableListOf<String>()
        suspend fun uploadAll() = sourceSync.upload(session!!) {
            queued += (it as SyncEdit.PutNovel).novelUrl
            install.engine.queue(it)
        }
        assertTrue(uploadAll())
        assertFalse(uploadAll())
        assertEquals(locker.moreSources + address, queued.toSet())
        assertEquals(65, queued.size)
    }

    @Test fun aRefusedSourceCanStillBeSentByHandAfterTheAllowanceChanges() = runBlocking {
        setupSource()
        locker.status = BookLockerStatus(true, 100, 100)
        assertFalse(sendSource())
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, true), sourceSync.view(address, source)!!.transfer)
        locker.status = BookLockerStatus(true, 100, 10_000)
        assertTrue(sourceSync.refreshStatus())
        val view = sourceSync.view(address, source)!!
        assertNull(view.transfer)
        assertFalse(view.uploadPending)
        assertTrue(view.canUpload)
        sourceSync.uploadAgain(address, source, view)
        assertTrue(sendSource())
        assertArrayEquals(bytes, locker.sent.single())
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun aDownloadStartedAfterConfirmingSignOutDuringBootstrapStaysLocal() = runTest {
        val reader = AccountInfo("owner", "reader@example.org", "Reader")
        val identity = FakeIdentity(AccountState.SignedIn(reader))
        val discovery = CompletableDeferred<SyncBootstrap>()
        val endpoint = "https://sync.test"
        val cells = AccountCells(CellStore.Memory(), endpoint) { discovery.await() }
        val runner = SyncRunner(
            install.database, backgroundScope, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
            remoteFor = { remote }, changes = emptyFlow(),
            clock = SyncClock.wallOnly { testScheduler.currentTime }, random = Random(3),
        )
        val account = AccountSync(identity, runner, endpoint, backgroundScope, folder.root.resolve("logout"), cells = cells)
        val saves = BookLockerSync(
            install.database, { locker }, originals::original, originals::place,
            { _, _ -> error("Not an import") }, { runner.connection?.session },
            signedInAccount = account::downloadAccount,
        )
        account.start()
        runCurrent()
        assertNull(runner.connection)
        assertEquals(reader.subject, saves.uploadOwner())
        // AccountSettings dismisses the confirmation immediately and calls signOutAsync.
        val signOut = account.signOutAsync()
        assertNull(saves.uploadOwner())
        runCurrent()
        testScheduler.advanceTimeBy(3_000)
        val owner = saves.uploadOwner()
        discovery.complete(SyncBootstrap("eu-central-1", endpoint, "wss://sync.test"))
        runCurrent()
        assertTrue(signOut.isCompleted)
        assertEquals(AccountState.SignedOut, identity.current())
        assertNull(saves.uploadOwner())
        // The EPUB finishes while signed out. Persist only the local book and its sampled choice.
        setupSource(owner, localOnly = true)
        assertNull(runner.connection)
        identity.signIn(reader)
        runCurrent()
        assertEquals(reader.subject, runner.connection?.account)
        // Model a successful sync with support for source books and no attachment.
        flags(true)
        sourceRecord(null)
        val queued = saves.upload(runner.connection!!.session) { assertEquals(sourceKey, (it as SyncEdit.PutNovel).novelId) }
        assertFalse("Owner=$owner, queued=$queued, sent=${locker.sent.size}", queued || locker.sent.isNotEmpty())
    }
}

/** A name of the form [BookFileStore] gives a file, the same one for the same edition. */
private fun sourceFileKey(sourceId: Long, url: String, sha256: String) =
    "source-${java.util.UUID.nameUUIDFromBytes("$sourceId $url $sha256".toByteArray())}.epub"
