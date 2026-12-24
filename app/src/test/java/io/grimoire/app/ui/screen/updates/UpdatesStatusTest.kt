package io.grimoire.app.ui.screen.updates

import io.grimoire.app.R
import io.grimoire.app.data.libraryupdate.ISSUE_INCOMPLETE_DATA
import io.grimoire.app.data.libraryupdate.ISSUE_SOURCE_PAUSED
import io.grimoire.app.data.libraryupdate.LibraryUpdateProgress
import io.grimoire.app.data.libraryupdate.UpdateProblem
import io.grimoire.app.data.libraryupdate.updateProblemFor
import org.junit.Assert.assertEquals
import org.junit.Test

class UpdatesStatusTest {
    private val running = LibraryUpdateProgress(done = 3, total = 40, novelTitle = null)

    @Test fun `a running update comes before the problems it may fix`() {
        assertEquals(UpdatesStatus.Updating(running), updatesStatus(running, 5))
        assertEquals(UpdatesStatus.NotUpdating(5), updatesStatus(null, 5))
    }

    @Test fun `nothing to report is no line`() = assertEquals(UpdatesStatus.Quiet, updatesStatus(null, 0))

    @Test fun `every problem has a text of its own`() {
        assertEquals(UpdateProblem.entries.size, UpdateProblem.entries.distinctBy { it.text }.size)
    }

    @Test fun `messages of older versions are understood`() {
        assertEquals(R.string.update_issue_not_responding, updateProblemFor(ISSUE_SOURCE_PAUSED).text)
        assertEquals(R.string.update_issue_incomplete_data, updateProblemFor(ISSUE_INCOMPLETE_DATA).text)
        assertEquals(
            R.string.update_issue_many_chapters,
            updateProblemFor("312 chapters appeared at once — update entries suppressed (source likely recovered)").text,
        )
        assertEquals(R.string.update_issue_blocked, updateProblemFor("CloudflareBypassException: Failed").text)
        assertEquals(R.string.update_issue_no_connection, updateProblemFor("UnknownHostException: x").text)
        assertEquals(R.string.update_issue_unreadable, updateProblemFor("NullPointerException: (no message)").text)
    }
}
