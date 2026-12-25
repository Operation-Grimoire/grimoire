package io.grimoire.app.data.libraryupdate

import io.grimoire.app.data.local.dao.SourceUpdateIssue
import io.grimoire.app.data.local.dao.UpdateIssueDao
import io.grimoire.app.data.local.entity.UpdateIssueEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateProblemsTest {
    private val dao = MemoryIssues()
    private val problems = UpdateProblems(dao)

    private suspend fun warned() = problems.needingAttention(excludeHidden = true).first()

    private fun issue(message: String, novelId: Long = 1) = UpdateIssueEntity(
        novelId = novelId, sourcePackage = "pkg", novelUrl = "/n/$novelId", novelTitle = "Novel $novelId",
        severity = 1, message = message, occurredAt = 0,
    )

    @Test fun `what only the user can fix warns at once`() = runTest {
        for (message in listOf(ISSUE_SOURCE_MISSING, UpdateFailure.BLOCKED.code, "CloudflareException: x")) {
            dao.clearForNovel(1)
            dao.recordFailure(issue(message))
            assertEquals(message, 1, warned())
        }
    }

    @Test fun `what may pass by itself warns after three failed updates in a row`() = runTest {
        val messages = listOf(
            UpdateFailure.NO_CONNECTION.code, UpdateFailure.NOT_RESPONDING.code, UpdateFailure.UNREADABLE.code,
            ISSUE_SOURCE_PAUSED, ISSUE_NO_CHAPTERS, ISSUE_CHAPTER_LIST_CHANGED, ISSUE_CHAPTERS_UNRECOGNISED,
        )
        for (message in messages) {
            dao.clearForNovel(1)
            val counts = List(4) { dao.recordFailure(issue(message)); warned() }
            assertEquals(message, listOf(0, 0, 1, 1), counts)
        }
    }

    @Test fun `too many chapters and a missing cover never warn`() = runTest {
        for (message in listOf(ISSUE_MANY_CHAPTERS, "312 chapters appeared at once — x", ISSUE_INCOMPLETE_DATA)) {
            repeat(5) { dao.recordFailure(issue(message)) }
            assertEquals(message, 0, warned())
        }
    }

    @Test fun `a clean update starts the count again`() = runTest {
        repeat(2) { dao.recordFailure(issue(ISSUE_NO_CHAPTERS)) }
        dao.clearForNovel(1)
        repeat(2) { dao.recordFailure(issue(ISSUE_NO_CHAPTERS)) }
        assertEquals(0, warned())
    }

    @Test fun `updates that fail for changing reasons are failures in a row`() = runTest {
        val reasons = listOf(
            UpdateFailure.NO_CONNECTION.code, UpdateFailure.NOT_RESPONDING.code, UpdateFailure.NO_CONNECTION.code, ISSUE_NO_CHAPTERS,
        )
        assertEquals(listOf(0, 0, 1, 1), reasons.map { dao.recordFailure(issue(it)); warned() })
        assertEquals(4, dao.getForNovel(1)!!.failures)
    }

    @Test fun `an update with a remark ends the failures in a row`() = runTest {
        for (remark in listOf(ISSUE_MANY_CHAPTERS, ISSUE_INCOMPLETE_DATA)) {
            repeat(2) { dao.recordFailure(issue(ISSUE_NO_CHAPTERS)) }
            dao.recordFailure(issue(remark))
            assertEquals(remark, listOf(0, 0, 1), List(3) { dao.recordFailure(issue(ISSUE_NO_CHAPTERS)); warned() })
            dao.clearForNovel(1)
        }
    }

    @Test fun `novels skipped with a blocked source warn at once like those that failed`() = runTest {
        val gate = SourceSyncGate()
        for (id in 1L..10L) {
            val tried = gate.run({ SourceSyncOutcome.Failure(UpdateFailure.BLOCKED) }) { UpdateFailure.BLOCKED.code }
            dao.recordFailure(issue(tried ?: skippedNovelIssue(gate.lastFailure), id))
        }
        assertEquals(10, warned())
    }

    @Test fun `a novel that fails or is skipped with its source has the same problem`() = runTest {
        dao.recordFailure(issue(UpdateFailure.NOT_RESPONDING.code))
        dao.recordFailure(issue(ISSUE_SOURCE_PAUSED))
        dao.recordFailure(issue("SocketTimeoutException: timeout"))
        assertEquals(1, warned())
    }

    @Test fun `trying again by hand keeps the count and the dismissal`() = runTest {
        dao.recordFailure(issue(ISSUE_NO_CHAPTERS))
        repeat(3) { dao.setIssue(issue(ISSUE_NO_CHAPTERS)) }
        dao.setIssue(issue(UpdateFailure.NO_CONNECTION.code))
        assertEquals(1, dao.getForNovel(1)!!.failures)
        assertEquals(UpdateFailure.NO_CONNECTION.code, dao.getForNovel(1)!!.message)
        dao.dismiss(1)
        dao.setIssue(issue(UpdateFailure.NO_CONNECTION.code))
        assertTrue(dao.getForNovel(1)!!.dismissed)
    }

    @Test fun `a problem first met by hand is no failed update`() = runTest {
        repeat(4) { dao.setIssue(issue(ISSUE_NO_CHAPTERS)) }
        assertEquals(0, dao.getForNovel(1)!!.failures)
        assertEquals(listOf(0, 0, 1), List(3) { dao.recordFailure(issue(ISSUE_NO_CHAPTERS)); warned() })
    }

    @Test fun `what only the user can fix also warns when met by hand`() = runTest {
        dao.setIssue(issue(UpdateFailure.BLOCKED.code))
        assertEquals(1, warned())
        assertEquals(0, dao.getForNovel(1)!!.failures)
    }

    @Test fun `trying again by hand never hides a novel that still fails`() = runTest {
        val failing = UpdateFailure.entries.map { it.code } + listOf(ISSUE_SOURCE_MISSING, ISSUE_NO_CHAPTERS, ISSUE_CHAPTER_LIST_CHANGED, ISSUE_CHAPTERS_UNRECOGNISED)
        for (before in failing) for (byHand in failing) {
            dao.clearForNovel(1)
            do dao.recordFailure(issue(before)) while (warned() == 0)
            val count = dao.getForNovel(1)!!.failures
            dao.setIssue(issue(byHand))
            assertEquals("$before, then $byHand", 1, warned())
            assertEquals("$before, then $byHand", count, dao.getForNovel(1)!!.failures)
        }
    }

    @Test fun `trying again by hand clears the warning once the novel updates`() = runTest {
        repeat(3) { dao.recordFailure(issue(ISSUE_NO_CHAPTERS)) }
        dao.setIssue(issue(ISSUE_MANY_CHAPTERS))
        assertEquals(0, warned())
    }

    @Test fun `a dismissed problem stays away until it is a different one`() = runTest {
        dao.recordFailure(issue(ISSUE_SOURCE_MISSING))
        dao.dismissAll(listOf(1))
        assertEquals(0, warned())
        repeat(5) { dao.recordFailure(issue(ISSUE_SOURCE_MISSING)) }
        assertEquals(0, warned())

        dao.recordFailure(issue(UpdateFailure.BLOCKED.code))
        assertFalse(dao.getForNovel(1)!!.dismissed)
        assertEquals(1, warned())
    }

    @Test fun `a dismissed problem that went away counts when it comes back`() = runTest {
        dao.recordFailure(issue(ISSUE_SOURCE_MISSING))
        dao.dismissAll(listOf(1))
        dao.clearForNovel(1)
        dao.recordFailure(issue(ISSUE_SOURCE_MISSING))
        assertEquals(1, warned())
    }

    @Test fun `novels are counted and not failures`() = runTest {
        for (id in 1L..3L) repeat(4) { dao.recordFailure(issue(ISSUE_NO_CHAPTERS, id)) }
        dao.recordFailure(issue(ISSUE_NO_CHAPTERS, 4))
        assertEquals(3, warned())
    }

    /** The rules are in the DAO's own functions. Its queries are tested in UpdateIssueQueriesTest. */
    private class MemoryIssues : UpdateIssueDao {
        private val rows = MutableStateFlow(emptyMap<Long, UpdateIssueEntity>())

        override fun getAll(excludeHidden: Boolean): Flow<List<UpdateIssueEntity>> =
            rows.map { all -> all.values.filterNot { it.dismissed } }

        override fun getAllWithSource(excludeHidden: Boolean): Flow<List<SourceUpdateIssue>> = error("Not used")
        override suspend fun clearForNovelsNotUpdated() = error("Not used")
        override suspend fun getForNovel(novelId: Long) = rows.value[novelId]
        override suspend fun insert(issue: UpdateIssueEntity) {
            check(issue.novelId !in rows.value) { "One row per novel" }
            rows.update { it + (issue.novelId to issue) }
        }
        override suspend fun clearForNovel(novelId: Long) = rows.update { it - novelId }
        override suspend fun dismiss(novelId: Long) = rows.update { all ->
            all.mapValues { (id, row) -> if (id == novelId) row.copy(dismissed = true) else row }
        }
    }
}
