package io.grimoire.app.ui.screen.browse

import io.grimoire.app.data.sync.BookFileProblem
import io.grimoire.app.data.sync.BookFileView
import io.grimoire.app.data.sync.BookLockerUsage
import io.grimoire.app.data.sync.BookTransfer
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.reading.sync.RemoteFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
            assertEquals(BookLockerLine.CLOUD_ONLY, state.line)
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

    @Test fun theOtherStates() {
        assertEquals(BookLockerCardState(BookLockerLine.DOWNLOADING), bookLockerCardState(view(local = false, inCloud = true, transfer = BookTransfer.Downloading)))
        assertEquals(BookLockerCardState(BookLockerLine.UPLOADING), bookLockerCardState(view(transfer = BookTransfer.Uploading)))
        assertEquals(BookLockerCardState(BookLockerLine.SAVED, null, BookLockerAction.REMOVE), bookLockerCardState(view(inCloud = true)))
        assertEquals(BookLockerCardState(BookLockerLine.KEPT_LOCAL, null, BookLockerAction.UPLOAD), bookLockerCardState(view(keptLocal = true)))
        assertEquals(BookLockerCardState(BookLockerLine.WAITING), bookLockerCardState(view()))
    }
}
