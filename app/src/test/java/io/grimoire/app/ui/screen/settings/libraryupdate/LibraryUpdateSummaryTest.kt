package io.grimoire.app.ui.screen.settings.libraryupdate

import io.grimoire.app.data.libraryupdate.updateFailureFor
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class LibraryUpdateSummaryTest {

    @Test
    fun `reads a library update in the old and new form`() {
        assertEquals(
            LibraryUpdateSummary.Counts(newChapters = 5, warnings = 2, errors = 1),
            parseLibraryUpdateSummary("Checked 40 novels · 5 new chapters · 2 warnings · 1 error"),
        )
        assertEquals(
            LibraryUpdateSummary.Counts(newChapters = 1, warnings = 0, errors = 0),
            parseLibraryUpdateSummary("Checked 1 novel, 1 new chapter"),
        )
    }

    @Test
    fun `a failed library update keeps its cause`() {
        fun cause(error: Exception) = parseLibraryUpdateSummary(updateFailureFor(error).code)
        assertEquals(LibraryUpdateSummary.Other(LibraryUpdateFailure.OFFLINE), cause(UnknownHostException("example.com")))
        assertEquals(LibraryUpdateSummary.Other(LibraryUpdateFailure.TIMED_OUT), cause(SocketTimeoutException("timeout")))
        assertEquals(LibraryUpdateSummary.Other(LibraryUpdateFailure.UNKNOWN), cause(IllegalStateException("3 new chapters")))
    }

    @Test
    fun `an exception becomes a cause and its text is dropped`() {
        assertEquals(
            LibraryUpdateSummary.Other(LibraryUpdateFailure.OFFLINE),
            parseLibraryUpdateSummary("""UnknownHostException: Unable to resolve host "example.com""""),
        )
        assertEquals(
            LibraryUpdateSummary.Other(LibraryUpdateFailure.TIMED_OUT),
            parseLibraryUpdateSummary("Library sync failed · SocketTimeoutException: timeout"),
        )
        assertEquals(LibraryUpdateSummary.Other(LibraryUpdateFailure.TIMED_OUT), parseLibraryUpdateSummary("Read timed out"))
        assertEquals(
            LibraryUpdateSummary.Other(LibraryUpdateFailure.UNKNOWN),
            parseLibraryUpdateSummary("IllegalStateException: Expected 3 new chapters"),
        )
        assertEquals(LibraryUpdateSummary.Other(LibraryUpdateFailure.UNKNOWN), parseLibraryUpdateSummary(""))
    }
}
