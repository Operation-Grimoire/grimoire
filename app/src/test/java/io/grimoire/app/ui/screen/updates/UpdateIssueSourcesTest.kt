package io.grimoire.app.ui.screen.updates

import io.grimoire.app.data.libraryupdate.ISSUE_MANY_CHAPTERS
import io.grimoire.app.data.libraryupdate.ISSUE_NO_CHAPTERS
import io.grimoire.app.data.libraryupdate.ISSUE_SOURCE_MISSING
import io.grimoire.app.data.libraryupdate.ISSUE_SOURCE_PAUSED
import io.grimoire.app.data.libraryupdate.UpdateFailure
import io.grimoire.app.data.libraryupdate.UpdateProblem
import io.grimoire.app.data.local.dao.SourceUpdateIssue
import io.grimoire.app.data.local.entity.UpdateIssueEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateIssueSourcesTest {
    private fun issue(id: Long, source: Long, message: String, title: String = "Novel $id", pkg: String = "") = SourceUpdateIssue(
        UpdateIssueEntity(
            novelId = id, sourcePackage = pkg, novelUrl = "/n/$id", novelTitle = title,
            severity = 1, message = message, occurredAt = 0,
        ),
        sourceId = source,
    )

    private val alpha = SourceDetails("pkg.alpha", "Alpha", "https://alpha.test", installed = true)
    private val beta = SourceDetails("pkg.beta", "beta")

    @Test fun `one missing source is one group with one install button`() {
        val group = groupBySource(List(40) { issue(it + 1L, 2, ISSUE_SOURCE_MISSING) }, mapOf(2L to beta)).single()
        assertEquals(40, group.novels.size)
        assertEquals(SourceFix.Install, group.fix)
        assertEquals(UpdateProblem.SOURCE_MISSING, group.sharedProblem)
        assertEquals("pkg.beta", group.packageFor(group.novels.first()))
    }

    @Test fun `a blocked source opens the website of a blocked novel`() {
        val group = groupBySource(
            listOf(issue(1, 1, ISSUE_SOURCE_PAUSED, "A"), issue(2, 1, UpdateFailure.BLOCKED.code, "B")), mapOf(1L to alpha),
        ).single()
        assertEquals(SourceFix.OpenWebsite("https://alpha.test/n/2", 2), group.fix)
        assertNull(group.sharedProblem)
    }

    @Test fun `without an address or a source to install there is only trying again`() {
        val blocked = groupBySource(listOf(issue(1, 1, UpdateFailure.BLOCKED.code)), emptyMap()).single()
        assertEquals(SourceFix.Retry, blocked.fix)
        assertNull(blocked.packageFor(blocked.novels.single()))
        val installedNow = groupBySource(listOf(issue(1, 1, ISSUE_SOURCE_MISSING)), mapOf(1L to alpha)).single()
        assertEquals(SourceFix.Retry, installedNow.fix)
    }

    @Test fun `what the user can fix comes first, then names and titles in order`() {
        val groups = groupBySource(
            listOf(
                issue(1, 1, ISSUE_NO_CHAPTERS, "b"), issue(2, 1, ISSUE_MANY_CHAPTERS, "A"),
                issue(3, 3, ISSUE_NO_CHAPTERS), issue(4, 2, ISSUE_SOURCE_MISSING),
            ),
            mapOf(1L to alpha, 2L to beta, 3L to SourceDetails("pkg.aardvark", "aardvark")),
        )
        assertEquals(listOf(2L, 3L, 1L), groups.map { it.sourceId })
        assertEquals(listOf("A", "b"), groups.last().novels.map { it.issue.novelTitle })
    }

    @Test fun `a website opens only when there is an address`() {
        assertEquals("https://a.test/n/1", issueWebUrl("https://a.test/n/1", null))
        assertEquals("https://b.test/n/1", issueWebUrl("/n/1", "https://b.test"))
        assertNull(issueWebUrl("/n/1", null))
        assertNull(issueWebUrl("local://book", null))
        assertNull(issueWebUrl("httpfoo", null))
    }
}
