package io.grimoire.app.data.book

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.reading.sync.LocalBookFormat
import io.grimoire.reading.sync.LocalBookKey
import io.grimoire.reading.sync.LocalBooks
import kotlinx.coroutines.sync.Mutex
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** A book file copied into the app, with the SHA-256 of its bytes, that no book owns yet. */
class StagedFile internal constructor(
    internal val file: File,
    val sha256: String,
    val format: LocalBookFormat = LocalBookFormat.EPUB,
) {
    /** The canonical URL of the book this file is: `<format>:sha256:<hex>`. */
    val novelUrl: String get() = LocalBooks.novelUrl(format.wire, sha256)
}

/**
 * The original files of imported books, as `books/<sha256>.epub` or `books/<sha256>.txt`
 * in the app's own storage. The book is keyed by the same hash, so its URL finds the
 * file. Uploading a book to the Book Locker, downloading it on another device and parsing
 * it again all need the bytes that were imported, unchanged.
 */
@Singleton
class BookFileStore internal constructor(private val root: File) {
    @Inject constructor(@ApplicationContext context: Context) : this(File(context.filesDir, "books"))

    /** A file and its chapters change together, including while reimporting a removed book. */
    internal val changes = Mutex()

    /** Staged files live next to the kept ones, so that keeping one is a rename. */
    private val staging: File by lazy {
        // What an earlier run of the app left has no one to keep or discard it.
        File(root, "staging").also { it.deleteRecursively() }
    }

    /** Copies [input] and hashes what was copied. */
    fun stage(input: InputStream, format: LocalBookFormat = LocalBookFormat.EPUB): StagedFile {
        val file = File(staging.apply { mkdirs() }, "${UUID.randomUUID()}.${format.wire}")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            file.outputStream().use { output ->
                DigestInputStream(input, digest).copyTo(output)
                output.fd.sync()
            }
            return StagedFile(file, digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }, format)
        } catch (failure: Throwable) {
            file.delete()
            throw failure
        }
    }

    /** Keeps [staged] as the original of its book. True when it was not here before. */
    fun keep(staged: StagedFile): Boolean {
        val kept = file(LocalBookKey(staged.format, staged.sha256))
        val new = !kept.isFile
        // The same bytes as the file already there. Taking its place repairs one that was damaged.
        if (!staged.file.renameTo(kept)) throw IOException("The book file could not be kept")
        return new
    }

    fun discard(staged: StagedFile) {
        staged.file.delete()
    }

    /** The original of the book with this URL. Null for a book that has none here. */
    fun original(novelUrl: String): File? = LocalBooks.parse(novelUrl)?.let(::file)?.takeIf { it.isFile }

    /**
     * Where the original of the book with this URL is kept, whether it is here or not: a
     * download from the Book Locker goes there. Null for a URL that names no file.
     */
    fun place(novelUrl: String): File? = LocalBooks.parse(novelUrl)?.let(::file)?.also { root.mkdirs() }

    /** Whether the chapters of the book with this URL hold the text its original gives by the present rule. */
    internal fun hasCurrentText(novelUrl: String): Boolean =
        runCatching { textMark(novelUrl)?.readText() }.getOrNull() == TEXT_RULE

    internal fun markCurrentText(novelUrl: String) = mark(novelUrl, TEXT_RULE)

    /** How often the text of the book was started on and not finished, by the present rule. */
    internal fun textAttempts(novelUrl: String): Int =
        runCatching { textMark(novelUrl)?.readText() }.getOrNull()?.takeIf { it.startsWith(ATTEMPT) }?.removePrefix(ATTEMPT)?.toIntOrNull() ?: 0

    internal fun markTextAttempts(novelUrl: String, count: Int) = mark(novelUrl, "$ATTEMPT$count")

    private fun mark(novelUrl: String, text: String) {
        textMark(novelUrl)?.apply { parentFile?.mkdirs() }?.writeText(text)
    }

    private fun textMark(novelUrl: String): File? = LocalBooks.parse(novelUrl)?.let { File(File(root, "text"), it.sha256) }

    /** Bytes of every original kept here. */
    fun usage(): Long = root.listFiles { file -> file.isFile }.orEmpty().sumOf { it.length() }

    internal fun delete(staged: StagedFile) {
        file(LocalBookKey(staged.format, staged.sha256)).delete()
    }

    private fun file(key: LocalBookKey) = File(root, "${key.sha256}.${key.format.wire}")

    private companion object {
        /** The number of the rule in docs/epub-text.md. With another one, every kept EPUB is read again. */
        const val TEXT_RULE = "2"
        private const val ATTEMPT = "$TEXT_RULE, attempt "
    }
}
