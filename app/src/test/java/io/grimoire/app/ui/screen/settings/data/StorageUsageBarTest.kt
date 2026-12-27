package io.grimoire.app.ui.screen.settings.data

import io.grimoire.app.data.storage.StorageBreakdown
import io.grimoire.app.data.storage.StorageFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageUsageBarTest {
    private fun files(database: Long) = StorageFiles(
        chapterImageBytes = 10,
        bookFileBytes = 20,
        coverCacheBytes = 30,
        databaseBytes = database,
        installerBytes = 40,
        privateExtensionsBytes = 50,
    )

    private fun breakdown(text: Long, database: Long) = StorageBreakdown(
        files = files(database),
        libraryNovels = 0,
        libraryChapters = 0,
        browseNovels = 0,
        downloadedTextCount = 0,
        downloadedTextLength = text,
        downloadedImageCount = 0,
        installerCount = 0,
        deviceFreeBytes = 0,
        deviceTotalBytes = 0,
    )

    @Test fun theRemovedBooksLineIsNotAlsoCountedUnderInUse() {
        val removed = io.grimoire.app.data.storage.RemovedFiles(originals = 10, covers = 2, images = 3, text = 4)
        val storage = breakdown(100, 1000).copy(removed = removed)
        assertEquals(19, removed.bytes)
        assertEquals(8, storage.keptBookBytes)
        assertEquals(7, storage.keptImageBytes)
        assertEquals(96, storage.keptTextBytes)
        assertEquals(130, removed.bytes + storage.keptBookBytes + storage.keptImageBytes + storage.keptTextBytes)
    }

    @Test fun downloadedTextIsNotCountedAgainAsLibraryData() {
        val storage = breakdown(text = 300, database = 1000)
        assertEquals(310, storage.bytesOf(StoragePart.Downloads))
        assertEquals(700, storage.bytesOf(StoragePart.LibraryData))
    }

    /** Settings home knows only the files; the Storage page also knows how long the saved text is. */
    @Test fun thePartsOnTheStoragePageAddUpToTheTotalInSettings() {
        assertEquals(1150, files(database = 1000).usedBytes)
        for (text in listOf(0L, 300L, 1000L, 5000L)) {
            val storage = breakdown(text, database = 1000)
            assertEquals("text of $text", files(database = 1000).usedBytes, StoragePart.entries.sumOf { storage.bytesOf(it) })
        }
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
