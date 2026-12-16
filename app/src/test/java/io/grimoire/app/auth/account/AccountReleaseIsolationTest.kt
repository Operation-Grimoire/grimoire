package io.grimoire.app.auth.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * What a release build has of sign-in and sync: the browser's way back, and nothing of the
 * debug build's local sync (its `adb` receiver, its plain-HTTP network rule, its code).
 */
class AccountReleaseIsolationTest {
    private val main = File("src/main")
    private val android = "http://schemas.android.com/apk/res/android"

    private fun manifest(dir: File): Element = DocumentBuilderFactory.newInstance()
        .apply { isNamespaceAware = true }
        .newDocumentBuilder()
        .parse(File(dir, "AndroidManifest.xml"))
        .documentElement

    private fun Element.children(tag: String): List<Element> {
        val nodes = getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    @Test fun theBrowsersWayBackIsTheAppsOwnScheme() {
        val redirect = manifest(main).children("activity")
            .single { it.getAttributeNS(android, "name") == "com.operationleyline.cardea.android.CardeaRedirectActivity" }
        assertEquals("true", redirect.getAttributeNS(android, "exported"))
        val data = redirect.children("data").single()
        assertEquals("org.grimoireapp.app", data.getAttributeNS(android, "scheme"))
        assertEquals("auth", data.getAttributeNS(android, "host"))
        val filter = redirect.children("intent-filter").single()
        val categories = filter.children("category").map { it.getAttributeNS(android, "name") }
        assertTrue("android.intent.category.BROWSABLE" in categories)
        // The scheme and host cover both registered addresses.
        for (uri in listOf(AccountConfig.REDIRECT_URI, AccountConfig.LOGOUT_URI)) {
            assertTrue(uri, uri.startsWith("org.grimoireapp.app://auth/"))
        }
    }

    @Test fun theMainManifestHasNoDebugSync() {
        val manifest = manifest(main)
        assertTrue(manifest.children("receiver").none { "DebugSync" in it.getAttributeNS(android, "name") })
        val application = manifest.children("application").single()
        // A release build keeps Android's default: no plain HTTP anywhere.
        assertFalse(application.hasAttributeNS(android, "networkSecurityConfig"))
        assertFalse(application.getAttributeNS(android, "usesCleartextTraffic") == "true")
    }

    @Test fun noMainCodeReachesTheDebugBuild() {
        val offenders = File(main, "java").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { file -> file.readLines().any { it.startsWith("import io.grimoire.app.debug.") } }
            .map { it.relativeTo(main).path }
            .toList()
        assertEquals(emptyList<String>(), offenders)
    }
}
