package io.grimoire.app.ui.screen.browse

import io.grimoire.app.data.sync.BookFileProblem
import io.grimoire.app.data.sync.BookFileView
import io.grimoire.app.data.sync.BookLockerUsage
import io.grimoire.app.data.sync.BookTransfer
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

    @Test fun visibilityCoversAllFourBranches() {
        // Branch 1: cloud-only or any active/failed transfer is always visible, even signed out or without lockerEnabled.
        assertTrue(bookLockerCardVisible(view(local = false, inCloud = true, syncing = false, lockerEnabled = null)))
        assertTrue(bookLockerCardVisible(view(local = false, inCloud = false, syncing = false, lockerEnabled = null, transfer = BookTransfer.Failed(BookFileProblem.FAILED, upload = false))))
        assertTrue(bookLockerCardVisible(view(local = true, inCloud = false, syncing = false, lockerEnabled = false, transfer = BookTransfer.Uploading)))

        // Branch 2: signed out with neither cloudOnly nor a transfer hides the card.
        assertFalse(bookLockerCardVisible(view(local = true, inCloud = true, syncing = false, lockerEnabled = true)))
        assertFalse(bookLockerCardVisible(view(local = true, keptLocal = true, syncing = false, lockerEnabled = true)))
        assertFalse(bookLockerCardVisible(view(local = true, inCloud = false, syncing = false, lockerEnabled = true)))

        // Branch 3: inCloud or keptLocal while signed in requires the local file (independent of lockerEnabled).
        assertTrue(bookLockerCardVisible(view(local = true, inCloud = true, syncing = true, lockerEnabled = null)))
        assertTrue(bookLockerCardVisible(view(local = true, keptLocal = true, syncing = true, lockerEnabled = false)))
        assertFalse(bookLockerCardVisible(view(local = false, inCloud = false, keptLocal = true, syncing = true, lockerEnabled = true)))

        // Branch 4: waiting for upload is visible only when the file is local and the locker is confirmed enabled.
        assertFalse(bookLockerCardVisible(view(local = true, inCloud = false, syncing = true, lockerEnabled = null)))
        assertFalse(bookLockerCardVisible(view(local = true, inCloud = false, syncing = true, lockerEnabled = false)))
        assertTrue(bookLockerCardVisible(view(local = true, inCloud = false, syncing = true, lockerEnabled = true)))
        assertFalse(bookLockerCardVisible(view(local = false, inCloud = false, syncing = true, lockerEnabled = true)))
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
