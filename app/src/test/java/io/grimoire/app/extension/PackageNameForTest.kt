package io.grimoire.app.extension

import io.grimoire.api.source.sourceIdFor
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import org.junit.Assert.assertEquals
import org.junit.Test

class PackageNameForTest {
    private val installed = listOf(
        LoadedExtension(ExtensionInfo("test.installed", "Grimoire: Test", "1.0", 1, "Test", "test.apk"), null),
    )

    @Test fun `an installed source is opened through its extension`() {
        assertEquals("test.installed", installed.packageNameFor(sourceIdFor("test.installed")))
    }

    /** Downloads and Library still open the saved chapter; the reader then needs no source. */
    @Test fun `a source without its extension has an empty package instead of none`() {
        assertEquals("", installed.packageNameFor(sourceIdFor("test.uninstalled")))
        assertEquals("", emptyList<LoadedExtension>().packageNameFor(sourceIdFor("test.installed")))
    }

    @Test fun `imported books use the local package`() {
        assertEquals(LOCAL_PKG, emptyList<LoadedExtension>().packageNameFor(LOCAL_SOURCE_ID))
    }
}
