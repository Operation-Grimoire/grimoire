package io.grimoire.app.ui.screen.webview

import org.junit.Assert.assertEquals
import org.junit.Test

class WebPageTitleTest {
    @Test fun `the title is the site`() {
        assertEquals("example.org", webPageTitle("https://www.example.org/novel/1?page=2"))
        assertEquals("m.example.org", webPageTitle("https://m.example.org"))
        // Not a valid URI, though browsers open it.
        assertEquals("example.org", webPageTitle("https://example.org/a b|c"))
        assertEquals("about:blank", webPageTitle("about:blank"))
    }
}
