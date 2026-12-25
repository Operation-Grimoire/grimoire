package io.grimoire.app.extension

import io.grimoire.api.model.lang.Language
import io.grimoire.api.source.Source
import io.grimoire.api.source.sourceIdFor
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import java.lang.reflect.Proxy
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

    private fun fakeSource(name: String, compatible: Boolean = true): Source = Proxy.newProxyInstance(
        Source::class.java.classLoader, arrayOf(Source::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getLang" -> if (compatible) Language.EN else throw AbstractMethodError("old api")
            "getName" -> name
            else -> error("Unexpected source call: ${method.name}")
        }
    } as Source

    @Test fun `syncedSourceNameFor sends plain loaded source name and never prefixes or package names`() {
        val rrInfo = ExtensionInfo("io.grimoire.ext.royalroad", "Grimoire: Royal Road", "1.0", 1, "RR", "rr.apk")
        val blankNameInfo = ExtensionInfo("io.grimoire.ext.blank", "Grimoire: Fallback Name", "1.0", 1, "B", "b.apk")
        val pkgLabelInfo = ExtensionInfo("io.grimoire.ext.pkgonly", "io.grimoire.ext.pkgonly", "1.0", 1, "P", "p.apk")
        val failedPrivate = ExtensionInfo("io.grimoire.ext.broken", "io.grimoire.ext.broken", "", 0L, "", "broken.ext")
        val oldApiInfo = ExtensionInfo("io.grimoire.ext.old", "Grimoire: Old", "1.0", 1, "O", "old.apk")

        val list = listOf(
            LoadedExtension(rrInfo, fakeSource("Royal Road")),
            LoadedExtension(blankNameInfo, fakeSource("   ")),
            LoadedExtension(pkgLabelInfo, fakeSource("")),
            LoadedExtension(failedPrivate, null, loadFailure = ExtensionLoadFailure.INVALID_FILE),
            LoadedExtension(oldApiInfo, fakeSource("Old", compatible = false)),
        )

        assertEquals("Royal Road", list.syncedSourceNameFor(sourceIdFor(rrInfo.packageName)))
        assertEquals("Fallback Name", list.syncedSourceNameFor(sourceIdFor(blankNameInfo.packageName)))
        assertNull("Never send raw package name", list.syncedSourceNameFor(sourceIdFor(pkgLabelInfo.packageName)))
        assertNull("Never send unloaded/failed stub", list.syncedSourceNameFor(sourceIdFor(failedPrivate.packageName)))
        assertNull("Never send incompatible source", list.syncedSourceNameFor(sourceIdFor(oldApiInfo.packageName)))
        assertNull("Never send for unloaded list", installed.syncedSourceNameFor(sourceIdFor("test.installed")))
        assertNull("Never send for local books", list.syncedSourceNameFor(LOCAL_SOURCE_ID))
        assertNull("Never send when missing", list.syncedSourceNameFor(sourceIdFor("test.missing")))
    }
}
