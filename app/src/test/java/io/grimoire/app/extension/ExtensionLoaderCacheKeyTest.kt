package io.grimoire.app.extension

import io.grimoire.api.model.lang.Language
import io.grimoire.api.source.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy

class ExtensionLoaderCacheKeyTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun fakeSource(): Source = Proxy.newProxyInstance(
        Source::class.java.classLoader,
        arrayOf(Source::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getLang" -> Language.EN
            "getName" -> "Sample"
            else -> error("Unexpected call: ${method.name}")
        }
    } as Source

    @Test
    fun sameVersionAndPathReloadsWhenContentKeyChanges() {
        val extsDir = File(temp.root, "exts").apply { mkdirs() }
        val extFile = File(extsDir, "io.grimoire.extension.en.sample.ext").apply {
            writeText("bytes")
            setReadOnly()
        }
        var loads = 0
        val loader = ExtensionLoader(
            privateExtsDir = extsDir,
            hostApiVersion = "1.5.0",
            instantiateSource = {
                loads++
                fakeSource()
            },
        )

        val infoA = ExtensionInfo(
            packageName = "io.grimoire.extension.en.sample",
            label = "Sample",
            versionName = "1.0",
            versionCode = 5,
            sourceClassName = "Sample",
            apkPath = extFile.path,
            minimumApiVersion = "1.5",
            origin = ExtensionOrigin.PRIVATE,
            contentKey = "sha-a",
        )
        val first = loader.load(infoA)
        val cached = loader.load(infoA)
        assertNotNull(first?.source)
        assertSame("Identical contentKey must reuse cached Source", first!!.source, cached!!.source)
        assertEquals(1, loads)

        val reloaded = loader.load(infoA.copy(contentKey = "sha-b"))
        assertNotNull(reloaded?.source)
        assertNotSame("Changed contentKey must mint a new Source", first.source, reloaded!!.source)
        assertEquals(2, loads)
    }

    @Test
    fun privateArchiveOutsideExtsDirIsRejectedAsInvalidFile() {
        val extsDir = File(temp.root, "exts").apply { mkdirs() }
        val outside = File(temp.root, "escape.ext").apply {
            writeText("evil")
            setReadOnly()
        }
        var loads = 0
        val loader = ExtensionLoader(
            privateExtsDir = extsDir,
            hostApiVersion = "1.5.0",
            instantiateSource = {
                loads++
                fakeSource()
            },
        )
        val info = ExtensionInfo(
            packageName = "io.grimoire.extension.en.escape",
            label = "Escape",
            versionName = "1.0",
            versionCode = 1,
            sourceClassName = "Escape",
            apkPath = outside.path,
            origin = ExtensionOrigin.PRIVATE,
        )
        val result = loader.load(info)
        assertNotNull(result)
        assertNull(result!!.source)
        assertEquals(ExtensionLoadFailure.INVALID_FILE, result.loadFailure)
        assertFalse(result.isCompatible)
        assertEquals(0, loads)
    }

    @Test
    fun writablePrivateArchiveSelfHealsToReadOnlyBeforeLoading() {
        val extsDir = File(temp.root, "exts").apply { mkdirs() }
        val extFile = File(extsDir, "io.grimoire.extension.en.writable.ext").apply {
            writeText("bytes")
        }
        assertTrue(extFile.canWrite())

        val loader = ExtensionLoader(
            privateExtsDir = extsDir,
            hostApiVersion = "1.5.0",
            instantiateSource = { fakeSource() },
        )
        val info = ExtensionInfo(
            packageName = "io.grimoire.extension.en.writable",
            label = "Writable",
            versionName = "1.0",
            versionCode = 1,
            sourceClassName = "Writable",
            apkPath = extFile.path,
            origin = ExtensionOrigin.PRIVATE,
            contentKey = "k1",
        )
        val loaded = loader.load(info)
        assertNotNull(loaded?.source)
        assertTrue(loaded!!.isCompatible)
        assertFalse("Loader must enforce read-only before class loading", extFile.canWrite())
    }
}
