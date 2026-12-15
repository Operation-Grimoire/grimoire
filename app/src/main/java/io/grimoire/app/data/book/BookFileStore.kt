package io.grimoire.app.data.book

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** A book file copied into the app, with the SHA-256 of its bytes, that no book owns yet. */
class StagedFile internal constructor(internal val file: File, val sha256: String)

/**
 * The original files of imported EPUBs, as `books/<sha256>.epub` in the app's own
 * storage. The book is keyed by the same hash, so its URL finds the file. Uploading a
 * book and parsing it again both need the bytes that were imported.
 */
@Singleton
class BookFileStore internal constructor(private val root: File) {
    @Inject constructor(@ApplicationContext context: Context) : this(File(context.filesDir, "books"))

    /** Staged files live next to the kept ones, so that keeping one is a rename. */
    private val staging: File by lazy {
        // What an earlier run of the app left has no one to keep or discard it.
        File(root, "staging").also { it.deleteRecursively() }
    }

    /** Copies [input] and hashes what was copied. */
    fun stage(input: InputStream): StagedFile {
        val file = File(staging.apply { mkdirs() }, "${UUID.randomUUID()}.epub")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            file.outputStream().use { output ->
                DigestInputStream(input, digest).copyTo(output)
                output.fd.sync()
            }
            return StagedFile(file, digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) })
        } catch (failure: Throwable) {
            file.delete()
            throw failure
        }
    }

    /** Keeps [staged] as the original of its book. True when it was not here before. */
    fun keep(staged: StagedFile): Boolean {
        val kept = file(staged.sha256)
        val new = !kept.isFile
        // The same bytes as the file already there. Taking its place repairs one that was damaged.
        if (!staged.file.renameTo(kept)) throw IOException("The book file could not be kept")
        return new
    }

    fun discard(staged: StagedFile) {
        staged.file.delete()
    }

    /** The original of the book with this URL. Null for a book that has none here. */
    fun original(novelUrl: String): File? =
        KEYED.matchEntire(novelUrl)?.let { file(it.groupValues[1]) }?.takeIf { it.isFile }

    /** Bytes of every original kept here. */
    fun usage(): Long = root.listFiles { file -> file.isFile }.orEmpty().sumOf { it.length() }

    internal fun delete(sha256: String) {
        file(sha256).delete()
    }

    private fun file(sha256: String) = File(root, "$sha256.epub")

    private companion object {
        val KEYED = Regex("epub:sha256:([0-9a-f]{64})")
    }
}
