package io.grimoire.app.data.sync

import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.book.BookFileStore
import io.grimoire.app.data.storage.RemovedBookFiles
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.reading.sync.BookDownload
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.ui.screen.browse.canUploadToBookLocker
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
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
import java.io.RandomAccessFile
import java.util.Random

/** [BookLockerSync] on the app's tables: what it uploads after a sync, and what a download makes of a book. */
class BookLockerSyncTest {
    @get:Rule val folder = TemporaryFolder()

    private val install = LibraryInstall(StandInRemote(), Random(1), Random(2))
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

    @Test fun aFileThatLeftTheCloudIsNotUploadedAgainUntilAPersonAsks() {
        row(); keep()
        record(file)
        assertEquals(emptyList<SyncEdit>(), upload())
        // Deleted from the cloud on another device or the portal: the copy here stays, and stays here.
        record(null)
        assertEquals(emptyList<SyncEdit>(), upload())
        assertTrue(view().keptLocal)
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

    @Test fun failedRedownloadRetriesAfterSyncButNeverOnItsOwnTransferEvents() = runBlocking {
        removedBook()
        removed.sweep()
        record(file)
        install.exec("UPDATE novels SET favorite=1")
        locker.downloadFailure = BookTransferException(null, "Offline")
        removed.sweep()
        locker.downloadFailure = null
        removed.sweep(afterSync = false)
        assertEquals(1, locker.calls.count { it.startsWith("download ") })
        assertFalse(place(url)!!.isFile)
        removed.sweep(afterSync = true)
        assertTrue(place(url)!!.isFile)
        assertEquals(2, locker.calls.count { it.startsWith("download ") })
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

    @Test fun aClearedBookThatReturnsDownloadsAgainAndKeepsItsPlace() = runBlocking {
        removedBook()
        removed.install()
        removed.sweep()
        assertFalse(place(url)!!.exists())
        record(file)
        install.exec("UPDATE novels SET favorite=1")
        removed.sweep()
        assertTrue(place(url)!!.isFile)
        assertEquals(38L, install.long("SELECT ROUND(readProgress * 100) FROM chapters"))
    }

    private inner class Locker : BookLockerRemote {
        var status = BookLockerStatus(true, 0, 1_000_000)
        var statusFailure: Exception? = null
        var onStatus: (suspend () -> BookLockerStatus)? = null
        var onUpload: (suspend () -> Unit)? = null
        var uploadFailure: Exception? = null
        var downloadFailure: Exception? = null
        var deleteFailure: Exception? = null
        var onDelete: suspend () -> Unit = {}
        var deleteBookBytes: Long = 0L
        /** Upload failures by hash. */
        val failFor = HashMap<String, Exception>()
        /** Hashes the account's locker holds already. */
        val held = HashSet<String>()
        val calls = ArrayList<String>()
        val uploads = ArrayList<NovelFile>()
        val sent = ArrayList<ByteArray>()
        var expected: NovelFile? = null

        override suspend fun status(): BookLockerStatus {
            calls += "status"
            onStatus?.let { return it() }
            statusFailure?.let { throw it }
            return status
        }

        override suspend fun prepareUpload(file: NovelFile): BookUpload = error("Not asked")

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
            return BookDownload("https://example.org/book", "", file)
        }

        override suspend fun download(novelId: String, target: File, expected: NovelFile?): NovelFile {
            calls += "download $novelId"
            this.expected = expected
            downloadFailure?.let { throw it }
            target.writeBytes(bytes)
            return file
        }

        override suspend fun deleteFile(novelId: String): DeletedBookFile {
            calls += "delete $novelId"
            onDelete()
            deleteFailure?.let { throw it }
            return DeletedBookFile(SyncRecord.Novel(novelId, -1, url, true, 1, seq = 9, hlc = Hlc(1, 0, "server")), deleteBookBytes)
        }
    }
}
