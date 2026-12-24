package io.grimoire.app.ui.screen.settings.data

import io.grimoire.app.data.storage.StorageBreakdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageUsageBarTest {
    private fun breakdown(text: Long = 0, database: Long = 0) = StorageBreakdown(
        libraryNovels = 0,
        libraryChapters = 0,
        browseNovels = 0,
        downloadedTextCount = 0,
        downloadedTextBytes = text,
        downloadedImageCount = 0,
        downloadedImageBytes = 10,
        bookFileBytes = 20,
        coverCacheBytes = 30,
        databaseBytes = database,
        installerCount = 0,
        installerBytes = 40,
        privateExtensionsBytes = 50,
        deviceFreeBytes = 0,
        deviceTotalBytes = 0,
    )

    @Test fun downloadedTextIsNotCountedAgainAsLibraryData() {
        val storage = breakdown(text = 300, database = 1000)
        assertEquals(310, storage.bytesOf(StoragePart.Downloads))
        assertEquals(700, storage.bytesOf(StoragePart.LibraryData))
        assertEquals(1000L + 10 + 20 + 30 + 40 + 50, storage.usedBytes)
    }

    @Test fun libraryDataIsNeverNegative() {
        assertEquals(0, breakdown(text = 300, database = 100).bytesOf(StoragePart.LibraryData))
    }

    @Test fun theBarFillsItsWidthInProportion() {
        assertEquals(listOf(75f, 0f, 25f), storageBarWidths(listOf(3, 0, 1), width = 102f, gap = 2f, minimum = 4f))
        assertEquals(listOf(100f), storageBarWidths(listOf(7), width = 100f, gap = 2f, minimum = 4f))
    }

    @Test fun aTinyPartStaysVisible() {
        val widths = storageBarWidths(listOf(1_000_000, 1, 2_000_000), width = 304f, gap = 2f, minimum = 4f)
        assertEquals(4f, widths[1], 0f)
        assertEquals(300f, widths.sum(), 0.01f)
        assertEquals(widths[0] * 2, widths[2], 0.01f)
    }

    @Test fun nothingStoredAndNoRoomAreHandled() {
        assertEquals(listOf(0f, 0f), storageBarWidths(listOf(0, 0), width = 100f, gap = 2f, minimum = 4f))
        assertTrue(storageBarWidths(listOf(1, 1, 1), width = 0f, gap = 2f, minimum = 4f).all { it == 0f })
    }
}
