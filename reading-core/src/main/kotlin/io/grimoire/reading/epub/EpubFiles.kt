package io.grimoire.reading.epub

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/** The files of an EPUB, by their names in the archive. */
interface EpubFiles {
    /** The name of the file at [path]: that very name, else the first that differs only in case. Never a directory. */
    fun find(path: String): String?

    /** The bytes of a file [find] named. */
    fun read(name: String): ByteArray
}

/** The file is no EPUB this app can read. */
open class UnreadableEpubException(message: String) : IllegalArgumentException(message)

/** [what] is more than [EpubLimits] when it is unpacked. */
class TooLargeEpubException(what: String) : UnreadableEpubException("Too large when unpacked: $what")

/** How many bytes are unpacked at most: of a document, of a picture, and of all that is read of a book. */
data class EpubLimits(
    val document: Long = 16L * 1024 * 1024,
    val image: Long = 64L * 1024 * 1024,
    val book: Long = 1024L * 1024 * 1024,
)

/** An EPUB [file] on the disk. What it says of its sizes need not be true, so the bytes are counted as they come. */
class EpubArchive(file: File, private val limits: EpubLimits = EpubLimits()) : EpubFiles, Closeable {
    private val zip = ZipFile(file)
    private var unpacked = 0L
    private val ignoringCase: Map<String, ZipEntry> by lazy {
        HashMap<String, ZipEntry>().also { map ->
            zip.entries().asSequence().filterNot { it.isDirectory }.forEach { map.putIfAbsent(it.name.lowercase(Locale.ROOT), it) }
        }
    }

    override fun find(path: String): String? = when {
        path.isEmpty() -> null
        else -> (zip.getEntry(path)?.takeUnless { it.isDirectory } ?: ignoringCase[path.lowercase(Locale.ROOT)])?.name
    }

    override fun read(name: String): ByteArray = read(name, limits.document)

    /** The bytes of the picture [name], which may be larger than a document. */
    fun readImage(name: String): ByteArray = read(name, limits.image)

    private fun read(name: String, limit: Long): ByteArray {
        val out = ByteArrayOutputStream()
        count(unpack(name, limit) { buffer, length -> out.write(buffer, 0, length) })
        return out.toByteArray()
    }

    /** Whether [path] is a directory of the archive. */
    internal fun isDirectory(path: String): Boolean = path.isNotEmpty() && zip.getEntry(path)?.isDirectory == true

    /** The size the archive gives for [name], or -1. */
    internal fun statedSize(name: String): Long = zip.getEntry(name).size

    /** The size of the picture [name], unpacked and thrown away. */
    internal fun imageSize(name: String): Long = unpack(name, limits.image) { _, _ -> }

    internal fun count(bytes: Long) {
        unpacked += bytes
        if (unpacked > limits.book) throw TooLargeEpubException("the book")
    }

    private inline fun unpack(name: String, limit: Long, take: (ByteArray, Int) -> Unit): Long {
        var size = 0L
        zip.getInputStream(zip.getEntry(name)).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val length = input.read(buffer)
                if (length < 0) break
                size += length
                if (size > limit) throw TooLargeEpubException(name)
                take(buffer, length)
            }
        }
        return size
    }

    override fun close() = zip.close()
}
