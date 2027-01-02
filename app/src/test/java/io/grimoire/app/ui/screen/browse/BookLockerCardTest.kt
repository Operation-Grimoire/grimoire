package io.grimoire.app.ui.screen.browse

import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.data.sync.BookFileProblem
import io.grimoire.app.data.sync.BookFileView
import io.grimoire.app.data.sync.BookLockerUsage
import io.grimoire.app.data.sync.BookTransfer
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncPause
import io.grimoire.reading.sync.SyncReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BookLockerCardTest {
    private fun view(
        local: Boolean = true,
        inCloud: Boolean = false,
        transfer: BookTransfer? = null,
        keptLocal: Boolean = false,
        syncing: Boolean = true,
        lockerEnabled: Boolean? = true,
        storageUsage: BookLockerUsage? = null,
    ) = BookFileView(
        local = local,
        inCloud = inCloud,
        syncing = syncing,
        transfer = transfer,
        keptLocal = keptLocal,
        lockerEnabled = lockerEnabled,
        storageUsage = storageUsage,
    )

    @Test fun aDamagedEditionOffersAnotherDownloadOnlyWithItsSource() {
        val file = view().copy(source = true, localHash = "damaged")
        assertEquals(SourceBookAction.DOWNLOAD, sourceBookAction(false, file, true, true, "damaged"))
        assertEquals(SourceBookAction.FIND_SOURCE, sourceBookAction(false, file, false, true, "damaged"))
        assertEquals(SourceBookAction.RESTORE, sourceBookAction(false, file, true, true, "earlier"))
        assertEquals(SourceBookAction.READ, sourceBookAction(true, file, true, true, "damaged"))
    }

    @Test fun everySourceCombinationKeepsOneWorkingPrimaryAction() {
        val both = listOf(false, true)
        for (local in both) for (cloud in both) for (installed in both) for (member in both) for (online in both) {
            val failed = if (online) null else BookTransfer.Failed(BookFileProblem.FAILED, upload = false)
            val file = view(local, cloud, transfer = failed).copy(source = true)
            val expected = when {
                local -> SourceBookAction.READ
                cloud && member -> SourceBookAction.FETCH
                installed -> SourceBookAction.DOWNLOAD
                else -> SourceBookAction.FIND_SOURCE
            }
            val description = "local=$local cloud=$cloud installed=$installed member=$member online=$online"
            assertEquals(description, expected, sourceBookAction(local, file, installed, member))
            if (local) assertEquals(SourceBookAction.RESTORE, sourceBookAction(false, file, installed, member))
            if (!local && !cloud) assertFalse(bookLockerCardVisible(file))
            if (expected == SourceBookAction.FETCH) assertEquals(null, bookLockerCardState(file).action)
        }
    }

    @Test fun aBookThatIsHereCanBeDownloadedAgainFromTheMenu() {
        val both = listOf(false, true)
        val failed = BookDownloadState.Error("no")
        for (cloud in both) for (local in both) for (installed in both) for (readable in both) {
            val file = view(local, cloud).copy(source = true)
            val offered = canRedownloadBook(file, installed)
            assertEquals(local && installed, offered)
            val card = bookLockerCardVisible(file)
            val action = sourceBookAction(readable, file, installed, true)
            fun page(state: BookDownloadState) = showEpubDownload(action, file, installed, card, state)
            // Without a file here or in the cloud the page itself offers the download.
            val button = !local && !cloud && installed
            assertEquals(button, page(BookDownloadState.Idle))
            assertEquals(button, page(BookDownloadState.Done))
            // What the menu started shows on the page while it runs, and when it failed.
            assertEquals(button || offered, page(BookDownloadState.Downloading))
            assertEquals(button || offered, page(failed))
        }
        assertFalse(canRedownloadBook(null, true))
    }

    @Test fun afterAnotherEditionTheCardSpeaksOfTheFileInTheCloud() {
        val other = view(inCloud = true).copy(source = true, localHash = "new", cloudHash = "old", keptLocal = true, canUpload = true)
        assertEquals(BookLockerCardState(BookLockerLine.SAVED, action = BookLockerAction.REMOVE), bookLockerCardState(other))
        val removed = other.copy(inCloud = false, cloudHash = null)
        assertEquals(BookLockerCardState(BookLockerLine.KEPT_LOCAL, action = BookLockerAction.UPLOAD), bookLockerCardState(removed))
    }

    @Test fun aPauseExplainsPendingUploadsWithoutBlockingReadingOrDownloads() {
        for (source in listOf(false, true)) {
            val here = view(keptLocal = source).copy(source = source, uploadPending = true)
            val cloud = view(local = false, inCloud = true).copy(source = source)
            for (reason in SyncPause.entries) {
                val failure = SyncStatus.Failed(RemoteFailure.QUOTA_EXCEEDED, "", 0, null, "devices", reason)
                val paused = here.withSyncStatus(failure)
                assertTrue(bookLockerCardVisible(paused))
                val state = bookLockerCardState(paused)
                assertTrue(state.showManageAccount)
                assertEquals(reason, state.problem?.pause)
                assertEquals(null, state.action)
                assertEquals(cloud, cloud.withSyncStatus(failure))
                assertEquals(here, here.withSyncStatus(SyncStatus.Synced(SyncReport(), 1, 2)))
            }
        }
    }

    @Test fun aPausedDownloadKeepsItsReasonAndRetryButton() {
        for (reason in SyncPause.entries) {
            val refused = BookTransfer.Failed(BookFileProblem.paused(reason), upload = false)
            val state = bookLockerCardState(view(local = false, inCloud = true, transfer = refused))
            assertEquals(BookLockerLine.CLOUD_ONLY, state.line)
            assertEquals(reason, state.problem?.pause)
            assertTrue(state.showManageAccount)
            assertEquals(BookLockerAction.RETRY_DOWNLOAD, state.action)
        }
    }

    @Test fun aPauseLeavesBooksKeptOnThisDeviceAlone() {
        val paused = SyncStatus.Failed(RemoteFailure.QUOTA_EXCEEDED, "", 0, null, "devices", SyncPause.PLAN_ENDED)
        val chosen = view(keptLocal = true).copy(source = true)
        val keptImport = view(keptLocal = true)
        for (book in listOf(chosen, keptImport, view(), view(inCloud = true))) {
            assertEquals(book, book.withSyncStatus(paused))
        }
        assertEquals(BookLockerLine.KEPT_LOCAL, bookLockerCardState(chosen.withSyncStatus(paused)).line)
        assertTrue(canUploadToBookLocker(keptImport.withSyncStatus(paused)))
    }

    @Test fun accountWideRefusalsAffectOnlyPendingSourceUploads() {
        val local = view(keptLocal = true).copy(source = true)
        val full = SyncStatus.Failed(RemoteFailure.QUOTA_EXCEEDED, "", 0, null, "book_storage")
        val ended = full.copy(quotaCode = null)
        assertEquals(local, local.withSyncStatus(full))
        val pending = local.copy(uploadPending = true)
        assertEquals(BookFileProblem.UNAVAILABLE, bookLockerCardState(pending.withSyncStatus(ended)).problem)
        assertTrue(bookLockerCardState(pending.withSyncStatus(full)).showManageAccount)
        assertEquals(BookFileProblem.FAILED, bookLockerCardState(pending.withSyncStatus(SyncStatus.Offline())).problem)
    }

    @Test fun continueOwnsTheOnlyDownloadActionForASourceEvenAfterFailure() {
        val remote = view(local = false, inCloud = true).copy(source = true, resumeNumber = 15.0)
        assertEquals("15", cloudReadLabel(remote).chapter)
        for (transfer in listOf(null, BookTransfer.Downloading, BookTransfer.Failed(BookFileProblem.FAILED, false))) {
            val state = bookLockerCardState(remote.copy(transfer = transfer))
            assertEquals(if (transfer == BookTransfer.Downloading) BookLockerLine.DOWNLOADING else BookLockerLine.CLOUD_ONLY, state.line)
            assertEquals(null, state.action)
            assertEquals((transfer as? BookTransfer.Failed)?.problem, state.problem)
        }
        val local = view(keptLocal = true).copy(source = true)
        assertTrue(bookLockerCardVisible(local))
        assertEquals(BookLockerAction.UPLOAD, bookLockerCardState(local).action)
        assertEquals(null, bookLockerCardState(local.copy(canUpload = false)).action)
        assertEquals(BookLockerAction.REMOVE, bookLockerCardState(local.copy(inCloud = true, canUpload = false)).action)
    }

    @Test fun theCardShowsOnlyForACloudOnlyBookATransferOrAProblem() {
        // Signed out or in, with or without a locker, a cloud-only book can only be read after a download.
        assertTrue(bookLockerCardVisible(view(local = false, inCloud = true, syncing = false, lockerEnabled = null)))
        assertTrue(bookLockerCardVisible(view(local = false, inCloud = true)))
        assertTrue(bookLockerCardVisible(view(transfer = BookTransfer.Uploading, lockerEnabled = false)))
        assertTrue(bookLockerCardVisible(view(inCloud = true, transfer = BookTransfer.Failed(BookFileProblem.FAILED, upload = false))))

        // A book that is safe where it is needs no card.
        assertFalse(bookLockerCardVisible(view(inCloud = true)))
        assertFalse(bookLockerCardVisible(view(keptLocal = true)))
        assertFalse(bookLockerCardVisible(view()))
        assertFalse(bookLockerCardVisible(view(syncing = false)))
    }

    @Test fun theMenuOffersUploadOrRemoveWhenTheCardIsGone() {
        assertTrue(canUploadToBookLocker(view(keptLocal = true)))
        assertTrue(canUploadToBookLocker(view(keptLocal = true).copy(source = true, canUpload = true)))
        assertFalse(canUploadToBookLocker(view(keptLocal = true).copy(source = true, canUpload = false)))
        assertFalse(canUploadToBookLocker(view(keptLocal = true, syncing = false)))
        assertFalse(canUploadToBookLocker(view(keptLocal = true, transfer = BookTransfer.Uploading)))
        assertFalse(canUploadToBookLocker(view(inCloud = true)))

        assertTrue(canRemoveFromBookLocker(view(inCloud = true)))
        assertFalse(canRemoveFromBookLocker(view(inCloud = true, syncing = false)))
        assertFalse(canRemoveFromBookLocker(view(local = false, inCloud = true)))
        assertFalse(canRemoveFromBookLocker(view(keptLocal = true)))
    }

    @Test fun aFailedUploadSaysTheFileIsNotThereAndOffersItAgain() {
        assertEquals(
            BookLockerCardState(BookLockerLine.NOT_UPLOADED, BookFileProblem.FAILED, BookLockerAction.RETRY_UPLOAD),
            bookLockerCardState(view(transfer = BookTransfer.Failed(BookFileProblem.FAILED, upload = true))),
        )
        // Never again for a file the locker cannot take.
        assertEquals(
            BookLockerCardState(BookLockerLine.NOT_UPLOADED, BookFileProblem.TOO_LARGE),
            bookLockerCardState(view(transfer = BookTransfer.Failed(BookFileProblem.TOO_LARGE, upload = true))),
        )
        // Storage full exposes Manage account CTA and usage context alongside retry.
        val usage = BookLockerUsage(98_000_000L, 100_000_000L)
        assertEquals(
            BookLockerCardState(
                BookLockerLine.NOT_UPLOADED,
                BookFileProblem.STORAGE_FULL,
                BookLockerAction.RETRY_UPLOAD,
                showManageAccount = true,
                storageUsage = usage,
            ),
            bookLockerCardState(
                view(transfer = BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), storageUsage = usage),
            ),
        )
    }

    @Test fun aFailedRemovalKeepsTheFileInTheCloudAndOffersToRemoveItAgain() {
        assertEquals(
            BookLockerCardState(BookLockerLine.SAVED, BookFileProblem.UNAVAILABLE, BookLockerAction.REMOVE),
            bookLockerCardState(view(inCloud = true, transfer = BookTransfer.Failed(BookFileProblem.UNAVAILABLE, upload = false))),
        )
    }

    @Test fun aFailedDownloadStaysCloudOnlyAndOffersToRetryDownload() {
        // When importing a downloaded file fails, BookLockerSync removes the newly placed file so local stays false.
        assertEquals(
            BookLockerCardState(BookLockerLine.CLOUD_ONLY, BookFileProblem.FAILED, BookLockerAction.RETRY_DOWNLOAD),
            bookLockerCardState(view(local = false, inCloud = true, transfer = BookTransfer.Failed(BookFileProblem.FAILED, upload = false))),
        )
    }

    @Test fun aCloudOnlyBookDownloadsOrRetriesOrAsksForSignIn() {
        assertEquals(
            BookLockerCardState(BookLockerLine.CLOUD_ONLY, null, BookLockerAction.DOWNLOAD),
            bookLockerCardState(view(local = false, inCloud = true)),
        )
        assertEquals(
            BookLockerCardState(BookLockerLine.CLOUD_ONLY, BookFileProblem.DAMAGED, BookLockerAction.RETRY_DOWNLOAD),
            bookLockerCardState(view(local = false, inCloud = true, transfer = BookTransfer.Failed(BookFileProblem.DAMAGED, upload = false))),
        )
        assertEquals(
            BookLockerCardState(BookLockerLine.CLOUD_ONLY, null, BookLockerAction.SIGN_IN),
            bookLockerCardState(view(local = false, inCloud = true, syncing = false)),
        )
    }

    @Test fun anImportThatIsNotHereOffersWhatHelps() {
        val signedIn = AccountState.SignedIn(AccountInfo("reader", "reader@example.org", null))
        val offline = view(local = false, syncing = false)
        assertEquals(BookNotHere.SIGN_IN, bookNotHere(offline, AccountState.SignedOut))
        assertEquals(BookNotHere.SIGN_IN, bookNotHere(offline, AccountState.Expired))
        // The saved session is still being read, or sync is about to start with it.
        assertNull(bookNotHere(offline, AccountState.Loading))
        assertNull(bookNotHere(offline, signedIn))

        fun BookFileView.failed(problem: BookFileProblem) = copy(transfer = BookTransfer.Failed(problem, upload = false))
        val known = view(local = false).copy(libraryKnown = true)
        assertEquals(BookNotHere.IMPORT, bookNotHere(known, signedIn))
        assertEquals(BookNotHere.IMPORT, bookNotHere(known.failed(BookFileProblem.NOT_FOUND), signedIn))
        assertNull("The rest of the library is still to come", bookNotHere(known.copy(libraryKnown = false), signedIn))
        assertNull(bookNotHere(known.copy(transfer = BookTransfer.Downloading), signedIn))
        assertNull(bookNotHere(known.copy(local = true), signedIn))
        assertNull(bookNotHere(known.copy(source = true), signedIn))
        assertNull(bookNotHere(null, AccountState.SignedOut))

        val cloud = known.copy(inCloud = true)
        assertNull("Its card offers the download", bookNotHere(cloud, signedIn))
        assertNull("Its card offers to sign in", bookNotHere(offline.copy(inCloud = true), AccountState.Expired))
        for (problem in BookFileProblem.entries) {
            val expected = when {
                // The account has to be managed first, which its card offers.
                problem.pause != null -> null
                problem in setOf(BookFileProblem.FAILED, BookFileProblem.UNAVAILABLE, BookFileProblem.DAMAGED) -> BookNotHere.DOWNLOAD
                else -> BookNotHere.IMPORT
            }
            assertEquals("$problem", expected, bookNotHere(cloud.failed(problem), signedIn))
        }
    }

    @Test fun theMainButtonTakesADownloadOverThatBeganByItself() {
        val download = view(local = false, inCloud = true, transfer = BookTransfer.Downloading)
        assertTrue(waitsForDownload(download, tapped = false))
        assertFalse(waitsForDownload(download.copy(byItself = true), tapped = false))
        assertTrue(waitsForDownload(download.copy(byItself = true), tapped = true))
        assertFalse(waitsForDownload(download.copy(transfer = null), tapped = false))
        assertFalse(waitsForDownload(null, tapped = false))
    }

    @Test fun theOtherStates() {
        assertEquals(BookLockerCardState(BookLockerLine.DOWNLOADING), bookLockerCardState(view(local = false, inCloud = true, transfer = BookTransfer.Downloading)))
        assertEquals(BookLockerCardState(BookLockerLine.UPLOADING), bookLockerCardState(view(transfer = BookTransfer.Uploading)))
        assertEquals(BookLockerCardState(BookLockerLine.SAVED, null, BookLockerAction.REMOVE), bookLockerCardState(view(inCloud = true)))
        assertEquals(BookLockerCardState(BookLockerLine.KEPT_LOCAL, null, BookLockerAction.UPLOAD), bookLockerCardState(view(keptLocal = true)))
        assertEquals(BookLockerCardState(BookLockerLine.WAITING), bookLockerCardState(view()))
    }
}
