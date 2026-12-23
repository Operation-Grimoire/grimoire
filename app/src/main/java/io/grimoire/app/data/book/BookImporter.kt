package io.grimoire.app.data.book

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.room.withTransaction
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.data.epub.EpubParser
import io.grimoire.app.data.txt.TxtParser
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.download.ChapterImageStore
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.encodeChapterContent
import io.grimoire.app.util.AppLocale
import io.grimoire.reading.StoredChapterContent
import io.grimoire.reading.chapterWordCount
import io.grimoire.reading.sync.LocalBookFormat
import io.grimoire.reading.sync.LocalBooks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sentinel URL written into encoded chapter content for an embedded image.
 * The reader replaces it with a `file://` URI from [ChapterImageStore] before
 * rendering, so the placeholder is never loaded over the network. The value is
 * retained for compatibility with existing EPUB imports.
 */
private const val LOCAL_EMBEDDED_IMAGE_URL = "local://epub-image"

/** Outcome of a book import: the stored novel's id and title, and whether the library had it before. */
data class BookImportResult(val novelId: Long, val title: String, val alreadyInLibrary: Boolean = false)

/**
 * A parsed-but-not-yet-persisted local book awaiting user confirmation. The
 * full [ParsedBook] (including all chapter text) is held in memory so the
 * preview can be shown and the book committed without re-reading the file.
 */
data class StagedBook(
    val url: String,
    val title: String,
    val author: String?,
    val description: String?,
    val genres: List<String>,
    val coverBytes: ByteArray?,
    val chapterCount: Int,
    internal val parsed: ParsedBook,
    /** The file of the book, until [BookImporter.commit] keeps it or [BookImporter.discard] deletes it. */
    internal val file: StagedFile? = null,
)

@Singleton
class BookImporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: AppDatabase,
    private val chapterImageStore: ChapterImageStore,
    private val files: BookFileStore,
) {
    private val novelDao get() = database.novelDao()
    private val chapterDao get() = database.chapterDao()

    /**
     * Reads and parses the book at [uri] without touching the library, so the
     * caller can show a metadata preview before the user decides to add it.
     * The returned [StagedBook] retains everything needed by [commit]. It holds a copy
     * of the file, so it has to end in [commit] or [discard].
     *
     * A book is keyed by the SHA-256 of its file (`epub:sha256:<hex>`, `txt:sha256:<hex>`),
     * so the same file is the same book on every device and at every import, and the
     * Book Locker can keep it.
     */
    suspend fun stage(uri: Uri): Result<StagedBook> {
        var staged: StagedBook? = null
        return try {
            withContext(Dispatchers.IO) {
                importing(BookImportFailure.CANT_OPEN) {
                    val originalName = originalName(uri)
                    val format = detectBookFormat(context.contentResolver.getType(uri), originalName)
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw FileNotFoundException("The picked file has no content")
                    input.use {
                        when (format) {
                            BookFormat.EPUB -> stageEpub(it, originalName)
                            BookFormat.TXT -> stageTxt(it, originalName)
                        }
                    }.also { staged = it }
                }
            }
        } catch (cancelled: CancellationException) {
            // No one gets this book any more, so no one else can discard it.
            staged?.let(::discard)
            throw cancelled
        }
    }

    private fun stageEpub(input: InputStream, originalName: String?): StagedBook {
        val file = files.stage(input)
        try {
            val parsed = EpubParser.parse(file.file, originalName).withEachPlaceOnce()
            return stagedBook(file.novelUrl, parsed, file)
        } catch (failure: Throwable) {
            files.discard(file)
            throw failure
        }
    }

    private fun stageTxt(input: InputStream, originalName: String?): StagedBook {
        val file = files.stage(input, LocalBookFormat.TXT)
        try {
            return stagedBook(file.novelUrl, TxtParser.parse(file.file, originalName), file)
        } catch (failure: Throwable) {
            files.discard(file)
            throw failure
        }
    }

    private fun stagedBook(url: String, parsed: ParsedBook, file: StagedFile?) = StagedBook(
        url = url,
        title = parsed.title,
        author = parsed.author,
        description = parsed.description,
        genres = parsed.genres,
        coverBytes = parsed.cover?.bytes,
        chapterCount = parsed.chapters.size,
        parsed = parsed,
        file = file,
    )

    /** Lets go of a [staged] book that is not to be added. */
    fun discard(staged: StagedBook) {
        staged.file?.let(files::discard)
    }

    /**
     * Persists a [staged] book as a favorited local book and marks it as just
     * read, so it surfaces at the top of the library's "Last read" sort. The file of
     * an EPUB is kept.
     *
     * A book that is here already is refreshed and keeps its reading state. So does an
     * EPUB imported before books were keyed by their file, when this file gives the
     * same chapters: it takes the new key, and its file is kept from now on.
     */
    suspend fun commit(staged: StagedBook): Result<BookImportResult> =
        withContext(Dispatchers.IO) {
            importing(BookImportFailure.ADD_FAILED) {
                // The file comes first: a book in the library with this key has its original.
                val new = staged.file?.let(files::keep) ?: false
                try {
                    persist(
                        parsed = staged.parsed,
                        sourceId = LOCAL_SOURCE_ID,
                        url = staged.url,
                        favorite = true,
                        markRead = true,
                        keyed = staged.file?.format,
                    )
                } catch (failure: Throwable) {
                    discard(staged)
                    withContext(NonCancellable) {
                        if (new && novelDao.getBySourceUrl(LOCAL_SOURCE_ID, staged.url) == null) files.delete(staged.file!!)
                    }
                    throw failure
                }
            }.onFailure { discard(staged) }
        }

    /** The one book imported before books were keyed by their file that this file is, if there is one. */
    private suspend fun unkeyed(format: LocalBookFormat, parsed: ParsedBook, wordCounts: List<Int>): NovelEntity? =
        when (format) {
            LocalBookFormat.EPUB -> novelDao.getUnkeyedEpubs(parsed.title)
            LocalBookFormat.TXT -> novelDao.getUnkeyedTxts(parsed.title)
        }
            .filter { it.author == parsed.author && isSameBook(chapterDao.getChaptersOnce(it.id), parsed, wordCounts) }
            .singleOrNull()

    /**
     * Makes the book at [novelUrl] readable from its original, which a download from the
     * Book Locker has just put in place: its chapters are extracted as at import. The row
     * keeps its place in the library and what the user set on it.
     */
    suspend fun importKept(novelUrl: String, originalName: String?): Result<BookImportResult> = withContext(Dispatchers.IO) {
        importing(BookImportFailure.ADD_FAILED) {
            val key = requireNotNull(LocalBooks.parse(novelUrl)) { "Not a book kept by its file: $novelUrl" }
            val original = requireNotNull(files.original(novelUrl)) { "The book's file is not here" }
            val parsed = when (key.format) {
                LocalBookFormat.EPUB -> EpubParser.parse(original, originalName).withEachPlaceOnce()
                LocalBookFormat.TXT -> TxtParser.parse(original, originalName)
            }
            val existing = novelDao.getBySourceUrl(LOCAL_SOURCE_ID, novelUrl)
            persist(
                // A title the user or another device gave stays.
                parsed = existing?.title?.takeIf { it.isNotBlank() && it != novelUrl }?.let { parsed.copy(title = it) } ?: parsed,
                sourceId = LOCAL_SOURCE_ID,
                url = novelUrl,
                favorite = false,
                markRead = false,
                keyed = key.format,
            )
        }
    }

    /**
     * Stores [bytes] (a complete EPUB delivered by an extension source) as a
     * fully-downloaded novel attributed to [sourceId] / [url]. The temporary
     * file used for parsing is removed before returning.
     */
    suspend fun importEpubBytes(
        bytes: ByteArray,
        sourceId: Long,
        url: String,
    ): Result<BookImportResult> = withContext(Dispatchers.IO) {
        importing(BookImportFailure.ADD_FAILED) {
            val temp = File.createTempFile("source", ".epub", context.cacheDir)
            try {
                temp.writeBytes(bytes)
                persist(
                    parsed = EpubParser.parse(temp, originalName = null),
                    sourceId = sourceId,
                    url = url,
                    favorite = false,
                    markRead = false,
                )
            } finally {
                temp.delete()
            }
        }
    }

    /** Fails with a [BookImportException]: what a screen shows of a failure is always a plain sentence. */
    private inline fun <T> importing(fallback: BookImportFailure, block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (cause: Throwable) {
        Log.w("BookImporter", "Book was not imported", cause)
        val failure = bookImportFailure(cause, fallback)
        Result.failure(BookImportException(failure, AppLocale.wrap(context).getString(failure.message), cause))
    }

    private fun originalName(uri: Uri): String? {
        val queried = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) {
                    cursor.getString(index)
                } else {
                    null
                }
            }
        }.getOrNull()
        return queried ?: uri.lastPathSegment
    }

    /**
     * Stores [parsed] as a fully-downloaded novel attributed to [sourceId] /
     * [url]. Re-importing the same (sourceId, url) replaces its chapters and
     * preserves existing user metadata and reading state. [favorite] applies
     * adds the book to the library and never removes it; [markRead] updates the
     * novel's last-read time. [keyed] is for a local book of that format: [url] is its
     * file's hash, and each chapter's URL is its place in the book.
     */
    private suspend fun persist(
        parsed: ParsedBook,
        sourceId: Long,
        url: String,
        favorite: Boolean,
        markRead: Boolean,
        keyed: LocalBookFormat? = null,
    ): BookImportResult {
        val thumbnailUrl = parsed.cover?.let { cover ->
            val dir = File(context.filesDir, "epub_covers").apply { mkdirs() }
            // The same file has the same cover: imported again, it takes the place of the one here.
            val name = if (keyed != null) url.substringAfterLast(':') else UUID.randomUUID().toString()
            val out = File(dir, "$name.${cover.extension}")
            out.writeBytes(cover.bytes)
            Uri.fromFile(out).toString()
        }

        val urls = bookChapterUrls(url, parsed, keyed != null)
        val pages = parsed.chapters.map { ch ->
            ch.pages.mapIndexed { pageIndex, page ->
                when (page) {
                    is BookPage.Text -> NovelPage(pageIndex, PageContent.Text(page.text))
                    is BookPage.Image -> NovelPage(pageIndex, PageContent.Image(LOCAL_EMBEDDED_IMAGE_URL))
                }
            }
        }
        val wordCounts = pages.map(::chapterWordCount)
        val contents: List<StoredChapterContent> = pages.map(::encodeChapterContent)

        var left = emptyList<String>()
        var alreadyInLibrary = false
        // One transaction: a book is never seen with its new key and its old chapters.
        val novelId = database.withTransaction {
            val existing = novelDao.getBySourceUrl(sourceId, url) ?: keyed?.let { unkeyed(it, parsed, wordCounts) }
            alreadyInLibrary = existing?.favorite == true
            novelDao.upsert(
                mergeBookMetadata(existing, parsed, sourceId, url, thumbnailUrl, favorite, markRead,
                    System.currentTimeMillis()),
            )
            // @Upsert returns -1 on the update path, so resolve the real row
            // id explicitly — otherwise chapters get novelId = -1 and the
            // insert fails with SQLITE_CONSTRAINT_FOREIGNKEY.
            val id = existing?.id
                ?: novelDao.getBySourceUrl(sourceId, url)?.id
                ?: error("Imported novel row not found after upsert")

            // Preserve per-chapter reading state across a re-import. Where URLs are
            // positional ("$url/$index"), matching is title-first with a positional
            // fallback (see matchPreviousBookChapters): keying on them would hand a
            // chapter the wrong state whenever a new edition shifts the offsets.
            val previous = chapterDao.getChaptersOnce(id)
            // A book that takes its key was compared chapter by chapter already.
            val before = if (existing != null && existing.url != url) previousRows(previous, parsed) else null
            val priorByIndex = before?.map { it.firstOrNull() } ?: matchPreviousBookChapters(
                previous, parsed.chapters.map { it.title }, if (keyed != null) urls else emptyList(),
            )
            val entities = parsed.chapters.mapIndexed { index, ch ->
                ChapterEntity(
                    novelId = id,
                    url = urls[index],
                    name = ch.title,
                    chapterNumber = (index + 1).toFloat(),
                    downloadStatus = ChapterDownloadStatus.DOWNLOADED.ordinal,
                    wordCount = wordCounts[index],
                ).withBookReadingState(priorByIndex[index])
            }
            chapterDao.replaceChaptersWithContent(id, entities, contents)
            if (existing != null && before != null) {
                // It is in the library from here on, so it is no longer a book only looked at.
                database.browsingHistoryDao().deleteByNovel(LOCAL_PKG, existing.url)
                before.forEachIndexed { index, rows ->
                    // Of two entries for one chapter the last one stays: that of the row it takes its state from.
                    rows.asReversed().forEach { database.readingHistoryDao().rekey(LOCAL_PKG, existing.url, it.url, url, urls[index]) }
                }
                left = previous.map { it.url }
            }
            id
        }

        // Write each chapter's embedded illustration bytes to the same on-disk
        // layout DownloadManager uses for web-source images, so the reader's
        // ChapterImageStore lookup resolves them transparently.
        parsed.chapters.forEachIndexed { index, ch ->
            val images = ch.pages.mapIndexedNotNull { pageIndex, page ->
                (page as? BookPage.Image)?.let { pageIndex to it.bytes }
            }
            if (images.isNotEmpty()) {
                chapterImageStore.saveLocalImages(novelId, urls[index], images)
            }
        }
        // The illustrations under the old chapter URLs have no chapter any more.
        left.forEach { chapterImageStore.deleteChapter(novelId, it) }

        return BookImportResult(novelId, parsed.title, alreadyInLibrary)
    }
}
