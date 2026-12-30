package io.grimoire.app.ui.screen.reader

import io.grimoire.app.data.local.entity.ChapterEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReaderTargetTest {
    private val dawn = ChapterEntity(id = 12, novelId = 1, url = "#", name = "Dawn")
    private val noon = dawn.copy(id = 13, name = "Noon")
    private val dusk = dawn.copy(id = 14, name = "Dusk")
    private val ordinary = dawn.copy(id = 15, url = "/15")

    @Test fun allOwnersCountEvenWhenOnlyOneHasText() {
        val rows = listOf(dawn.copy(locked = true), ordinary, noon.copy(downloadStatus = 7), dusk)
        assertEquals(ReaderTarget(2, true), readerTarget(rows, "#", noon.id))
        assertEquals(ReaderTarget(1, false), readerTarget(rows, ordinary.url, ordinary.id))
        assertEquals(ReaderTarget(1, false), readerTarget(rows, ordinary.url, null))
    }

    @Test fun evenTheFirstSiblingNeedsAnExactReadOnlyOpening() {
        val rows = listOf(dawn, noon)
        assertEquals(ReaderTarget(0, true), readerTarget(rows, "#", dawn.id))
        assertNull(readerTarget(rows, "#", null))
        assertNull(readerTarget(rows, "#", 0L))
    }

    @Test fun aStaleRowNeverFallsBackToTheRemainingOwner() {
        val rows = listOf(dawn, ordinary)
        assertNull(readerTarget(rows, "#", noon.id))
        assertNull(readerTarget(rows, "#", ordinary.id))
        assertNull(readerTarget(rows, ordinary.url, dawn.id))
    }

    @Test fun anOrdinaryLockedDownloadKeepsTheUsualReader() {
        val locked = ordinary.copy(locked = true)
        assertEquals(ReaderTarget(1, false), readerTarget(listOf(dawn, locked), locked.url, locked.id))
    }

    @Test fun aLockedRowCannotBeOpenedThroughItsSibling() {
        assertNull(readerTarget(listOf(dawn, noon.copy(locked = true)), "#", noon.id))
    }
}
