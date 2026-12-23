package io.grimoire.app.ui.screen.settings.common

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ImmediateSettingsTest {

    @Test
    fun `changes made just before leaving are all saved in order`() = runBlocking {
        val screen = CoroutineScope(Job() + Dispatchers.Unconfined)
        val writer = SettingWriter(screen)
        val gate = CompletableDeferred<Unit>()
        val saved = mutableListOf<Int>()

        val jobs = listOf(
            writer.write { gate.await(); saved += 1 },
            writer.write { saved += 2 },
            writer.write { saved += 3 },
        )
        screen.cancel()
        gate.complete(Unit)
        jobs.forEach { it.join() }

        assertEquals(listOf(1, 2, 3), saved)
    }

    @Test
    fun `only languages that differ from the global choice are marked`() {
        assertEquals(LanguageDiff.NONE, languageDiff(checkedHere = true, inGlobal = true))
        assertEquals(LanguageDiff.NONE, languageDiff(checkedHere = false, inGlobal = false))
        assertEquals(LanguageDiff.ADDED_HERE, languageDiff(checkedHere = true, inGlobal = false))
        assertEquals(LanguageDiff.HIDDEN_HERE, languageDiff(checkedHere = false, inGlobal = true))
    }
}
