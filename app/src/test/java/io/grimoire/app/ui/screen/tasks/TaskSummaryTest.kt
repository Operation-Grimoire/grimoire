package io.grimoire.app.ui.screen.tasks

import io.grimoire.app.data.libraryupdate.updateFailureFor
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class TaskSummaryTest {

    @Test
    fun `reads finished downloads in the old and new form`() {
        assertEquals(TaskSummary.Downloads(1, 0), parseTaskSummary("1 chapter downloaded"))
        assertEquals(TaskSummary.Downloads(12, 3), parseTaskSummary("12 chapters downloaded · 3 failed"))
        assertEquals(TaskSummary.Downloads(12, 3), parseTaskSummary("12 chapters downloaded, 3 failed"))
    }

    @Test
    fun `reads a library update in the old and new form`() {
        assertEquals(
            TaskSummary.LibraryUpdate(newChapters = 5, warnings = 2, errors = 1),
            parseTaskSummary("Checked 40 novels · 5 new chapters · 2 warnings · 1 error"),
        )
        assertEquals(
            TaskSummary.LibraryUpdate(newChapters = 1, warnings = 0, errors = 0),
            parseTaskSummary("Checked 1 novel, 1 new chapter"),
        )
    }

    @Test
    fun `a failed library update keeps its cause`() {
        fun cause(error: Exception) = parseTaskSummary(updateFailureFor(error).code)
        assertEquals(TaskSummary.Other(TaskFailure.OFFLINE), cause(UnknownHostException("example.com")))
        assertEquals(TaskSummary.Other(TaskFailure.TIMED_OUT), cause(SocketTimeoutException("timeout")))
        assertEquals(TaskSummary.Other(TaskFailure.UNKNOWN), cause(IllegalStateException("3 new chapters")))
    }

    @Test
    fun `an exception becomes a cause and its text is dropped`() {
        assertEquals(
            TaskSummary.Other(TaskFailure.OFFLINE),
            parseTaskSummary("""UnknownHostException: Unable to resolve host "example.com""""),
        )
        assertEquals(
            TaskSummary.Other(TaskFailure.TIMED_OUT),
            parseTaskSummary("Library sync failed · SocketTimeoutException: timeout"),
        )
        assertEquals(TaskSummary.Other(TaskFailure.TIMED_OUT), parseTaskSummary("Read timed out"))
        assertEquals(
            TaskSummary.Other(TaskFailure.UNKNOWN),
            parseTaskSummary("IllegalStateException: Expected 3 new chapters"),
        )
        assertEquals(TaskSummary.Other(TaskFailure.UNKNOWN), parseTaskSummary(""))
    }
}
