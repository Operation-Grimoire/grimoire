package io.grimoire.app.ui.screen.browse

import io.grimoire.app.data.book.LOCAL_PKG
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalFormatLabelTest {
    private val hash = "a".repeat(64)

    @Test
    fun `an imported book shows its real file type`() {
        assertEquals("EPUB", localFormatLabel(LOCAL_PKG, "epub:sha256:$hash"))
        assertEquals("TXT", localFormatLabel(LOCAL_PKG, "txt:sha256:$hash"))
    }

    @Test
    fun `unknown addresses and source novels show none`() {
        assertNull(localFormatLabel(LOCAL_PKG, "file:///book"))
        assertNull(localFormatLabel("io.grimoire.extension.en.test", "epub:sha256:$hash"))
    }
}
