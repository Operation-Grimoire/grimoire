package io.grimoire.reading.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies every address, `SourceKey`, and `DesktopPublicKey` shared test vector of Section 2.
 */
class SyncRepoUrlsTest {
    @Test fun everyEligibleVectorNormalizesAndHashesToExactExpectedRepoId() {
        val vectors = listOf(
            Triple(
                "  HTTPS://GitHub.COM:443/alice/my-exts/releases/download/latest/index.json  ",
                "https://github.com/alice/my-exts/releases/download/latest/index.json" to "https://github.com/alice/my-exts/releases/download/latest/",
                "rep_bowt24kcltoivpdkqkxubj5ho3",
            ),
            Triple(
                "https://github.com/alice/my-exts/releases/download/latest/jar-index.json",
                "https://github.com/alice/my-exts/releases/download/latest/jar-index.json" to "https://github.com/alice/my-exts/releases/download/latest/",
                "rep_bowt24kcltoivpdkqkxubj5ho3",
            ),
            Triple(
                "https://extensions.example.org/grimoire/index.json",
                "https://extensions.example.org/grimoire/index.json" to "https://extensions.example.org/grimoire/",
                "rep_fhighwjjnudmvfhrwjfltphchj",
            ),
            Triple(
                "https://extensions.example.org/grimoire/jar-index.json",
                "https://extensions.example.org/grimoire/jar-index.json" to "https://extensions.example.org/grimoire/",
                "rep_fhighwjjnudmvfhrwjfltphchj",
            ),
            Triple(
                "https://extensions.example.org/grimoire/INDEX.JSON",
                "https://extensions.example.org/grimoire/INDEX.JSON" to "https://extensions.example.org/grimoire/INDEX.JSON",
                "rep_sendhdje3sdxfdd4vcvqovc2z7",
            ),
            Triple(
                "https://extensions.example.org/grimoire/JAR-INDEX.JSON",
                "https://extensions.example.org/grimoire/JAR-INDEX.JSON" to "https://extensions.example.org/grimoire/JAR-INDEX.JSON",
                "rep_aku6pkmrst36xs3hcjoiaip4qg",
            ),
            Triple(
                "https://example.org/INDEX.JSON",
                "https://example.org/INDEX.JSON" to "https://example.org/INDEX.JSON",
                "rep_bu3wgr432lh5xeiqpzdpvr5pq2",
            ),
            Triple(
                "https://extensions.example.org:8443/custom-android.json",
                "https://extensions.example.org:8443/custom-android.json" to "https://extensions.example.org:8443/custom-android.json",
                "rep_gccgt3il6g74hywcojosrcwktf",
            ),
            Triple(
                "https://extensions.example.org/a/../sub/feed%2ejson",
                "https://extensions.example.org/sub/feed.json" to "https://extensions.example.org/sub/feed.json",
                "rep_n34hk5n6r5tmpqp2heinyl2gui",
            ),
            Triple(
                "https://example.org./index.json",
                "https://example.org/index.json" to "https://example.org/",
                "rep_q6tduhokl3a534cf4qcgglwkcg",
            ),
            Triple(
                "https://example.org:0443/index.json",
                "https://example.org/index.json" to "https://example.org/",
                "rep_q6tduhokl3a534cf4qcgglwkcg",
            ),
            Triple(
                "https://example.org/a/%2e%2e/index.json",
                "https://example.org/index.json" to "https://example.org/",
                "rep_q6tduhokl3a534cf4qcgglwkcg",
            ),
            Triple(
                "https://example.org/../index.json",
                "https://example.org/index.json" to "https://example.org/",
                "rep_q6tduhokl3a534cf4qcgglwkcg",
            ),
            Triple(
                "https://example.org/a/b/../../../index.json",
                "https://example.org/index.json" to "https://example.org/",
                "rep_q6tduhokl3a534cf4qcgglwkcg",
            ),
            Triple(
                "https://example.org/index%2ejson",
                "https://example.org/index.json" to "https://example.org/",
                "rep_q6tduhokl3a534cf4qcgglwkcg",
            ),
            Triple(
                "https://example.org:08443/index.json",
                "https://example.org:8443/index.json" to "https://example.org:8443/",
                "rep_6ev73p7xctwp5tiws62r2d5gbx",
            ),
            Triple(
                "https://xn--bcher-kva.example/index.json",
                "https://xn--bcher-kva.example/index.json" to "https://xn--bcher-kva.example/",
                "rep_k6elzkf3t2scs32qzrhpcs43zd",
            ),
            Triple(
                "https://github.com:8443/Operation-Grimoire/grimoire-extensions/releases/download/latest/index.json",
                "https://github.com:8443/Operation-Grimoire/grimoire-extensions/releases/download/latest/index.json" to
                    "https://github.com:8443/Operation-Grimoire/grimoire-extensions/releases/download/latest/",
                "rep_s6myfqoyhkpsvd5nyqsdsgdllz",
            ),
            Triple(
                "https://example.org/%2f/index.json",
                "https://example.org/%2F/index.json" to "https://example.org/%2F/",
                "rep_ipt6uidhfrvnex6mv24jcvripf",
            ),
            Triple(
                "https://example.org/a%3cb/index.json",
                "https://example.org/a%3Cb/index.json" to "https://example.org/a%3Cb/",
                "rep_o7s5tfy3izsz4egc5hdfteqzdh",
            ),
            Triple(
                "https://example.org/v1+beta/index.json",
                "https://example.org/v1+beta/index.json" to "https://example.org/v1+beta/",
                "rep_pvx3qlraggd6r4io26zprvciqf",
            ),
            Triple(
                "https://example.org/a%20b/index.json",
                "https://example.org/a%20b/index.json" to "https://example.org/a%20b/",
                "rep_2pchr3mtwzankul3bgyzkiuxer",
            ),
            Triple(
                "https://example.org/%c3%a9/index.json",
                "https://example.org/%C3%A9/index.json" to "https://example.org/%C3%A9/",
                "rep_ohmg4xitdomgs3tum3b3vuxsfu",
            ),
            Triple(
                "https://example.org/%E6%97%A5%E6%9C%AC%E8%AA%9E/index.json",
                "https://example.org/%E6%97%A5%E6%9C%AC%E8%AA%9E/index.json" to "https://example.org/%E6%97%A5%E6%9C%AC%E8%AA%9E/",
                "rep_qf7qvkn6zud2trqcyjuikkae2s",
            ),
        )
        for ((raw, expectedUrls, expectedId) in vectors) {
            val actual = SyncRepoUrls.classify(raw)
            assertEquals(
                raw,
                SyncRepoUrl.Eligible(expectedUrls.first, expectedUrls.second, expectedId),
                actual,
            )
            // Idempotent: classifying the normalized URL returns the exact same result.
            assertEquals(actual, SyncRepoUrls.classify(expectedUrls.first))
        }
    }

    @Test fun officialVectorsClassifyAsOfficialBeforeCustomLocatorRule() {
        val official = listOf(
            "https://github.com/Operation-Grimoire/grimoire-extensions/releases/download/latest/index.json",
            "https://github.com/operation-grimoire/grimoire-extensions/releases/download/latest/jar-index.json",
            "https://github.com/Operation-Grimoire/grimoire-extensions/releases/download/latest/INDEX.JSON",
            "  HTTPS://GitHub.COM:443/Operation-Grimoire/Grimoire-Extensions/releases/download/latest/JAR-INDEX.JSON\t\n",
        )
        for (raw in official) {
            assertEquals(raw, SyncRepoUrl.Official, SyncRepoUrls.classify(raw))
        }
    }

    @Test fun everyRejectedVectorIsLocalOnlyIncludingLocatorCapAndHostBounds() {
        // Host of 254 bytes ending in '.' (4 * 63 + 3 dots + trailing dot = 256? Construct exact 254 bytes ending in '.').
        // 63 + 1 + 63 + 1 + 63 + 1 + 61 + 1 ('.') = 254 bytes!
        val host254WithDot = "${"a".repeat(63)}.${"b".repeat(63)}.${"c".repeat(63)}.${"d".repeat(61)}."
        assertEquals(254, host254WithDot.length)

        // Locator > 2,000 bytes: "https://example.org/" (20) + 1980 + "/" (1) = 2,001 bytes -> rejected!
        // "https://example.org/" (20) + 1979 + "/" (1) = 2,000 bytes -> accepted (and its jar-index.json sibling is 2,014 bytes -> accepted!).
        val locator2001 = "https://example.org/" + "v".repeat(1_980) + "/index.json"
        val locator2000 = "https://example.org/" + "v".repeat(1_979) + "/index.json"
        val locator2000Sibling = "https://example.org/" + "v".repeat(1_979) + "/jar-index.json"
        val accepted2000 = SyncRepoUrls.classify(locator2000) as SyncRepoUrl.Eligible
        assertEquals(2_000, accepted2000.locator.length)
        assertEquals(locator2000Sibling, SyncRepoUrls.siblingJarIndexUrl(locator2000))
        val acceptedSibling = SyncRepoUrls.classify(locator2000Sibling) as SyncRepoUrl.Eligible
        assertEquals(accepted2000.repoId, acceptedSibling.repoId)
        assertEquals(2_014, acceptedSibling.normalizedUrl.length)

        val rejected = listOf(
            // Scheme / auth / query / fragment
            "http://extensions.example.org/index.json",
            "https://user:pass@extensions.example.org/index.json",
            "https://@example.org/index.json",
            "https://extensions.example.org/index.json?token=abc",
            "https://example.org/index.json?",
            "https://extensions.example.org/index.json#top",
            "https://example.org/index.json#",
            // Ports
            "https://example.org:/index.json",
            "https://example.org:0/index.json",
            "https://example.org:65536/index.json",
            "https://example.org:+443/index.json",
            "https://example.org:8443:8443/index.json",
            // Hosts
            "https://localhost:8443/index.json",
            "https://localhost./index.json",
            "https://192.168.1.50/index.json",
            "https://192.168.1.50./index.json",
            "https://127.0.0.1./index.json",
            "https://0x7f000001/index.json",
            "https://0177.0.0.1/index.json",
            "https://2130706433/index.json",
            "https://[::1]/jar-index.json",
            "https://nas.local/index.json",
            "https://nas.local./index.json",
            "https://repo.corp.internal/index.json",
            "https://example.org../index.json",
            "https://bücher.example/index.json",
            "https://straße.de/index.json",
            "https://ex%61mple.org/index.json",
            "https://example.3abc/index.json",
            "https://example.123a/index.json",
            "https://example.01a/index.json",
            "https://$host254WithDot/index.json",
            // Paths & bounds
            "https://example.org/a<b/index.json",
            "https://example.org/a>b/index.json",
            "https://example.org/a\"b/index.json",
            "https://example.org/a{b}/index.json",
            "https://example.org/a|b/index.json",
            "https://example.org/a^b/index.json",
            "https://example.org/a`b/index.json",
            "https://example.org/a[b]/index.json",
            "https://example.org/a b/index.json",
            "https://example.org/日本語/index.json",
            "https://example.org\\index.json",
            "\u00A0https://example.org/index.json",
            "https://example.org//index.json",
            "https://example.org/a//b/index.json",
            "https://example.org/index.json/",
            "https://example.org/index.json/.",
            "https://example.org/index.json/a/..",
            "https://example.org/index.json/%2e",
            "https://example.org/index.json/a/%2e%2e",
            "https://example.org/.",
            "https://example.org/..",
            "https://example.org/.json",
            "https://extensions.example.org/index.html",
            "https://example.org/%2/index.json",
            locator2001,
            "",
            "   ",
        )
        for (raw in rejected) {
            assertEquals("Expected LocalOnly for: $raw", SyncRepoUrl.LocalOnly, SyncRepoUrls.classify(raw))
        }
        assertEquals(SyncRepoUrl.LocalOnly, SyncRepoUrls.classify(null))
    }

    @Test fun siblingJarIndexUrlAndDisplayAddressRespectExactLowercaseRule() {
        assertEquals(
            "https://extensions.example.org/grimoire/jar-index.json",
            SyncRepoUrls.siblingJarIndexUrl("https://extensions.example.org/grimoire/index.json"),
        )
        // Mixed-case INDEX.JSON and custom filenames do NOT have a sibling jar-index.json!
        assertNull(SyncRepoUrls.siblingJarIndexUrl("https://extensions.example.org/grimoire/INDEX.JSON"))
        assertNull(SyncRepoUrls.siblingJarIndexUrl("https://extensions.example.org/grimoire/custom.json"))
        assertNull(SyncRepoUrls.siblingJarIndexUrl("https://github.com/Operation-Grimoire/grimoire-extensions/releases/download/latest/index.json"))

        assertEquals("https://extensions.example.org/grimoire/", SyncRepoUrls.displayAddress("https://extensions.example.org/grimoire/index.json"))
        assertEquals("https://extensions.example.org/grimoire/", SyncRepoUrls.displayAddress("https://extensions.example.org/grimoire/jar-index.json"))
        assertEquals("https://extensions.example.org/grimoire/INDEX.JSON", SyncRepoUrls.displayAddress("https://extensions.example.org/grimoire/INDEX.JSON"))
        assertEquals("https://extensions.example.org:8443/custom-android.json", SyncRepoUrls.displayAddress("https://extensions.example.org:8443/custom-android.json"))
    }

    @Test fun sourceKeyAndPackageNameVectorsMatchExactly() {
        val vectors = mapOf(
            "io.grimoire.extension.en.royalroad" to "1274264049194160859",
            "io.grimoire.extension.en.novelfull" to "8079458636447419378",
            "io.grimoire.extension.ar.novelsparadise" to "7723331976911613752",
            "io.grimoire.extension.en.allnovel" to "2423090620688256200",
            "com.alice.extension.en.fanfic" to "2313327859882417196",
        )
        for ((pkg, expectedId) in vectors) {
            assertTrue(pkg, SyncRepoUrls.isValidPackageName(pkg))
            assertEquals(pkg, expectedId, SyncRepoUrls.sourceIdForPackage(pkg))
        }
        val bad = listOf(
            "io.grimoire.extension.en._bad",
            "io.grimoire.extension.en.has-dash",
            "single",
            "1bad.pkg",
            "org." + "a".repeat(252), // 256 chars (> 255 limit)
            "a" + ".b".repeat(20_000), // deeply repeated segments must not stack overflow
            "",
        )
        for (pkg in bad) {
            assertFalse("Expected invalid package (len=${pkg.length})", SyncRepoUrls.isValidPackageName(pkg))
            assertNull("Expected null sourceId (len=${pkg.length})", SyncRepoUrls.sourceIdForPackage(pkg))
        }
        val maxLen255 = "org." + "a".repeat(251)
        assertEquals(255, maxLen255.length)
        assertTrue(SyncRepoUrls.isValidPackageName(maxLen255))
        assertNotNull(SyncRepoUrls.sourceIdForPackage(maxLen255))

        // safeHostForLog never leaks userinfo, paths, or tokens.
        assertEquals(
            "repo.example.org",
            SyncRepoUrls.safeHostForLog("https://user:supersecret@REPO.EXAMPLE.ORG:8443/token=xyz/index.json?k=1#f"),
        )
        assertEquals("<invalid-url>", SyncRepoUrls.safeHostForLog("not-a-url/secret-token"))
    }

    @Test fun desktopPublicKeyCanonicalVectorsMatchExactly() {
        val valid = listOf(
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=",
            "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA=",
        )
        for (key in valid) {
            assertTrue(key, SyncRepoUrls.isValidDesktopPublicKey(key))
            val raw = SyncRepoUrls.decodeDesktopPublicKey(key)!!
            assertEquals(32, raw.size)
            assertEquals(key, SyncRepoUrls.encodeDesktopPublicKey(raw))
        }
        assertArrayEquals(ByteArray(32) { 0 }, SyncRepoUrls.decodeDesktopPublicKey(valid[0]))

        val invalid = listOf(
            // Non-zero unused pad bits
            "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=",
            // Unpadded
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            // URL-safe base64
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA-=",
            // Wrong length
            "AAAA",
            "",
            null,
        )
        for (key in invalid) {
            assertFalse("Expected invalid key: $key", SyncRepoUrls.isValidDesktopPublicKey(key))
            assertNull("Expected null decode: $key", SyncRepoUrls.decodeDesktopPublicKey(key))
        }
    }
}
