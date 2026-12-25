package io.grimoire.app.data.epub

import io.grimoire.app.data.book.BookImportFailure
import io.grimoire.app.data.book.BookSource
import io.grimoire.app.data.book.UnreadableBookException
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * How many bytes of a book are unpacked at most. A small file can hold entries that unpack to more than
 * any phone has. The text of a long novel in a single document is a few megabytes, and a page scanned for
 * print some tens. [book] counts everything, an illustration each time a chapter shows it.
 */
internal data class EpubLimits(
    val document: Long = 16L * 1024 * 1024,
    val image: Long = 64L * 1024 * 1024,
    val book: Long = 1024L * 1024 * 1024,
)

/** The entries of an EPUB, by the addresses its documents use. */
internal class EpubZip(private val zip: ZipFile, private val limits: EpubLimits) {
    private var unpacked = 0L
    private val ignoringCase: Map<String, ZipEntry> by lazy {
        HashMap<String, ZipEntry>().also { map -> zip.entries().asSequence().forEach { map.putIfAbsent(it.name.lowercase(), it) } }
    }

    private fun entry(name: String): ZipEntry? = zip.getEntry(name) ?: ignoringCase[name.lowercase()]

    fun readText(name: String): String? = readBytes(name)?.toString(Charsets.UTF_8)?.removePrefix("\uFEFF")

    fun readBytes(name: String): ByteArray? {
        val bytes = zip.read(entry(name) ?: return null, limits.document)
        count(bytes.size.toLong())
        return bytes
    }

    /** The name of the entry with the image at [name]. Null when there is none, or it is no image a page could show. */
    fun image(name: String): String? {
        val entry = entry(name)?.takeIf { it.size <= limits.image } ?: return null
        count(entry.size.coerceAtLeast(0))
        return entry.name
    }

    fun readImage(name: String): ByteArray = zip.read(zip.getEntry(name), limits.image)

    private fun count(bytes: Long) {
        unpacked += bytes
        if (unpacked > limits.book) tooLarge("the book")
    }

    /**
     * The entry that [href], as written in a document of [baseDir], names. One that begins with a slash
     * is counted from the root of the archive; some books mean the directory all the same.
     */
    fun path(baseDir: String, href: String): String {
        val raw = EpubParser.percentDecode(href.substringBefore('#').substringBefore('?').trim()).replace('\\', '/')
        if (raw.isEmpty()) return raw
        val fromHere = normalized(if (baseDir.isEmpty()) raw else "$baseDir/$raw")
        if (!raw.startsWith("/")) return fromHere
        return normalized(raw).takeIf { entry(it) != null || entry(fromHere) == null } ?: fromHere
    }

    /** [path] without its `..` and empty segments. */
    private fun normalized(path: String): String {
        val stack = ArrayDeque<String>()
        for (part in path.split('/')) {
            when (part) {
                "", "." -> {}
                ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(part)
            }
        }
        return stack.joinToString("/")
    }

    companion object {
        /**
         * An image that [EpubZip.image] named, from the book in [source]. All that are read of a book
         * count together, by what they really hold.
         */
        fun image(source: BookSource, name: String, limits: EpubLimits): ByteArray {
            val bytes = ZipFile(source.file).use { it.read(it.getEntry(name), limits.image) }
            if (source.read.addAndGet(bytes.size.toLong()) > limits.book) tooLarge("the book")
            return bytes
        }

        /** What the entry says of its size need not be true, so the bytes are counted as they come. */
        private fun ZipFile.read(entry: ZipEntry, limit: Long): ByteArray = getInputStream(entry).use { input ->
            val out = ByteArrayOutputStream(entry.size.coerceIn(0, minOf(limit, 1L shl 20)).toInt())
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (out.size() + read > limit) tooLarge(entry.name)
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        }

        private fun tooLarge(what: String): Nothing =
            throw UnreadableBookException(BookImportFailure.ADD_FAILED, "Too large when unpacked: $what")
    }
}
