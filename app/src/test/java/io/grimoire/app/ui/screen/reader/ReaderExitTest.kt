package io.grimoire.app.ui.screen.reader

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderExitTest {
    private var resumed = 0
    private val failures = mutableListOf<Exception>()

    private suspend fun exit(save: suspend () -> Boolean) = saveBeforeExit(save, { failures += it }, { resumed++ })

    @Test fun `a cancelled save resumes the reader so it can be closed again`() = runTest {
        var returned = false
        val exit = launch(start = CoroutineStart.UNDISPATCHED) {
            exit { awaitCancellation() }
            returned = true
        }
        assertEquals(0, resumed)

        exit.cancelAndJoin()

        assertTrue(exit.isCancelled)
        assertFalse(returned)
        assertEquals(1, resumed)
        assertTrue(failures.isEmpty())
        assertTrue(exit { true })
    }

    @Test fun `a saved exit does not resume the reader`() = runTest {
        val written = CompletableDeferred(Unit)
        assertTrue(exit { written.await(); true })
        assertEquals(0, resumed)
        assertTrue(failures.isEmpty())
    }

    @Test fun `an unsaved exit resumes the reader and reports only real failures`() = runTest {
        assertFalse(exit { false })
        assertEquals(1, resumed)
        assertTrue(failures.isEmpty())

        val failure = IllegalStateException("disk")
        assertFalse(exit { throw failure })
        assertEquals(2, resumed)
        assertEquals(listOf<Exception>(failure), failures)
    }
}
