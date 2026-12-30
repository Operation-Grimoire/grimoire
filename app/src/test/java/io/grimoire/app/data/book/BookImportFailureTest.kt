package io.grimoire.app.data.book

import io.grimoire.app.data.epub.EpubParser
import io.grimoire.app.data.txt.TxtParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FileNotFoundException
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipOutputStream

class BookImportFailureTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun failure(block: () -> Unit) =
        bookImportFailure(assertThrows(Exception::class.java) { block() }, BookImportFailure.ADD_FAILED)

    private fun epub(vararg entries: Pair<String, String>) = temporary.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (path, text) -> zip.putNextEntry(ZipEntry(path)); zip.write(text.toByteArray()); zip.closeEntry() }
        }
    }

    @Test fun `each way a file is unreadable has its own sentence`() {
        val text = temporary.newFile().apply { writeText("not a zip archive") }
        assertEquals(BookImportFailure.INVALID_EPUB, failure { EpubParser.parse(text, null) })
        assertEquals(BookImportFailure.INVALID_EPUB, failure { EpubParser.parse(epub("a.txt" to "a"), null) })
        val container = "META-INF/container.xml" to "<container><rootfiles><rootfile full-path=\"book.opf\"/></rootfiles></container>"
        assertEquals(BookImportFailure.INVALID_EPUB, failure { EpubParser.parse(epub(container), null) })
        assertEquals(BookImportFailure.NO_TEXT, failure { EpubParser.parse(epub(container, "book.opf" to "<package/>"), null) })

        assertEquals(BookImportFailure.NO_TEXT, failure { TxtParser.parse(temporary.newFile(), null) })
        val utf32 = temporary.newFile().apply { writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0, 0, 65, 0, 0, 0)) }
        assertEquals(BookImportFailure.CANT_OPEN, failure { TxtParser.parse(utf32, null) })
        assertEquals(BookImportFailure.UNSUPPORTED_FILE, failure { detectBookFormat("image/png", "cover.png") })
    }

    @Test fun aRepairHandlesParserErrorsButPassesCancellationThrough() {
        assertEquals(BookImportFailure.RESTORE_FAILED, repairing { throw OutOfMemoryError("large book") })
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            repairing { throw kotlinx.coroutines.CancellationException() }
        }
    }

    @Test fun restoringABookDistinguishesDeviceSpaceFromDamageAndOtherFailures() {
        assertEquals(BookImportFailure.NO_SPACE, repairFailure(java.io.IOException("write failed: ENOSPC")))
        assertEquals(BookImportFailure.INVALID_EPUB, repairFailure(ZipException()))
        assertEquals(BookImportFailure.RESTORE_FAILED, repairFailure(java.io.IOException()))
    }

    @Test fun `an unexpected failure means what the step it came from means`() {
        assertEquals(BookImportFailure.CANT_OPEN, bookImportFailure(FileNotFoundException(), BookImportFailure.CANT_OPEN))
        assertEquals(BookImportFailure.ADD_FAILED, bookImportFailure(IllegalStateException(), BookImportFailure.ADD_FAILED))
        assertEquals(BookImportFailure.INVALID_EPUB, bookImportFailure(ZipException(), BookImportFailure.ADD_FAILED))
        val known = BookImportException(BookImportFailure.NO_TEXT, "text", ZipException())
        assertEquals(BookImportFailure.NO_TEXT, bookImportFailure(known, BookImportFailure.ADD_FAILED))
    }

    @Test fun aFullDeviceWhileRestoringAnIllustrationStillCallsForSpace() {
        val directory = temporary.newFolder()
        val failure = runCatching {
            // ChapterImageStore.saveLocalImages uses these two helpers.
            io.grimoire.app.data.download.updateImageFiles(directory, setOf(0), required = true) { _, destination ->
                io.grimoire.app.data.download.writeImageAtomically(destination) {
                    throw java.io.IOException("write failed: ENOSPC (No space left on device)")
                }
            }
            // BookChapterWriter.store checks the resulting file before committing.
            if (!directory.resolve("0").isFile) throw java.io.IOException("The illustrations of a chapter could not be stored")
        }.exceptionOrNull()
        assertEquals(BookImportFailure.NO_SPACE, repairFailure(requireNotNull(failure)))
    }
}
