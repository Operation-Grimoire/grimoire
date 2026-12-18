package io.grimoire.app.data.book

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream

class BookFileStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val root by lazy { File(temporary.root, "books") }
    private val files by lazy { BookFileStore(root) }
    private val bytes = "abc".toByteArray()
    private val url = "epub:sha256:$ABC"

    private fun everything() = root.walk().filter { it.isFile }.map { it.name }.toList()

    @Test fun aKeptFileIsFoundByTheUrlOfItsBook() {
        val staged = files.stage(bytes.inputStream())
        assertEquals(ABC, staged.sha256)
        assertEquals(null, files.original(url))

        assertTrue(files.keep(staged))
        assertArrayEquals(bytes, files.original(url)?.readBytes())
        assertEquals(listOf("$ABC.epub"), everything())
        files.stage("not kept yet".toByteArray().inputStream())
        assertEquals(3L, files.usage())
        for (other in listOf("epub:0f0e", "txt:sha256:$ABC", "pdf:sha256:$ABC", "epub:sha256:../$ABC", "$url/a.xhtml")) assertEquals(null, files.original(other))
    }

    @Test fun aTxtFileIsKeptByItsHashAndFoundByItsKeyedUrl() {
        val staged = files.stage(bytes.inputStream(), io.grimoire.reading.sync.LocalBookFormat.TXT)
        assertEquals("txt:sha256:$ABC", staged.novelUrl)
        assertTrue(files.keep(staged))
        assertArrayEquals(bytes, files.original("txt:sha256:$ABC")?.readBytes())
        // Each format is its own file: the EPUB of the same hash is not this one.
        assertEquals(null, files.original(url))
        assertEquals(listOf("$ABC.txt"), everything())
        // Where a download of a book goes, whether it is here or not.
        assertEquals(java.io.File(root, "$ABC.epub"), files.place(url))
        assertEquals(java.io.File(root, "$ABC.txt"), files.place("txt:sha256:$ABC"))
        assertEquals(null, files.place("txt:legacy"))
    }

    @Test fun theSameFileIsKeptOnceAndRepairsADamagedOne() {
        files.keep(files.stage(bytes.inputStream()))
        files.original(url)!!.writeText("damaged")
        assertFalse(files.keep(files.stage(bytes.inputStream())))
        assertArrayEquals(bytes, files.original(url)?.readBytes())
        assertEquals(1, everything().size)
    }

    @Test fun aDiscardedFileAndOneThatDidNotArriveLeaveNothing() {
        files.discard(files.stage(bytes.inputStream()))
        assertEquals(emptyList<String>(), everything())
        try {
            files.stage(object : InputStream() {
                override fun read(): Int = throw IOException("gone")
            })
            fail("Staged")
        } catch (_: IOException) {
        }
        assertEquals(emptyList<String>(), everything())
    }

    @Test fun whatAnEarlierRunLeftIsClearedAndWhatItKeptStays() {
        files.keep(files.stage(bytes.inputStream()))
        files.stage("left".toByteArray().inputStream())
        val next = BookFileStore(root)
        next.discard(next.stage(bytes.inputStream()))
        assertEquals(listOf("$ABC.epub"), everything())
    }

    private companion object {
        const val ABC = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    }
}
