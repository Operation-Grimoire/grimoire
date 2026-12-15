package io.grimoire.reading.sync

import org.junit.Assert.*
import org.junit.Test
import java.util.Random

class SyncIdsTest {
    /** The vectors the sync service checks its own derivation against. */
    @Test fun derivationMatchesTheSharedVectors() {
        val first = SyncIds.novelId(1, "/n/1")
        assertEquals("nvl_l222joi2i4iy4dfyty7sw773vr", first)
        assertEquals("nvl_ctdf6nkgdtay7yztl3xkkbhduz", SyncIds.novelId(6047713290093537437, "/fiction/21220/mother-of-learning"))
        val unicode = SyncIds.novelId(-42, "https://example.org/novel/日本語")
        assertEquals("nvl_m7s26fj55vmbya7wmjrilulvks", unicode)
        assertEquals("chp_fmw4mzajk55oc5fjcaa64h5fiy", SyncIds.chapterId(first, "/c/1"))
        assertEquals("chp_ly5dcdrkt3rqaryaa2cajx45uq", SyncIds.chapterId(unicode, "/chapter/第1章"))
    }

    @Test fun partsAreFramedSoTheyCannotRunTogether() {
        assertNotEquals(SyncIds.novelId(1, "2/n"), SyncIds.novelId(12, "/n"))
        assertNotEquals(SyncIds.chapterId("nvl_a", "b"), SyncIds.chapterId("nvl_", "ab"))
    }

    @Test fun randomIdsHaveTheServiceFormAndDiffer() {
        val random = Random(7)
        val category = SyncIds.newCategoryId(random)
        val device = SyncIds.newDeviceId(random)
        assertTrue(category, Regex("cat_[a-z2-7]{26}").matches(category))
        assertTrue(device, Regex("dev_[a-z2-7]{26}").matches(device))
        assertNotEquals(category.drop(4), device.drop(4))
    }

    @Test fun epubNovelUrlValidatesAndLowercasesSha256() {
        val upper = "A1B2C3D4E5F60718293A4B5C6D7E8F90A1B2C3D4E5F60718293A4B5C6D7E8F90"
        val lower = upper.lowercase()
        assertEquals("epub:sha256:$lower", SyncIds.epubNovelUrl(upper))
        assertEquals("epub:sha256:$lower", SyncIds.epubNovelUrl(lower))

        for (bad in listOf("", "abc", "g".repeat(64), "0".repeat(63), "0".repeat(65), " $lower", "$lower ")) {
            assertThrows(bad, IllegalArgumentException::class.java) { SyncIds.epubNovelUrl(bad) }
        }
    }

    @Test fun epubChapterHrefNormalizationMatchesRules() {
        // Basic OPF-relative resolution.
        assertEquals("OEBPS/Text/ch01.xhtml", SyncIds.normalizeEpubChapterHref("OEBPS/content.opf", "Text/ch01.xhtml"))
        // Parent traversal, spaces, and fragment.
        assertEquals("Text/ch%2001.xhtml#sec1", SyncIds.normalizeEpubChapterHref("OEBPS/content.opf", "../Text/ch 01.xhtml#sec1"))
        // Percent-encoded space and raw space normalize identically.
        assertEquals(
            SyncIds.normalizeEpubChapterHref("OEBPS/content.opf", "../Text/ch 01.xhtml#sec 1"),
            SyncIds.normalizeEpubChapterHref("OEBPS/content.opf", "../Text/ch%2001.xhtml#sec%201"),
        )
        // Backslashes, dot segments, and trailing empty fragment (#).
        assertEquals("OEBPS/Text/ch01.xhtml", SyncIds.normalizeEpubChapterHref("OEBPS\\content.opf", ".\\Text\\sub\\..\\ch01.xhtml#"))
        // Leading slash is container-root relative, matching equivalent OPF-relative path.
        assertEquals("OEBPS/Text/ch01.xhtml", SyncIds.normalizeEpubChapterHref("OEBPS/content.opf", "/OEBPS/Text/ch01.xhtml"))
        assertEquals("Text/ch01.xhtml", SyncIds.normalizeEpubChapterHref("content.opf", "/Text/./ch01.xhtml"))
        // Excessive .. is clamped at container root.
        assertEquals("outside.xhtml", SyncIds.normalizeEpubChapterHref("OEBPS/content.opf", "../../../outside.xhtml"))
        // Unicode raw vs lowercase/uppercase percent-encoding normalize identically.
        val expectedUnicode = "OEBPS/Text/%E7%AC%AC1%E7%AB%A0.xhtml#%E7%AF%80%201"
        assertEquals(expectedUnicode, SyncIds.normalizeEpubChapterHref("OEBPS/content.opf", "Text/第1章.xhtml#節 1"))
        assertEquals(expectedUnicode, SyncIds.normalizeEpubChapterHref("OEBPS/content.opf", "Text/%e7%ac%ac1%e7%ab%a0.xhtml#%e7%af%80%201"))
        // Literal + and %2b normalize identically (never treated as space); malformed % is escaped as %25.
        assertEquals("OEBPS/Text/a%2Bb%2Bc.xhtml", SyncIds.normalizeEpubChapterHref("OEBPS/content.opf", "Text/a+b%2bc.xhtml"))
        assertEquals("OEBPS/Text/100%25real.xhtml", SyncIds.normalizeEpubChapterHref("OEBPS/content.opf", "Text/100%real.xhtml"))
        // Encoded slash %2f inside a segment stays encoded as %2F and does not split path segments.
        assertEquals("OEBPS/Text/a%2Fb.xhtml", SyncIds.normalizeEpubChapterHref("OEBPS/content.opf", "Text/a%2fb.xhtml"))
        // Empty opfPath or root-level content.opf.
        assertEquals("ch01.xhtml", SyncIds.normalizeEpubChapterHref("", "ch01.xhtml"))
        assertEquals("ch01.xhtml", SyncIds.normalizeEpubChapterHref("content.opf", "ch01.xhtml"))

        // Empty resolved path is rejected.
        for (badHref in listOf("", "   ", "#", "#frag", "/", "..", "/..")) {
            assertThrows(badHref, IllegalArgumentException::class.java) {
                SyncIds.normalizeEpubChapterHref("OEBPS/content.opf", badHref)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SyncIds.normalizeEpubChapterHref("content.opf", ".")
        }
    }

    @Test fun epubIdsDelegateToSharedDerivationAndMatchVectors() {
        val sha = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        val novelUrl = SyncIds.epubNovelUrl(sha)
        assertEquals("epub:sha256:$sha", novelUrl)

        val localSourceId = -1L
        val novelId = SyncIds.epubNovelId(localSourceId, sha)
        assertEquals("nvl_gzyozwdbposdtd37cx6mhn3hth", novelId)
        assertEquals(SyncIds.novelId(localSourceId, novelUrl), novelId)

        val chUrl0 = SyncIds.epubChapterUrl(novelUrl, "OEBPS/content.opf", "Text/ch01.xhtml")
        assertEquals("$novelUrl/OEBPS/Text/ch01.xhtml", chUrl0)
        assertEquals(
            "chp_ibtsis5awhpasygpy46soypboz",
            SyncIds.epubChapterId(novelId, novelUrl, "OEBPS/content.opf", "Text/ch01.xhtml"),
        )

        val chUrl1 = SyncIds.epubChapterUrl(novelUrl, "OEBPS/content.opf", "../Text/ch 01.xhtml#sec1")
        assertEquals("$novelUrl/Text/ch%2001.xhtml#sec1", chUrl1)
        val chId1 = SyncIds.epubChapterId(novelId, novelUrl, "OEBPS/content.opf", "../Text/ch 01.xhtml#sec1")
        assertEquals("chp_s7irgbatuitvr4udlq2y4jqsxz", chId1)
        assertEquals(SyncIds.chapterId(novelId, chUrl1), chId1)
        // Equivalent unnormalized href produces identical chapter ID.
        assertEquals(
            chId1,
            SyncIds.epubChapterId(novelId, novelUrl, "OEBPS\\content.opf", "..\\Text\\ch%2001.xhtml#sec1"),
        )

        val chUrl2 = SyncIds.epubChapterUrl(novelUrl, "OEBPS/content.opf", "Text/第1章.xhtml#")
        assertEquals("$novelUrl/OEBPS/Text/%E7%AC%AC1%E7%AB%A0.xhtml", chUrl2)
        val chId2 = SyncIds.epubChapterId(novelId, novelUrl, "OEBPS/content.opf", "Text/第1章.xhtml#")
        assertEquals("chp_njzj22g26gubqpcbanf6yxc3fr", chId2)
        assertEquals(SyncIds.chapterId(novelId, chUrl2), chId2)
        assertEquals(
            chId2,
            SyncIds.epubChapterId(novelId, novelUrl, "/OEBPS/content.opf", "/OEBPS/Text/%e7%ac%ac1%e7%ab%a0.xhtml"),
        )

        val chId3 = SyncIds.epubChapterId(novelId, novelUrl, "OEBPS/content.opf", "Text/第1章.xhtml#節 1")
        assertEquals("chp_xu3xie7ip5thz4hpljmwcbbver", chId3)
        assertEquals(
            chId3,
            SyncIds.epubChapterId(novelId, novelUrl, "OEBPS/content.opf", "Text/%e7%ac%ac1%e7%ab%a0.xhtml#%e7%af%80%201"),
        )

        // Invalid epubNovelUrl is rejected.
        assertThrows(IllegalArgumentException::class.java) {
            SyncIds.epubChapterUrl("https://example.org/book.epub", "OEBPS/content.opf", "ch01.xhtml")
        }
    }
}
