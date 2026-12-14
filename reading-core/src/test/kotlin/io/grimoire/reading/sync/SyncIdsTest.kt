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
}
