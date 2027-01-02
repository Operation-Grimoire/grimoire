package io.grimoire.app.data.book

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.room.withTransaction
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.data.epub.EpubParser
import io.grimoire.app.data.txt.TxtParser
import io.grimoire.app.data.sync.BookFileProblem
import io.grimoire.app.data.sync.BookLockerSync
import io.grimoire.app.data.sync.LockerMarks
import io.grimoire.app.data.sync.SupportSyncSql
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.app.data.download.ChapterImageStore
import io.grimoire.app.data.library.withReturningBook
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.NovelFileEntity
import io.grimoire.app.data.local.entity.SourceChapterEntity
import io.grimoire.app.data.local.entity.decodeChapterContent
import io.grimoire.app.util.AppLocale
import io.grimoire.reading.chapterWordCount
import io.grimoire.reading.sync.LocalBookFormat
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.NovelFile
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncLimits
import io.grimoire.reading.sync.SyncSql
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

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
class BookImporter internal constructor(
    private val context: Context,
    private val database: AppDatabase,
    private val chapterImageStore: ChapterImageStore,
    private val files: BookFileStore,
    private val writer: BookChapterWriter = BookChapterWriter(database, chapterImageStore),
    private val applyPlaces: suspend () -> Unit = {},
) {
    @Inject constructor(
        @ApplicationContext context: Context, database: AppDatabase, images: ChapterImageStore,
        files: BookFileStore, writer: BookChapterWriter, runner: Provider<SyncRunner>,
    ) : this(context, database, images, files, writer, applyPlaces = { runner.get().chaptersArrived() })

    // Register at the very end of the write, before Room can publish the chapters. Never wait for
    // a download, a category, or another book. A failed write or a process restart leaves no wait.
    private val arriving = ConcurrentHashMap<Long, CompletableDeferred<Unit>>()

    internal suspend fun awaitPlaces(novelId: Long): Boolean {
        val done = arriving[novelId] ?: return false
        done.await()
        return true
    }

    private suspend fun publish(
        sourceId: Long, url: String, favorite: Boolean, apply: Boolean, download: File?, write: suspend (Long?) -> Long,
    ): Long {
        if (!apply) return database.withReturningBook(sourceId, url, favorite, write)
        val done = CompletableDeferred<Unit>()
        var pending: Long? = null
        try {
            val id = database.withReturningBook(sourceId, url, favorite) { hidden ->
                write(hidden).also {
                    pending = it
                    arriving[it] = done
                }
            }
            // Keep the original immediately after commit, before processing even a long list of notes.
            try {
                if (download != null && !download.renameTo(checkNotNull(files.place(url)))) {
                    throw IOException("The book file could not be kept")
                }
            } finally {
                // The chapters can open even if the original could not be kept.
                withContext(NonCancellable) {
                    try {
                        applyPlaces()
                    } catch (failure: Exception) {
                        Log.w("BookImporter", "Reading places wait for the next sync: ${failure.javaClass.simpleName}")
                    }
                }
            }
            return id
        } finally {
            pending?.let { arriving.remove(it, done) }
            done.complete(Unit)
        }
    }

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
            val parsed = EpubParser.parse(file.file, originalName)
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
     *
     * It may first have to wait for sync to bring the category that hides the book. Until [writing]
     * is called, cancelling it leaves nothing behind.
     */
    suspend fun commit(staged: StagedBook, writing: () -> Unit = {}): Result<BookImportResult> = try {
        withContext(Dispatchers.IO) {
            askedFor(LOCAL_SOURCE_ID, staged.url)
            // Other books must not wait for that category, so the wait ends before the lock. The write checks once more.
            importing(BookImportFailure.ADD_FAILED) { database.withReturningBook(LOCAL_SOURCE_ID, staged.url) {} }.onFailure {
                discard(staged)
                return@withContext Result.failure(it)
            }
            files.changes.withLock {
                writing()
                // Left in between, the book would have its file here and no text.
                withContext(NonCancellable) { keepAndImport(staged) }
            }
        }
    } catch (cancelled: CancellationException) {
        discard(staged)
        throw cancelled
    }

    /** A person wants this book here, whatever they deleted before, and also when nothing comes of it now. */
    internal suspend fun askedFor(sourceId: Long, url: String) = database.withTransaction {
        LockerMarks.byHand(sql(), LocalBooks.parse(url)?.novelId ?: SyncIds.novelId(sourceId, url))
    }

    private fun sql() = SupportSyncSql(database.openHelper.writableDatabase)

    private suspend fun keepAndImport(staged: StagedBook): Result<BookImportResult> =
        importing(BookImportFailure.ADD_FAILED) {
            // The file comes first: a book in the library with this key has its original.
            val new = staged.file?.let(files::keep) ?: false
            files.original(staged.url)?.let { staged.parsed.source?.file = it }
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
                    // A row without text is a book that is not here: its page asks for the file again.
                    val row = novelDao.getBySourceUrl(LOCAL_SOURCE_ID, staged.url)
                    val stored = row != null && chapterDao.getChaptersOnce(row.id).any { chapterDao.getContentByteLength(it.id) != null }
                    if (new && !stored) files.delete(staged.file!!)
                }
                throw failure
            }
        }.onFailure { discard(staged) }

    /** The one book imported before books were keyed by their file that this file is, if there is one. */
    private suspend fun unkeyed(format: LocalBookFormat, parsed: ParsedBook, wordCounts: List<Int>): NovelEntity? =
        when (format) {
            LocalBookFormat.EPUB -> novelDao.getUnkeyedEpubs(parsed.title)
            LocalBookFormat.TXT -> novelDao.getUnkeyedTxts(parsed.title)
        }
            .filter { it.author == parsed.author && isSameBook(chapterDao.getChaptersOnce(it.id), parsed, wordCounts) }
            .singleOrNull()
            ?.takeIf { candidate ->
                // Equal word counts cannot prove identity. Never replace contradictory text,
                // including the second copy of a document listed twice in an old EPUB, and never join a book whose text is gone.
                val rows = chapterDao.getChaptersOnce(candidate.id).sortedBy { it.chapterNumber }
                var compared = false
                val agrees = rows.zip(parsed.readingOrder()).all { (row, entry) ->
                    val stored = chapterDao.getContent(row.id)?.let(::decodeChapterContent) ?: return@all true
                    val chapter = entry.chapter?.let(parsed.chapters::get) ?: return@all false
                    compared = compared || stored.isNotEmpty()
                    chapter.earlier?.made(stored) == true || stored == chapter.novelPages()
                }
                agrees && compared
            }

    /**
     * Makes the book at [novelUrl] readable from its original, which a download from the
     * Book Locker has just put in place: its chapters are extracted as at import. The row
     * keeps its place in the library and what the user set on it.
     */
    suspend fun importKept(novelUrl: String, originalName: String?): Result<BookImportResult> = withContext(Dispatchers.IO) {
        files.changes.withLock { importOriginal(novelUrl, originalName) }
    }

    /** Rebuild missing local rows from matching originals before merging the saved marks.
     * Keep the file lock outside Room and publish the book only with its restored category. */
    internal suspend fun <T> restoreWithOriginals(urls: List<String>, restore: suspend () -> T): T {
        if (urls.isEmpty() || !files.retainingOriginals()) return database.withTransaction { restore() }
        return files.changes.withLock {
            database.withTransaction {
                for (url in urls.distinct()) {
                    val key = LocalBooks.parse(url) ?: continue
                    if (novelDao.getBySourceUrl(LOCAL_SOURCE_ID, url) != null) continue
                    val file = files.original(url) ?: continue
                    val parsed = try {
                        if (LocalBooks.sha256(file) != key.sha256) continue
                        parseOriginal(file, key.format, null)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.w("BookImporter", "Skipping unreadable original: " + failure.javaClass.simpleName)
                        continue
                    }
                    // A failed write rolls back the entire restore, unlike a single bad input file.
                    persist(parsed, LOCAL_SOURCE_ID, url, favorite = false, markRead = false, keyed = key.format)
                }
                restore()
            }
        }
    }

    private fun parseOriginal(file: File, format: LocalBookFormat, name: String?): ParsedBook = when (format) {
        LocalBookFormat.EPUB -> EpubParser.parse(file, name)
        LocalBookFormat.TXT -> TxtParser.parse(file, name)
    }

    /** Caller owns [BookFileStore.changes] through publication and rollback. */
    internal suspend fun importOriginal(novelUrl: String, originalName: String?): Result<BookImportResult> =
        importing(BookImportFailure.ADD_FAILED) {
            val original = requireNotNull(files.original(novelUrl)) { "The book's file is not here" }
            importFrom(parseImport(original, novelUrl, originalName), novelUrl)
        }

    private fun parseImport(file: File, novelUrl: String, name: String?): ParsedBook =
        parseOriginal(file, requireNotNull(LocalBooks.parse(novelUrl)) { "Not a book kept by its file: $novelUrl" }.format, name)

    private suspend fun importFrom(
        parsed: ParsedBook, novelUrl: String, wanted: ((SyncSql) -> Boolean)? = null, download: File? = null,
    ): BookImportResult {
        val existing = novelDao.getBySourceUrl(LOCAL_SOURCE_ID, novelUrl)
        return persist(
            // A title the user or another device gave stays.
            parsed = existing?.title?.takeIf { it.isNotBlank() && it != novelUrl }?.let { parsed.copy(title = it) } ?: parsed,
            sourceId = LOCAL_SOURCE_ID,
            url = novelUrl,
            favorite = false,
            markRead = false,
            keyed = LocalBooks.parse(novelUrl)?.format,
            applyReading = true,
            download = download,
            wanted = wanted,
        )
    }

    /**
     * Stores a book that began to come by itself, of which nothing is here, from its checked [download]. [wanted] is asked
     * again in the transaction that writes: when it says no, nothing is kept and it fails with a
     * [BookNotWantedException]. Until then it can be cancelled. The book does not move in the library.
     */
    internal suspend fun importByItself(
        sourceId: Long, url: String, download: File, file: NovelFile, wanted: (SyncSql) -> Boolean,
    ): Result<BookImportResult> = withContext(Dispatchers.IO) {
        importing(BookImportFailure.ADD_FAILED, quiet = true) {
            files.changes.withLock {
                // Before the work of reading it. What came by hand meanwhile had this lock.
                if (!database.withTransaction { wanted(sql()) }) throw BookNotWantedException()
                if (sourceId != LOCAL_SOURCE_ID) keepSource(StagedFile(download, file.sha256), sourceId, url, null, fromLocker = true, wanted)
                else {
                    val parsed = parseImport(download, url, file.fileName)
                    currentCoroutineContext().ensureActive()
                    // The file takes its place once its chapters are stored: closed in between, the app has a book that opens.
                    withContext(NonCancellable) {
                        importFrom(parsed, url, wanted, download)
                    }
                }
            }
        }
    }

    /** The extension supplies bytes. Stage once and keep the exact file, including books above the upload limit. */
    suspend fun importEpubBytes(
        bytes: ByteArray,
        sourceId: Long,
        url: String,
        uploadAccount: String? = null,
    ): Result<BookImportResult> = withContext(Dispatchers.IO) {
        importing(BookImportFailure.ADD_FAILED) {
            val staged = bytes.inputStream().use { files.stage(it) }
            try {
                files.changes.withLock { keepSource(staged, sourceId, url, uploadAccount, fromLocker = false) }
            } finally {
                files.discard(staged)
            }
        }
    }

    /** Restores the chapters from the kept file. Null on success. */
    internal suspend fun repairSource(
        sourceId: Long, url: String, requireFavorite: Boolean = true,
    ): BookImportFailure? = withContext(Dispatchers.IO) {
        files.changes.withLock {
            repairing(log = { Log.w("BookImporter", "Could not restore chapters", it) }) {
                val novel = novelDao.getBySourceUrl(sourceId, url)?.takeIf { !requireFavorite || it.favorite }
                    ?: return@withLock BookImportFailure.MISSING_ORIGINAL
                val original = novelDao.original(novel.id) ?: return@withLock BookImportFailure.MISSING_ORIGINAL
                val saved = files.original(original.storedAs) ?: return@withLock BookImportFailure.MISSING_ORIGINAL
                if (saved.length() != original.size || LocalBooks.sha256(saved) != original.sha256) {
                    return@withLock BookImportFailure.DIFFERENT_ORIGINAL
                }
                persist(EpubParser.parse(saved, originalName = original.fileName), sourceId, url,
                    favorite = false, markRead = false, fromLocker = requireFavorite, file = StagedFile(saved, original.sha256))
                null
            }
        }
    }

    /**
     * Gives the chapters of the source book in row [novelId], stored by an earlier version, their lasting addresses, by
     * the kept file. Everything of the book moves in one transaction, or nothing does. False when there is nothing to
     * move or no file to go by. The caller owns [BookFileStore.changes].
     */
    internal suspend fun moveSource(novelId: Long): Boolean {
        val identities = database.sourceChapterDao()
        if (identities.hasLastingAddresses(novelId)) return false
        val novel = novelDao.getById(novelId) ?: return false
        val original = novelDao.original(novelId) ?: return false
        val saved = files.original(original.storedAs) ?: return false
        // A book whose text is not here has nothing to be read. It moves when that comes back.
        if (chapterDao.getChaptersOnce(novelId).none { chapterDao.getContentByteLength(it.id) != null }) return false
        if (saved.length() != original.size || LocalBooks.sha256(saved) != original.sha256) {
            throw UnreadableBookException(BookImportFailure.DIFFERENT_ORIGINAL, "The kept file is another one")
        }
        persist(EpubParser.parse(saved, originalName = original.fileName), novel.sourceId, novel.url,
            favorite = false, markRead = false, file = StagedFile(saved, original.sha256), onlyChapters = true)
        return true
    }

    /** Only verified bytes from the locker reach this point. Never overwrite a concurrent source download. */
    suspend fun importSourceFile(
        sourceId: Long, url: String, download: File, sha256: String,
    ): Result<BookImportResult> =
        withContext(Dispatchers.IO) {
            importing(BookImportFailure.ADD_FAILED) {
                files.changes.withLock { keepSource(StagedFile(download, sha256), sourceId, url, null, fromLocker = true) }
            }
        }

    private suspend fun keepSource(
        staged: StagedFile, sourceId: Long, url: String, uploadAccount: String?, fromLocker: Boolean, wanted: ((SyncSql) -> Boolean)? = null,
    ): BookImportResult {
        require(sourceId != LOCAL_SOURCE_ID)
        val existing = novelDao.getBySourceUrl(sourceId, url)
        val old = existing?.let { novelDao.original(it.id) }?.storedAs
        if (fromLocker) {
            require(existing?.favorite == true)
            check(old == null || files.original(old) == null)
        }
        val parsed = EpubParser.parse(staged.file, originalName = null)
        // While the file the old numbers are of is still here, nothing has to be guessed. Without it the new one has to do.
        if (existing != null && old != null) try {
            moveSource(existing.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w("BookImporter", "The chapters were not moved by the file before", failure)
        }
        val key = newSourceFile()
        files.keep(staged, key)
        val original = requireNotNull(files.original(key))
        parsed.source?.file = original
        val format = LocalBookFormat.EPUB
        val metadata = NovelFileEntity(
            0, staged.sha256, original.length(), format.wire, format.mediaType,
            LocalBooks.fileName(parsed.title.replace('/', '-').replace('\\', '-') + ".epub"),
            autoUpload = uploadAccount != null, uploadAccount = uploadAccount, storedAs = key,
        )
        try {
            val result = persist(parsed, sourceId, url, favorite = false, markRead = false, original = metadata, fromLocker = fromLocker,
                file = StagedFile(original, staged.sha256), wanted = wanted)
            if (old != null) files.original(old)?.delete()
            return result
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                val current = novelDao.getBySourceUrl(sourceId, url)?.let { novelDao.original(it.id) }
                if (current?.storedAs != key) original.delete()
            }
            throw failure
        }
    }

    /**
     * Null when the file is gone. Else what the caller has to say before a person confirms, and to give back with the
     * answer as [holds]: the other file that the Book Locker has, which is refused too. No cached mirror value alone
     * authorizes deletion.
     */
    internal suspend fun deleteSourceDownload(
        sourceId: Long, url: String, expected: String?, confirmed: Boolean = false,
        copies: BookLockerSync.CopyChecks? = null, holds: String? = null,
    ): BookLockerSync.DeleteQuestion? = withContext(Dispatchers.IO) {
        require(sourceId != LOCAL_SOURCE_ID)
        val asked = novelDao.getBySourceUrl(sourceId, url)?.let { novelDao.original(it.id) }?.takeIf { it.sha256 == expected }
        val original = asked?.let { files.original(it.storedAs) }
        val size = original?.length()
        val copy = if (!confirmed && copies != null) {
            try {
                val hash = expected?.takeIf { original != null && LocalBooks.sha256(original) == it }
                // On a slow connection the question comes instead of an answer.
                withTimeoutOrNull(5_000) { copies.find(sourceId, url, hash, size ?: 0L) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        } else null
        val proof = copy?.proof
        val question = BookLockerSync.DeleteQuestion(copy?.warning ?: BookLockerSync.DeleteWarning.UNKNOWN, copy?.holds)
        if (!confirmed && proof == null) return@withContext question
        files.changes.withLock {
            if (!confirmed && (original == null || original.length() != size ||
                    runCatching { LocalBooks.sha256(original) }.getOrNull() != expected)) return@withLock question
            val id = database.withTransaction {
                val row = novelDao.getBySourceUrl(sourceId, url) ?: return@withTransaction null
                val current = novelDao.original(row.id)
                if (current?.sha256 != expected || current?.storedAs != asked?.storedAs) return@withTransaction null
                if (!confirmed && (current?.size != size ||
                        proof?.invoke(SupportSyncSql(database.openHelper.writableDatabase)) != true)) return@withTransaction null
                noteTexts(row)
                LockerMarks.deleted(SupportSyncSql(database.openHelper.writableDatabase), SyncIds.novelId(sourceId, url), expected, known = proof != null || holds != null, holds)
                chapterDao.deleteAllDownloads(row.id)
                novelDao.forgetOriginal(row.id)
                row.id
            } ?: return@withLock question.takeUnless { confirmed }
            withContext(NonCancellable) {
                original?.delete()
                chapterImageStore.deleteNovel(id)
            }
            null
        }
    }

    /**
     * Takes the import at [url] off this device and keeps its chapters, marks and place. Only while the Book Locker
     * holds the same file, by a fresh answer. Null when it is gone, else why it stays. The file goes once the rest is
     * committed: if the app is closed before that, its next start deletes it ([BookFileStore.reclaim]).
     */
    internal suspend fun deleteImportDownload(url: String, copies: BookLockerSync.CopyChecks): BookFileProblem? = withContext(Dispatchers.IO) {
        val key = LocalBooks.parse(url) ?: return@withContext BookFileProblem.NOT_FOUND
        val original = files.original(url) ?: return@withContext BookFileProblem.NOT_DELETED
        val copy = try {
            withTimeoutOrNull(5_000) { copies.ask(url, original.length(), requireRemoved = false) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return@withContext BookLockerSync.problemOf(failure)
        }
        val proof = when (copy) {
            is BookLockerSync.HeldCopy.Held -> copy.proof
            is BookLockerSync.HeldCopy.Refused -> return@withContext copy.problem
            null -> return@withContext BookFileProblem.FAILED
        }
        files.changes.withLock {
            withContext(NonCancellable) {
                try {
                    val id = database.withTransaction {
                        val sql = sql()
                        val row = novelDao.getBySourceUrl(LOCAL_SOURCE_ID, url)?.takeIf { proof(sql) } ?: return@withTransaction null
                        LockerMarks.deleted(sql, key.novelId, key.sha256, known = true)
                        chapterDao.deleteAllDownloads(row.id)
                        row.id
                    } ?: return@withContext BookFileProblem.NOT_DELETED
                    original.delete()
                    chapterImageStore.deleteNovel(id)
                    null
                } catch (failure: Exception) {
                    Log.w("BookImporter", "A download was not deleted", failure)
                    BookFileProblem.NOT_DELETED
                }
            }
        }
    }

    /** Before the text goes: chapters an earlier version stored have nothing yet that they are known by. */
    private suspend fun noteTexts(novel: NovelEntity) {
        val noted = database.sourceChapterDao().ofNovel(novel.id).associateBy { it.chapterId }
        database.sourceChapterDao().put(
            chapterDao.getChapterMetadataOnce(novel.id).mapNotNull { row ->
                val old = noted[row.id]
                if (old != null && (old.text.isNotEmpty() || old.pictures.isNotEmpty())) return@mapNotNull null
                val pages = chapterDao.getContent(row.id)?.let(::decodeChapterContent) ?: return@mapNotNull null
                // The heading was in the text, and other devices may know the chapter by it.
                val heading = pages.firstNotNullOfOrNull { (it.content as? PageContent.Text)?.text }?.takeIf { it.length <= SyncLimits.TEXT }
                SourceChapterEntity(
                    row.id, textKeyOf(pages, listOf(row.name)), storedPictures(novel.id, row, pages),
                    joinTitles(splitTitles(old?.titles.orEmpty()) + listOfNotNull(row.name, heading)), listed = true, others = old?.others.orEmpty(),
                )
            },
        )
    }

    /** What the illustrations of a stored chapter are known by, or nothing when not all of them are here. */
    private suspend fun storedPictures(novelId: Long, row: ChapterEntity, pages: List<NovelPage>): String {
        val shown = pages.filter { it.content is PageContent.Image }.ifEmpty { return "" }
        val revision = database.chapterDownloadStateDao().find(row.id)?.cacheRevision
        return pictureKey(shown.map { chapterImageStore.localImageFile(novelId, row.url, it.index, revision)?.readBytes()?.let(::sha256) ?: return "" })
    }

    /** Marks and places go to the chapters they are of, together with the new text. */
    private suspend fun takeEdition(novel: NovelEntity, parsed: ParsedBook, file: SourceAddresses, sha256: String): SourceEdition {
        noteTexts(novel)
        val known = database.sourceChapterDao().ofNovel(novel.id).associateBy { it.chapterId }
        val edition = SourceEdition.take(
            SupportSyncSql(database.openHelper.writableDatabase), novel, chapterDao.getChaptersOnce(novel.id), known, parsed,
            file, same = novelDao.original(novel.id)?.sha256 == sha256,
        )
        // Comparing may have read pictures, and storing reads them again.
        parsed.source?.read?.set(0)
        return edition
    }

    /** Fails with a [BookImportException]: what a screen shows of a failure is always a plain sentence. */
    private inline fun <T> importing(fallback: BookImportFailure, quiet: Boolean = false, block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (cause: Throwable) {
        // Of a book that came by itself only the kind: it can be a hidden one.
        if (quiet) Log.w("BookImporter", "Book was not imported: ${cause.javaClass.simpleName}")
        else Log.w("BookImporter", "Book was not imported", cause)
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
     * [url]. Storing the same (sourceId, url) again gives its chapters the text of
     * [parsed] and keeps their rows, the user's metadata and the reading state. [favorite]
     * adds the book to the library and never removes it; [markRead] updates the
     * novel's last-read time. [keyed] is for a local book of that format: [url] is its
     * file's hash, and each chapter's URL is its place in the book. A book of a source has a [file] of its own instead.
     * With [onlyChapters] what the library shows of the book stays as it is. A book that nobody asked for comes with the
     * question whether it is still [wanted], and does not move in the library.
     */
    private suspend fun persist(
        parsed: ParsedBook,
        sourceId: Long,
        url: String,
        favorite: Boolean,
        markRead: Boolean,
        keyed: LocalBookFormat? = null,
        original: NovelFileEntity? = null,
        fromLocker: Boolean = false,
        file: StagedFile? = null,
        onlyChapters: Boolean = false,
        applyReading: Boolean = favorite || original != null,
        download: File? = null,
        wanted: ((SyncSql) -> Boolean)? = null,
    ): BookImportResult {
        val addresses = file?.let { SourceAddresses.of(it.file, it.sha256, parsed) }
        val thumbnailUrl = parsed.cover?.takeUnless { onlyChapters }?.let { cover ->
            val dir = File(context.filesDir, "epub_covers").apply { mkdirs() }
            // The same file has the same cover: imported again, it takes the place of the one here.
            val name = if (keyed != null) url.substringAfterLast(':') else UUID.randomUUID().toString()
            val out = File(dir, "$name.${cover.extension}")
            out.writeBytes(cover.bytes)
            Uri.fromFile(out).toString()
        }

        // What books from before keys are recognised by.
        val wordCounts = if (keyed != null) parsed.chapters.map { chapterWordCount(it.novelPages()) } else emptyList()

        var left = emptyList<String>()
        var alreadyInLibrary = false
        var replaced = emptyList<BookChapterWriter.Replaced>()
        // One transaction: a book is never seen with its new key and its old chapters.
        val novelId = publish(sourceId, url, favorite, applyReading, download) { hiddenId ->
            if (wanted != null && !wanted(sql())) throw BookNotWantedException()
            val existing = novelDao.getBySourceUrl(sourceId, url) ?: keyed?.let { unkeyed(it, parsed, wordCounts) }
            // A book that left meanwhile gets no new row: it would be in the open, whatever category the book had.
            if (fromLocker) check(existing?.favorite == true)
            alreadyInLibrary = existing?.favorite == true
            // Rekeying the book can retire its text anchors. Classify its rows before that.
            val oldPlaces = if (existing != null && existing.url != url) chapterDao.oldPlaceIds(existing.id).toSet() else emptySet()
            if (!onlyChapters) {
                // By the title and this time the library is sorted.
                val kept = existing?.takeIf { wanted != null }
                val title = kept?.title?.takeIf { it.isNotBlank() && it != url } ?: parsed.title
                val merged = mergeBookMetadata(existing, parsed.copy(title = title), sourceId, url, thumbnailUrl, favorite, markRead,
                    now = kept?.lastUpdated ?: System.currentTimeMillis())
                val hide = hiddenId != null && (existing == null || novelDao.catalogBook(existing.id)?.hidden != true)
                novelDao.upsert(if (hide) merged.copy(categoryId = hiddenId) else merged)
            }
            if (wanted != null) LockerMarks.arrived(sql(), LocalBooks.parse(url)?.novelId ?: SyncIds.novelId(sourceId, url))
            // @Upsert returns -1 on the update path, so the row is read back.
            val novel = novelDao.getBySourceUrl(sourceId, url) ?: error("Imported novel row not found after upsert")
            val rows = chapterDao.getChaptersOnce(novel.id)
            val edition = addresses?.let { takeEdition(novel, parsed, it, file.sha256) }
            val changes = when {
                edition != null -> {
                    left = edition.left
                    edition.changes
                }
                existing != null && existing.url != url -> {
                    // It was compared chapter by chapter already. Its rows take the addresses the file gives them.
                    val before = previousRows(rows, parsed, oldPlaces)
                    val kept = before.mapNotNullTo(HashSet()) { it.firstOrNull()?.id }
                    val urls = bookChapterUrls(url, parsed, keyed = true)
                    // It is in the library from here on, so it is no longer a book only looked at.
                    database.browsingHistoryDao().deleteByNovel(LOCAL_PKG, existing.url)
                    before.forEachIndexed { index, same ->
                        // Of two entries for one chapter the last one stays: that of the row it takes its state from.
                        same.asReversed().forEach {
                            database.readingHistoryDao().rekey(LOCAL_PKG, existing.url, it.url, url, urls[index], novel.id, same.first().id)
                        }
                    }
                    left = rows.map { it.url }
                    rows.map { it.id }.filter { it !in kept }.chunked(999).forEach { chapterDao.deleteByIds(it) }
                    before.mapIndexed { index, same ->
                        // Its illustrations are at the old address, which goes. They are stored again at the new one.
                        ChapterChange(same.firstOrNull(), urls[index], index + 1f, parsed.chapters[index], reused = same.isNotEmpty())
                    }
                }
                else -> rowsOfBook(SupportSyncSql(database.openHelper.writableDatabase), novel, rows, parsed).let {
                    left = it.left
                    it.changes
                }
            }
            replaced = writer.write(novel, changes)
            edition?.note(SupportSyncSql(database.openHelper.writableDatabase))
            if (original != null) novelDao.keepOriginal(original.copy(novelId = novel.id))
            novel.id
        }
        writer.clean(replaced)
        // The illustrations under the old chapter URLs have no chapter any more.
        left.forEach { chapterImageStore.deleteChapter(novelId, it) }
        if (keyed == LocalBookFormat.EPUB) {
            // The book is committed. A missing marker only makes BookTextUpdater check it again.
            try {
                files.markCurrentText(url)
            } catch (failure: java.io.IOException) {
                Log.w("BookImporter", "Could not mark the imported text as current", failure)
            }
        }

        return BookImportResult(novelId, parsed.title, alreadyInLibrary)
    }
}
