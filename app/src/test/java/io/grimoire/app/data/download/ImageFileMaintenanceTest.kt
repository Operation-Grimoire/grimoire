package io.grimoire.app.data.download

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImageFileMaintenanceTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun upgradeKeepsCurrentAndUnversionedChapters() {
        val folder = folder.newFolder("illustrations")
        val current = File(folder, "revision-" + "new".sha256()).apply { mkdirs() }
        val old = File(folder, "revision-" + "old".sha256()).apply { mkdirs() }
        val legacy = File(folder, "7").apply { writeText("legacy") }
        pruneWebImages(folder, null)
        assertTrue(legacy.exists())
        assertTrue(old.exists())
        pruneWebImages(folder, "new")
        assertFalse(old.exists())
        assertTrue(current.exists())
    }

    @Test
    fun aNewRevisionReplacesThePreviousIllustrations() {
        val chapter = folder.newFolder("chapter")
        val old = File(chapter, "revision-" + "old".sha256()).apply { mkdirs() }
        File(old, "0").writeText("first")
        val current = File(chapter, "revision-" + "current".sha256())
        updateImageFiles(current, setOf(0)) { _, file -> file.writeText("second") }
        val unknown = File(chapter, "revision-other").apply { mkdirs() }
        val legacy = File(chapter, "1").apply { writeText("legacy") }
        pruneWebImages(chapter, "current", expected = "old")
        assertTrue(old.exists())
        assertTrue(current.exists())
        pruneWebImages(chapter, "current", expected = "current")
        assertTrue(unknown.exists())
        assertFalse(legacy.exists())
        assertEquals("second", File(current, "0").readText())
        assertFalse(old.exists())
    }

    @Test
    fun failedRefetchRetainsPreviousImageAndDefersPruning() {
        val directory = folder.newFolder("chapter")
        File(directory, "0").writeText("old zero")
        File(directory, "1").writeText("old one")
        File(directory, "9").writeText("old extra")
        updateImageFiles(directory, setOf(0, 1)) { index, target ->
            writeImageAtomically(target) { output ->
                output.write("new $index".toByteArray())
                if (index == 1) throw IOException("refetch interrupted")
            }
        }
        assertEquals("new 0", File(directory, "0").readText())
        assertEquals("old one", File(directory, "1").readText())
        assertEquals("old extra", File(directory, "9").readText())
        assertEquals(setOf("0", "1", "9"), directory.listFiles()!!.map { it.name }.toSet())
    }

    @Test
    fun successfulPassPrunesOnlyObsoleteIndices() {
        val directory = folder.newFolder("chapter")
        File(directory, "9").writeText("old extra")
        updateImageFiles(directory, setOf(0, 1)) { index, target ->
            writeImageAtomically(target) { it.write("new $index".toByteArray()) }
        }
        assertEquals("new 0", File(directory, "0").readText())
        assertEquals("new 1", File(directory, "1").readText())
        assertFalse(File(directory, "9").exists())
    }

    @Test
    fun imagesGoWithAChapterThatMoved() {
        val from = File(folder.root, "old")
        val to = File(folder.root, "new")
        moveImageFiles(from, to)
        assertFalse(to.exists())

        File(from, "revision-1").mkdirs()
        File(from, "revision-1/0").writeText("picture")
        moveImageFiles(from, to)
        assertEquals("picture", File(to, "revision-1/0").readText())
        assertFalse(from.exists())

        // Something is there already: it stays, and what it lacks is added.
        File(from, "revision-1").mkdirs()
        File(from, "revision-1/0").writeText("other")
        File(from, "revision-2").mkdirs()
        File(from, "revision-2/0").writeText("second")
        moveImageFiles(from, to)
        assertEquals("picture", File(to, "revision-1/0").readText())
        assertEquals("second", File(to, "revision-2/0").readText())
        assertFalse(from.exists())
        File(from, "revision-1").mkdirs()
        File(from, "revision-1/1").writeText("next")
        assertTrue(moveImageFiles(from, to))
        assertEquals("picture", File(to, "revision-1/0").readText())
        assertEquals("next", File(to, "revision-1/1").readText())
        assertFalse(from.exists())
    }

    @Test
    fun imagesThatCannotMoveStay() {
        val from = folder.newFolder("old")
        File(from, "0").writeText("picture")
        // Its parent is a file, so nothing can be put there.
        File(folder.root, "full").writeText("")
        assertFalse(moveImageFiles(from, File(folder.root, "full/new")))
        assertEquals("picture", File(from, "0").readText())
    }

    @Test
    fun newStoreCleansOrphanPartsAcrossChapters() {
        val chapter = folder.newFolder("novel", "chapter")
        val staging = folder.newFolder("staging-incomplete")
        File(staging, "1").writeText("unfinished")
        val orphan = File(chapter, "image-orphan.part").apply { writeText("partial") }
        val completed = File(chapter, "7").apply { writeText("complete") }
        val maintenance = ImageFileMaintenance(folder.root)
        maintenance.prepare()
        assertFalse(orphan.exists())
        assertFalse(staging.exists())
        assertEquals("complete", completed.readText())
        assertEquals(ImageStoreUsage(8, 1), maintenance.usage())
    }

    @Test
    fun usageExcludesActivePartsWithoutDeletingThem() {
        val chapter = folder.newFolder("chapter")
        val maintenance = ImageFileMaintenance(folder.root)
        maintenance.prepare()
        File(chapter, "7").writeText("complete")
        val active = File(chapter, "image-active.part").apply { writeText("partial") }
        assertEquals(ImageStoreUsage(8, 1), maintenance.usage())
        assertTrue(active.exists())
        ImageFileMaintenance(folder.root).prepare()
        assertFalse(active.exists())
        assertEquals("complete", File(chapter, "7").readText())
    }

    @Test
    fun cancellationPreservesOldFilesAndStopsFurtherFetches() {
        val directory = folder.newFolder("chapter")
        File(directory, "0").writeText("old zero")
        File(directory, "9").writeText("old extra")
        var calls = 0
        try {
            updateImageFiles(directory, setOf(0, 1)) { _, target ->
                calls++
                writeImageAtomically(target) {
                    it.write("partial".toByteArray())
                    throw CancellationException("stopped")
                }
            }
            fail("expected cancellation")
        } catch (_: CancellationException) {
            assertEquals(1, calls)
        }
        assertEquals("old zero", File(directory, "0").readText())
        assertEquals("old extra", File(directory, "9").readText())
        assertEquals(setOf("0", "9"), directory.listFiles()!!.map { it.name }.toSet())
    }
}
