package io.grimoire.app.ui.screen.reader

import io.grimoire.app.R
import io.grimoire.reading.ChapterLoadException
import io.grimoire.reading.ChapterLoadFailure
import io.grimoire.reading.anchor.CheckpointNotice
import io.grimoire.ui.reader.MARK_AS_READ_PARAGRAPHS
import io.grimoire.ui.reader.ReaderColorTheme
import io.grimoire.ui.reader.readerColors
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class ReaderMessagesTest {
    @Test fun retryRepeatsTheChapterLookupOnlyWhenTheChapterWasMissing() {
        for (error in ReaderLoadError.entries) {
            var lookups = 0
            var reloads = 0
            retryReaderLoad(error, { lookups++ }, { reloads++ })
            assertEquals(error.name, if (error == ReaderLoadError.CHAPTER_MISSING) 1 else 0, lookups)
            assertEquals(1, lookups + reloads)
        }
    }

    @Test fun `a chapter that did not load says why in the reader's terms`() {
        assertEquals(ReaderLoadError.TIMEOUT, readerLoadError(SocketTimeoutException("timeout")))
        assertEquals(ReaderLoadError.SOURCE_MISSING, readerLoadError(ChapterLoadException(ChapterLoadFailure.SOURCE_UNAVAILABLE)))
        assertEquals(ReaderLoadError.NO_TEXT, readerLoadError(ChapterLoadException(ChapterLoadFailure.PAGES_UNSUPPORTED)))
        assertEquals(ReaderLoadError.POSITION_UNSAVED, readerLoadError(PositionUnsavedException()))
        assertEquals(ReaderLoadError.FAILED, readerLoadError(IllegalStateException("HTTP 503")))
        assertEquals(ReaderLoadError.OFFLINE, readerLoadError(ChapterLoadException(ChapterLoadFailure.OFFLINE)))
        assertEquals(R.string.reader_offline_not_downloaded_title, ReaderLoadError.OFFLINE.title)
        assertEquals(R.string.reader_offline_not_downloaded_body, ReaderLoadError.OFFLINE.message)
        assertEquals(R.string.reader_error_load, ReaderLoadError.FAILED.message)
        assertNull(ReaderLoadError.FAILED.title)
    }

    @Test fun `a website that cannot be reached is only called offline when the phone is`() {
        val unreachable = listOf(
            UnknownHostException("example.org"), ConnectException("refused"), IOException("wrapped", UnknownHostException("example.org")),
        )
        for (failure in unreachable) {
            val connected = readerLoadError(failure, offline = false)
            assertEquals("$failure", ReaderLoadError.FAILED, connected)
            assertTrue("$failure", connected.showsWebViewAction())
            val offline = readerLoadError(failure, offline = true)
            assertEquals("$failure", ReaderLoadError.OFFLINE, offline)
            assertFalse("$failure", offline.showsWebViewAction())
        }
    }

    @Test fun `open website is omitted when offline or when the chapter is missing`() {
        for (error in ReaderLoadError.entries) {
            val expected = error != ReaderLoadError.OFFLINE && error != ReaderLoadError.CHAPTER_MISSING
            assertEquals(error.name, expected, error.showsWebViewAction())
        }
    }

    @Test fun `without a connection that is the reason, whatever failed first`() {
        assertEquals(ReaderLoadError.OFFLINE, readerLoadError(ChapterLoadException(ChapterLoadFailure.SOURCE_UNAVAILABLE), offline = true))
        assertEquals(ReaderLoadError.OFFLINE, readerLoadError(SocketTimeoutException("timeout"), offline = true))
        assertEquals(ReaderLoadError.OFFLINE, readerLoadError(IllegalStateException("anything"), offline = true))
        // A connection would not help with these.
        assertEquals(ReaderLoadError.NO_TEXT, readerLoadError(ChapterLoadException(ChapterLoadFailure.PAGES_UNSUPPORTED), offline = true))
        assertEquals(ReaderLoadError.POSITION_UNSAVED, readerLoadError(PositionUnsavedException(), offline = true))
    }

    @Test fun `a restored position is only mentioned when something is left to do`() {
        val silent = listOf(CheckpointNotice.LEGACY, CheckpointNotice.RELOCATED, CheckpointNotice.COARSE, CheckpointNotice.HIDDEN)
        silent.forEach { assertNull(it.name, readerPositionMessage(it)) }
        val lost = listOf(CheckpointNotice.CHANGED, CheckpointNotice.INVALID, CheckpointNotice.UNSUPPORTED, CheckpointNotice.IDENTITY)
        lost.forEach { assertEquals(it.name, ReaderPositionMessage.LOST, readerPositionMessage(it)) }
        assertEquals(ReaderPositionMessage.EMPTY, readerPositionMessage(CheckpointNotice.EMPTY))
        assertEquals(ReaderPositionMessage.RELOAD, readerPositionMessage(CheckpointNotice.RELOAD))
    }

    @Test fun `only a chapter on the web has a website to open`() {
        assertEquals("https://example.org/c/1", chapterWebUrl("https://example.org/c/1", null))
        assertEquals("https://example.org/c/1", chapterWebUrl("/c/1", "https://example.org"))
        val shared = "https://example.org/read?chapter=shared#preview"
        assertEquals(shared, chapterWebUrl(shared, null))
        assertEquals(shared, chapterWebUrl("/read?chapter=shared#preview", "https://example.org"))
        assertNull(chapterWebUrl("/c/1", null))
        assertNull(chapterWebUrl("epub:sha256:abc/OEBPS/one.xhtml", null))
        assertNull(chapterWebUrl("epub:sha256:abc/OEBPS/one.xhtml", "https://example.org"))
        assertNull(chapterWebUrl("local://book/0", null))
        assertNull(chapterWebUrl("javascript:alert(1)", null))
    }

    @Test fun `near the end is at least the last paragraph`() {
        assertEquals(1, MARK_AS_READ_PARAGRAPHS.first)
    }

    @Test fun `text and errors are readable on every page colour`() {
        ReaderColorTheme.entries.forEach { theme ->
            val colors = theme.readerColors
            listOf(colors.foreground, colors.error).forEach { color ->
                val (light, dark) = listOf(color.luminance(), colors.background.luminance()).sortedDescending()
                assertTrue("$theme", (light + 0.05f) / (dark + 0.05f) >= 4.5f)
            }
        }
    }
}
