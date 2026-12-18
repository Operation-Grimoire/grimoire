package io.grimoire.app.extension

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Ensures private extension binaries (`files/exts/`) can never be included in
 * Android Auto Backup or device-to-device transfer: restored files would arrive
 * writable (violating Android 14+ DCL) and bypass install-time verification.
 */
class BackupRulesTest {

    private val xmlDir = File("src/main/res/xml")

    @Test
    fun fullBackupRulesExcludePrivateExtensionsAndNeverIncludeThem() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(xmlDir, "backup_rules.xml"))
        assertSectionExcludesExts(doc.documentElement, "backup_rules.xml")
    }

    @Test
    fun dataExtractionRulesExcludePrivateExtensionsInCloudAndDeviceTransfer() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(xmlDir, "data_extraction_rules.xml"))
        val cloud = doc.getElementsByTagName("cloud-backup").item(0) as Element
        val transfer = doc.getElementsByTagName("device-transfer").item(0) as Element
        assertSectionExcludesExts(cloud, "data_extraction_rules.xml#cloud-backup")
        assertSectionExcludesExts(transfer, "data_extraction_rules.xml#device-transfer")
    }

    private fun assertSectionExcludesExts(section: Element, label: String) {
        val includes = section.getElementsByTagName("include")
        assertTrue(
            "$label must remain an explicit allowlist so unlisted paths like file/exts/ stay excluded",
            includes.length > 0,
        )
        for (i in 0 until includes.length) {
            val el = includes.item(i) as Element
            val domain = el.getAttribute("domain")
            val path = el.getAttribute("path")
            if (domain == "file" || domain == "root") {
                assertFalse(
                    "$label must never include $domain/$path (would cover exts/)",
                    path == "." || path == "./" || path == "" || path.startsWith("exts") || path.startsWith("files"),
                )
            }
        }
    }
}
