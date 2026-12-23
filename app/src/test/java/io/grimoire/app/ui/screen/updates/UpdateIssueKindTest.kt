package io.grimoire.app.ui.screen.updates

import io.grimoire.app.R
import io.grimoire.app.data.libraryupdate.ISSUE_INCOMPLETE_DATA
import io.grimoire.app.data.libraryupdate.ISSUE_MANY_CHAPTERS
import io.grimoire.app.data.libraryupdate.ISSUE_SOURCE_MISSING
import io.grimoire.app.data.libraryupdate.ISSUE_SOURCE_PAUSED
import io.grimoire.app.data.libraryupdate.UpdateFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateIssueKindTest {

    @Test
    fun `paused source issues retain the retry action`() {
        assertEquals(UpdateIssueKind.OTHER, issueKindFor(ISSUE_SOURCE_PAUSED))
    }

    @Test
    fun `source missing message maps to SOURCE_MISSING`() {
        assertEquals(
            UpdateIssueKind.SOURCE_MISSING,
            issueKindFor("Source not installed — skipped"),
        )
    }

    @Test
    fun `cloudflare exception messages map to CLOUDFLARE`() {
        assertEquals(
            UpdateIssueKind.CLOUDFLARE,
            issueKindFor("CloudflareException: Cloudflare challenge detected for https://x"),
        )
        assertEquals(
            UpdateIssueKind.CLOUDFLARE,
            issueKindFor("CloudflareBypassException: Failed to bypass Cloudflare protection for https://x"),
        )
    }

    @Test
    fun `everything else maps to OTHER`() {
        assertEquals(UpdateIssueKind.OTHER, issueKindFor("SocketTimeoutException: timeout"))
        assertEquals(UpdateIssueKind.OTHER, issueKindFor("Source returned no chapters — kept the existing list"))
        assertEquals(UpdateIssueKind.OTHER, issueKindFor("Source returned incomplete data — kept the previous title/cover"))
    }

    @Test
    fun `a stored block code still offers the website`() {
        assertEquals(UpdateIssueKind.CLOUDFLARE, issueKindFor(UpdateFailure.BLOCKED.code))
    }

    @Test
    fun `every stored message has a text of its own`() {
        assertEquals(R.string.update_issue_source_missing, issueTextFor(ISSUE_SOURCE_MISSING))
        assertEquals(R.string.update_issue_incomplete_data, issueTextFor(ISSUE_INCOMPLETE_DATA))
        assertEquals(R.string.update_issue_many_chapters, issueTextFor(ISSUE_MANY_CHAPTERS))
        assertEquals(
            R.string.update_issue_many_chapters,
            issueTextFor("312 chapters appeared at once — update entries suppressed (source likely recovered)"),
        )
        assertEquals(R.string.update_issue_no_connection, issueTextFor("UnknownHostException: Unable to resolve host"))
        assertEquals(R.string.update_issue_unreadable, issueTextFor("NullPointerException: (no message)"))
    }

    @Test
    fun `a website opens only when there is an address`() {
        assertEquals("https://a.test/n/1", issueWebUrl("https://a.test/n/1", null))
        assertEquals("https://b.test/n/1", issueWebUrl("/n/1", "https://b.test"))
        assertNull(issueWebUrl("/n/1", null))
        assertNull(issueWebUrl("local://book", null))
        assertNull(issueWebUrl("httpfoo", null))
    }
}
