package io.grimoire.app.data.download

import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.UnknownHostException

class DownloadProblemTest {
    @Test
    fun `an error becomes something the user can act on`() {
        assertEquals(DownloadProblem.SOURCE_MISSING, downloadProblemFor(SourceNotInstalledException()))
        assertEquals(DownloadProblem.NO_CONNECTION, downloadProblemFor(UnknownHostException("x")))
        assertEquals(DownloadProblem.NOT_RESPONDING, downloadProblemFor(java.io.IOException("HTTP 503")))
        assertEquals(DownloadProblem.UNREADABLE, downloadProblemFor(EmptyChapterContentException("empty")))
    }

    @Test
    fun `reasons are read back, without the ones another version wrote`() {
        val problems = mapOf(12L to DownloadProblem.BLOCKED, 15L to DownloadProblem.UNREADABLE)
        assertEquals(problems, decodeDownloadProblems(encodeDownloadProblems(problems)))
        assertEquals(emptyMap<Long, DownloadProblem>(), decodeDownloadProblems(""))
        assertEquals(mapOf(3L to DownloadProblem.BLOCKED), decodeDownloadProblems("1:NEW_REASON,x,3:BLOCKED"))
    }

    @Test
    fun `stored reasons are bounded to the newest entries`() {
        val many = (1L..250L).associateWith { DownloadProblem.BLOCKED }
        val kept = decodeDownloadProblems(encodeDownloadProblems(many))
        assertEquals(MAX_DOWNLOAD_PROBLEMS, kept.size)
        assertEquals(null, kept[1L])
        assertEquals(DownloadProblem.BLOCKED, kept[51L])
        assertEquals(DownloadProblem.BLOCKED, kept[250L])
    }

    @Test
    fun `a run goes on while its novel has chapters waiting`() {
        val runs = DownloadRuns()
        runs.start(1, 10)
        runs.start(1, 11)
        runs.start(2, 20)
        runs.forgetFinished(stillRunning = setOf(1, 3))
        assertEquals(mapOf(1L to setOf(10L, 11L)), runs.started.value)
    }
}
