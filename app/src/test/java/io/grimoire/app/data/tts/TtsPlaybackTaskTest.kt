package io.grimoire.app.data.tts

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class TtsPlaybackTaskTest {
    @Test fun loadFailureReachesFailureHandler() = runBlocking {
        var failure: Exception? = null
        val task = TtsPlaybackTask(this) { failure = it }
        task.launch { throw IOException("offline") }
        yield()
        assertEquals("offline", failure?.message)
    }

    @Test fun stoppedLoadCannotResumePlaybackOrReportAnError() = runBlocking {
        val loaded = CompletableDeferred<Unit>()
        var played = false
        var failed = false
        val task = TtsPlaybackTask(this) { failed = true }
        task.launch {
            withContext(NonCancellable) { loaded.await() }
            currentCoroutineContext().ensureActive()
            played = true
        }
        yield()
        task.cancel()
        loaded.complete(Unit)
        yield()
        assertFalse(played)
        assertFalse(failed)
    }

    @Test fun newerChapterSupersedesPendingLoad() = runBlocking {
        val loaded = CompletableDeferred<Unit>()
        val spoken = mutableListOf<String>()
        val task = TtsPlaybackTask(this) { throw it }
        task.launch { loaded.await(); spoken += "old" }
        yield()
        task.launch { spoken += "new" }
        loaded.complete(Unit)
        yield()
        assertEquals(listOf("new"), spoken)
    }

    /** 100 letters, an image, and 400 letters in two parts. */
    private val spoken = SpokenPlaces(
        listOf(PageContent.Text("x".repeat(100)), PageContent.Image("i"), PageContent.Text("y".repeat(400))).map { NovelPage(0, it) },
        listOf(Utterance(0, "", 0), Utterance(0, "", 2), Utterance(0, "", 2, 250)),
    )

    @Test fun onlyAnExplicitRestartOrTheEndStartsOver() {
        assertEquals(0, spoken.start(false, 0.9, 0))
        assertEquals(2, spoken.start(false, 0.9, null))
        assertEquals(2, spoken.start(true, 0.9, null))
        assertEquals(0, spoken.start(true, 1.0, null))
        assertEquals(0, spoken.start(false, 1.0, null))
    }

    @Test fun readAloudBeginsWithWhatHoldsThePlace() {
        assertEquals(0, spoken.start(false, 0.0, null))
        assertEquals(0, spoken.start(false, 0.05, null))
        assertEquals("After the image", 1, spoken.start(false, 0.4, null))
        assertEquals(1, spoken.start(false, 0.84, null))
        assertEquals(2, spoken.start(false, 0.85, null))
        // Nearly the end is not the end.
        assertEquals(2, spoken.start(false, 0.99, null))
    }

    @Test fun thePlaceIsWhatIsSpokenNext() {
        assertEquals(listOf(0.6, 0.85, 1.0), (0..2).map(spoken::after))
        for (index in 0..1) assertEquals(index + 1, spoken.start(false, spoken.after(index).toFloat().toDouble(), null))
    }
}
