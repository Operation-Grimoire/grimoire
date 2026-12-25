package io.grimoire.app.extension

import io.grimoire.api.source.sourceIdFor
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    /** The library opens the page of a novel without its source with no package at all. */
    @Test fun `a page opened without its source finds it once it is installed`() {
        val id = sourceIdFor("test.installed")
        assertNull(emptyList<LoadedExtension>().serving("", id))
        assertEquals("test.installed", installed.serving("", id)?.info?.packageName)
        assertEquals("test.installed", installed.serving("test.installed", 0L)?.info?.packageName)
        assertNull(installed.serving("test.uninstalled", sourceIdFor("test.uninstalled")))
        assertNull(installed.serving(LOCAL_PKG, LOCAL_SOURCE_ID))
    }
}
