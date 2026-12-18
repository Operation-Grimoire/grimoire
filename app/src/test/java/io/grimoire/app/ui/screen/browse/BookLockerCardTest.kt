package io.grimoire.app.ui.screen.browse

import io.grimoire.app.data.sync.BookFileProblem
import io.grimoire.app.data.sync.BookFileView
import io.grimoire.app.data.sync.BookTransfer
import org.junit.Assert.assertEquals
import org.junit.Test

class BookLockerCardTest {
    private fun view(
        local: Boolean = true,
        inCloud: Boolean = false,
        transfer: BookTransfer? = null,
        keptLocal: Boolean = false,
        syncing: Boolean = true,
    ) = BookFileView(local = local, inCloud = inCloud, syncing = syncing, transfer = transfer, keptLocal = keptLocal, lockerEnabled = true)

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
    }

    @Test fun aFailedRemovalKeepsTheFileInTheCloudAndOffersToRemoveItAgain() {
        assertEquals(
            BookLockerCardState(BookLockerLine.SAVED, BookFileProblem.UNAVAILABLE, BookLockerAction.REMOVE),
            bookLockerCardState(view(inCloud = true, transfer = BookTransfer.Failed(BookFileProblem.UNAVAILABLE, upload = false))),
        )
    }

    @Test fun aDownloadWhoseImportFailedAfterTheFileArrivedStaysInTheCloud() {
        // The file is in place, so the book is no longer cloud-only.
        assertEquals(
            BookLockerCardState(BookLockerLine.SAVED, BookFileProblem.FAILED, BookLockerAction.REMOVE),
            bookLockerCardState(view(local = true, inCloud = true, transfer = BookTransfer.Failed(BookFileProblem.FAILED, upload = false))),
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
