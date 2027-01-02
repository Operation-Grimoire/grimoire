package io.grimoire.app.data.book

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.data.sync.LockerMarks
import io.grimoire.reading.sync.LocalBookFormat
import io.grimoire.reading.sync.LocalBookKey
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.SyncSqlDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A new name for the EPUB of a source, for its row to remember (`novel_files.storedAs`). A name of its own for
 * every download keeps a deletion from unlinking an identical import, another source book, or the edition before
 * while a replacement is staged. It says nothing of the novel, whose source or address can change.
 */
internal fun newSourceFile() = "source-${UUID.randomUUID()}.epub"

private val SOURCE_FILE = Regex("source-[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}[.]epub")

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
class BookFileStore internal constructor(private val root: File, private val recoveryDirectory: File? = null) {
    @Inject constructor(@ApplicationContext context: Context) : this(File(context.filesDir, "books"), context.noBackupFilesDir)

    // The replacement database cannot tell which originals the damaged one owned.
    internal fun retainingOriginals(): Boolean {
        val directory = recoveryDirectory ?: return false
        return directory.listFiles()?.any { it.isDirectory && it.name.startsWith("damaged-") } ?: true
    }

    /** A file and its chapters change together, including while reimporting a removed book. */
    internal val changes = Mutex()

    // Snapshot before the first transfer can reserve a destination. A new file or a
    // reused name never belongs to the previous run, even during a slow database open.
    private val startup by lazy {
        val files = root.listFiles().orEmpty().filter { it.isFile }.toMutableSet()
        files += File(root, "text").listFiles().orEmpty().filter { it.isFile && (LocalBooks.isSha256(it.name) || SOURCE_FILE.matches("${it.name}.epub")) }
        files
    }

    /** Run once on startup. Get all owners before unlinking anything. Clearing and
     * repairing a removed book both retain its novel / novel_files row until done. */
    internal suspend fun reclaim(database: SyncSqlDatabase) = changes.withLock {
        val candidates = startup
        val owned = database.transaction { sql ->
            // "Delete download" takes the text and marks the book before its file goes. Closed in between, the file is left.
            val imports = sql.query(
                "SELECT n.url, EXISTS (SELECT 1 FROM chapters c JOIN chapter_content t ON t.chapterId=c.id WHERE c.novelId=n.id) " +
                    "FROM novels n WHERE n.sourceId=?", listOf(LOCAL_SOURCE_ID),
            ) { LocalBooks.parse(it.text(0)!!) to (it.long(1) == 1L) }
                .mapNotNull { (book, hasText) -> book?.takeIf { hasText || !LockerMarks.isDeletedHere(sql, it.novelId) }?.let(::file) }
            val sources = sql.query("SELECT storedAs FROM novel_files") { location(it.text(0)!!) }
            val marks = (imports + sources).filterNotNull().map { File(File(root, "text"), it.nameWithoutExtension) }
            (imports + sources + marks).toSet()
        }
        // Initializing staging also clears interrupted previews. An active preview
        // necessarily initialized it earlier and is never deleted here.
        staging
        // Opening the database above can itself finish a reset. Check only afterwards.
        val retain = retainingOriginals()
        synchronized(candidates) {
            for (candidate in candidates) {
                if (retain && !candidate.name.endsWith(".part")) continue
                if (candidate !in owned && (candidate.parentFile == File(root, "text") || candidate.name.endsWith(".part") ||
                        SOURCE_FILE.matches(candidate.name) || IMPORT_FILE.matches(candidate.name))) candidate.delete()
            }
            candidates.clear()
        }
    }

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
    fun keep(staged: StagedFile, key: String = staged.novelUrl): Boolean {
        val kept = requireNotNull(place(key))
        val new = !kept.isFile
        // The same bytes as the file already there. Taking its place repairs one that was damaged.
        if (!staged.file.renameTo(kept)) throw IOException("The book file could not be kept")
        return new
    }

    fun discard(staged: StagedFile) {
        staged.file.delete()
    }

    /** The original of the import with this URL, or of the source book whose row stores this name. Null when it is not here. */
    fun original(key: String): File? = location(key)?.takeIf { it.isFile }

    /**
     * Where the original with this key is kept, whether it is here or not: a
     * download from the Book Locker goes there. Null for a key that names no file.
     */
    fun place(key: String): File? = location(key)?.also {
        synchronized(startup) { startup.remove(it) }
        root.mkdirs()
    }

    private fun location(key: String): File? =
        if (SOURCE_FILE.matches(key)) File(root, key) else LocalBooks.parse(key)?.let(::file)

    /** Whether the chapters of the book with this URL hold the text its original gives by the present rule. */
    internal fun hasCurrentText(novelUrl: String): Boolean =
        runCatching { textMark(novelUrl)?.readText() }.getOrNull() == TEXT_RULE

    internal fun markCurrentText(novelUrl: String) = mark(novelUrl, TEXT_RULE)

    /** How often the text of the book was started on and not finished, by the present rule. For a source book, giving its chapters their addresses. */
    internal fun textAttempts(novelUrl: String): Int =
        runCatching { textMark(novelUrl)?.readText() }.getOrNull()?.takeIf { it.startsWith(ATTEMPT) }?.removePrefix(ATTEMPT)?.toIntOrNull() ?: 0

    internal fun markTextAttempts(novelUrl: String, count: Int) = mark(novelUrl, "$ATTEMPT$count")

    internal fun forgetTextAttempts(novelUrl: String) {
        textMark(novelUrl)?.delete()
    }

    private fun mark(novelUrl: String, text: String) {
        val mark = textMark(novelUrl) ?: return
        synchronized(startup) { startup.remove(mark) }
        mark.parentFile?.mkdirs()
        mark.writeText(text)
    }

    private fun textMark(key: String): File? =
        (if (SOURCE_FILE.matches(key)) key.removeSuffix(".epub") else LocalBooks.parse(key)?.sha256)?.let { File(File(root, "text"), it) }

    /** Bytes of every original kept here. */
    fun usage(): Long = root.listFiles { file -> file.isFile }.orEmpty().sumOf { it.length() }

    internal fun delete(staged: StagedFile) {
        file(LocalBookKey(staged.format, staged.sha256)).delete()
    }

    private fun file(key: LocalBookKey) = File(root, "${key.sha256}.${key.format.wire}")

    private companion object {
        val IMPORT_FILE = Regex("[a-f0-9]{64}[.](epub|txt)")
        /** The number of the rules in docs/epub-text.md and docs/epub-chapters.md. With another one, every kept EPUB is read again. */
        const val TEXT_RULE = "3"
        private const val ATTEMPT = "$TEXT_RULE, attempt "
    }
}
