package io.grimoire.app.data.sync

import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.reading.sync.BookFileBlockedException
import io.grimoire.reading.sync.BookFileMismatchException
import io.grimoire.reading.sync.BookFileRefusal
import io.grimoire.reading.sync.BookFileTooLargeException
import io.grimoire.reading.sync.BookLockerException
import io.grimoire.reading.sync.BookLockerRemote
import io.grimoire.reading.sync.BookLockerUnavailableException
import io.grimoire.reading.sync.BookNotFoundException
import io.grimoire.reading.sync.BookStorageExceededException
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.NovelFile
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncSqlDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** Why a book's file is not in the Book Locker, or could not come from it. */
enum class BookFileProblem {
    /** Larger than the Book Locker takes (100 MB). */
    TOO_LARGE,

    /** The account's Book Locker is full. */
    STORAGE_FULL,

    /** Removed under a takedown notice: it cannot be stored again. */
    BLOCKED,

    /** The service has no Book Locker storage now. */
    UNAVAILABLE,

    /** The Book Locker has no file for the book any more. */
    NOT_FOUND,

    /** The bytes were not the book's file. Nothing was kept. */
    DAMAGED,

    /** The network or the service failed: it is tried again later. */
    FAILED,
}

/** What one imported book's file is doing on this device. */
sealed interface BookTransfer {
    data object Uploading : BookTransfer

    data object Downloading : BookTransfer

    data class Failed(val problem: BookFileProblem, val upload: Boolean) : BookTransfer
}

/** Account Book Locker storage usage reported by the service, in bytes. */
data class BookLockerUsage(val usedBytes: Long, val limitBytes: Long)

/** Account-scoped Book Locker availability and storage usage as last reported by the service. */
data class AccountBookLocker(
    val account: String,
    val enabled: Boolean,
    val usage: BookLockerUsage?,
)

/** One imported book's file as this device sees it: here, in the Book Locker, or both. */
data class BookFileView(
    /** The original is on this device. */
    val local: Boolean,
    /** The Book Locker holds the file sync knows for the book. */
    val inCloud: Boolean,
    /** Sync is on, so the file can move. */
    val syncing: Boolean,
    val transfer: BookTransfer? = null,
    /** Removed from the cloud, here or elsewhere: it stays on this device until a person uploads it again. */
    val keptLocal: Boolean = false,
    /** The account's Book Locker takes files: true or false once the service said, null before. */
    val lockerEnabled: Boolean? = null,
    /** Latest account storage usage reported by the service, if known. */
    val storageUsage: BookLockerUsage? = null,
) {
    /** The book came from sync and its file is not here yet: it can be downloaded. */
    val cloudOnly get() = !local && inCloud
}

/**
 * Hooks the Book Locker into each sync. [SyncRunner] calls [synced] with every sync's
 * report, then [upload]; when that queued any file, it syncs once more so the service
 * keeps the files at once.
 */
interface SyncedBookFiles {
    /** What a sync's answer said of files the service refused. */
    suspend fun synced(report: SyncReport)

    /** Uploads the files that wait, and queues each with [queue]. True when any was queued. */
    suspend fun upload(session: SyncSession, queue: suspend (SyncEdit) -> Unit): Boolean

    /** Clears in-memory state when signing out or switching accounts. */
    fun reset() {}
}

/**
 * Imported books (EPUB and TXT files keyed by their SHA-256) in the Book Locker.
 *
 * - **Upload**, after a sync: each imported book in the library that the service holds
 *   without a file, whose original is here, goes up once, then a `putNovel` with its
 *   file is queued so the service keeps it. Nothing goes when the account's locker is off.
 *   A file that fails waits; nothing it does holds back the library's sync.
 * - **Download**, when asked ([download]): the file of a book that came from sync goes to
 *   its place among the originals only once its size and hash check, then
 *   [imported] makes the book readable from it.
 * - **Remove from cloud** ([removeFromCloud]): the Book Locker's copy goes. The copy here
 *   and the novel stay, and so does every other device's copy. `book_locker_files`
 *   remembers, per account, which books this device saw with a file in the cloud. A device
 *   that removed the file, or that saw it in the cloud and then without it, marks it kept
 *   local and does not upload it again until a person asks ([uploadAgain]). The service
 *   keeps no mark of a removal (removing only clears the record's file), so a device that
 *   never saw the file in the cloud, such as a new install, cannot tell a removed file
 *   from one never uploaded, and uploads its copy.
 *
 * [original] finds the original of a book here, and [place] says where one goes.
 */
class BookLockerSync(
    private val database: SyncSqlDatabase,
    private val lockerFor: (SyncSession) -> BookLockerRemote,
    private val original: (novelUrl: String) -> File?,
    private val place: (novelUrl: String) -> File?,
    private val imported: suspend (novelUrl: String, fileName: String?) -> Result<*>,
    /** The session of the running sync, or null when sync is off. */
    private val session: () -> SyncSession?,
    /** Asks for a sync, after something changed the service's records. */
    private val changed: () -> Unit = {},
    /** A download goes on here when the page it was asked for on is left. */
    private val downloads: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : SyncedBookFiles {
    private val _transfers = MutableStateFlow<Map<String, BookTransfer>>(emptyMap())

    /** What each imported book's file is doing now, by novel URL. */
    val transfers: StateFlow<Map<String, BookTransfer>> = _transfers.asStateFlow()

    private val _version = MutableStateFlow(0L)

    /** Moves on whenever what [view] says may have changed. */
    val version: StateFlow<Long> = _version.asStateFlow()

    private val _accountStorage = MutableStateFlow<AccountBookLocker?>(null)

    /** Latest Book Locker availability and usage for the signed-in account, or null before known. */
    val accountStorage: StateFlow<AccountBookLocker?> = _accountStorage.asStateFlow()

    private val statusRefreshLock = Mutex()

    private fun touched() = _version.update { it + 1 }

    /** Whether the account's Book Locker took files when last asked; null before it was. */
    @Volatile private var enabled: Boolean? = null

    /** Latest storage usage reported by `GET /v1/account` or a storage-exceeded response. */
    @Volatile private var storageUsage: BookLockerUsage? = null

    /** Latched when an upload or push fails with storage full so subsequent syncs don't hammer `/v1/books/upload`. */
    @Volatile private var storageFull: Boolean = false

    /** The account this in-memory state belongs to. */
    @Volatile private var lastAccount: String? = null

    /** Set after [upload] queues files so [synced] refreshes storage once the push commits. */
    @Volatile private var refreshAfterSync: Boolean = false

    /** Fingerprint of `sync_novels` Book Locker files at the last status check, to spot remote changes. */
    @Volatile private var lastFilesFingerprint: String? = null

    /** Incremented on every [reset] so in-flight network responses from a prior session are discarded. */
    private val resetGeneration = AtomicLong(0L)

    override fun reset() {
        resetGeneration.incrementAndGet()
        // What still comes is of the account that was left.
        downloads.coroutineContext.cancelChildren()
        _transfers.value = emptyMap()
        _accountStorage.value = null
        enabled = null
        storageUsage = null
        storageFull = false
        lastAccount = null
        refreshAfterSync = false
        lastFilesFingerprint = null
        touched()
    }

    private fun isStillCurrent(accountId: String, generation: Long): Boolean =
        resetGeneration.get() == generation && session()?.accountId == accountId

    private fun recordStatus(account: String, status: io.grimoire.reading.sync.BookLockerStatus) {
        val used = status.bookBytes
        val limit = status.bookStorageLimitBytes
        val usage = if (status.enabled && used != null && limit != null && used >= 0 && limit > 0) {
            BookLockerUsage(used, limit)
        } else {
            null
        }
        if (enabled != status.enabled) {
            enabled = status.enabled
            touched()
        }
        if (usage != null) {
            updateUsage(usage.usedBytes, usage.limitBytes, account)
        } else {
            if (!status.enabled && storageUsage != null) {
                storageUsage = null
                touched()
            }
            val next = AccountBookLocker(account, status.enabled, null)
            if (_accountStorage.value != next) _accountStorage.value = next
        }
    }

    private fun updateUsage(usedBytes: Long?, limitBytes: Long?, account: String? = lastAccount ?: session()?.accountId) {
        if (usedBytes != null && limitBytes != null && usedBytes >= 0 && limitBytes > 0) {
            val next = BookLockerUsage(usedBytes, limitBytes)
            if (storageUsage != next) {
                storageUsage = next
                touched()
            }
            if (account != null) {
                val accountNext = AccountBookLocker(account, enabled = true, usage = next)
                if (_accountStorage.value != accountNext) _accountStorage.value = accountNext
            }
        }
    }

    /**
     * Fetches the current Book Locker status (`GET /v1/account`) for the active session.
     * Offline or failed requests leave the last known [accountStorage] untouched, never writing 0.
     */
    suspend fun refreshStatus(): Boolean = statusRefreshLock.withLock {
        val running = session() ?: return@withLock false
        if (lastAccount != null && lastAccount != running.accountId) reset()
        val generation = resetGeneration.get()
        val status = try {
            withContext(Dispatchers.IO) { lockerFor(running).status() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return@withLock false
        }
        // Discard responses whose session ended or changed while the HTTP call was in flight.
        if (!isStillCurrent(running.accountId, generation)) return@withLock false
        lastAccount = running.accountId
        lastFilesFingerprint = runCatching { cloudFilesFingerprint() }.getOrNull()
        refreshAfterSync = false
        recordStatus(running.accountId, status)
        true
    }

    private suspend fun cloudFilesFingerprint(): String = database.transaction { sql ->
        sql.query(
            "SELECT id, fileSha256, fileSize FROM sync_novels WHERE sourceId = ? AND fileSha256 IS NOT NULL ORDER BY id",
            listOf(LocalBooks.SOURCE_ID),
        ) { "${it.text(0)}:${it.text(1)}:${it.long(2)}" }.joinToString("|")
    }

    private fun set(novelUrl: String, transfer: BookTransfer?) {
        _transfers.update { if (transfer == null) it - novelUrl else it + (novelUrl to transfer) }
        touched()
    }

    /** What sync and this device know of the file of the book at [novelUrl]. Null for a book with no file to sync. */
    suspend fun view(novelUrl: String): BookFileView? {
        val key = LocalBooks.parse(novelUrl) ?: return null
        val account = session()?.accountId
        val (cloud, kept) = database.transaction { sql ->
            sql.execute(TABLE)
            val record = sql.query("SELECT fileSha256 FROM sync_novels WHERE id = ?", listOf(key.novelId)) { it.text(0) }
            // Seen in the cloud and without a file now, it left: the next upload notes that, and a fetch does not.
            val kept = account != null && sql.query(
                "SELECT state FROM book_locker_files WHERE account = ? AND url = ?", listOf(account, novelUrl),
            ) { it.text(0) }.any { it == KEPT_LOCAL || record.isNotEmpty() }
            record.firstOrNull() to kept
        }
        val sameAccount = account != null && account == lastAccount
        return BookFileView(
            local = original(novelUrl) != null,
            inCloud = cloud == key.sha256,
            syncing = account != null,
            transfer = _transfers.value[novelUrl],
            keptLocal = kept && cloud == null,
            lockerEnabled = if (sameAccount) enabled else null,
            storageUsage = if (sameAccount) storageUsage else null,
        )
    }

    override suspend fun synced(report: SyncReport) {
        if (report.fileRefusals.isNotEmpty()) {
            for (refusal in report.fileRefusals) {
                val problem = when (refusal.reason) {
                    BookFileRefusal.Reason.STORAGE_EXCEEDED -> {
                        storageFull = true
                        BookFileProblem.STORAGE_FULL
                    }
                    BookFileRefusal.Reason.FILE_BLOCKED -> BookFileProblem.BLOCKED
                    BookFileRefusal.Reason.LOCKER_UNAVAILABLE -> BookFileProblem.UNAVAILABLE
                    BookFileRefusal.Reason.INVALID_FILE -> BookFileProblem.DAMAGED
                    BookFileRefusal.Reason.FILE_MISSING, BookFileRefusal.Reason.OTHER -> BookFileProblem.FAILED
                }
                set(refusal.file.novelUrl, BookTransfer.Failed(problem, upload = true))
            }
        } else if (report.pulled > 0 || report.pushed > 0) {
            touched()
        }
        // Refresh storage right after an upload commits or when a pull changed cloud files; never poll on idle syncs.
        if (refreshAfterSync) {
            refreshStatus()
        } else if (report.pulled > 0) {
            val fingerprint = runCatching { cloudFilesFingerprint() }.getOrNull()
            if (fingerprint != null) {
                val previous = lastFilesFingerprint
                lastFilesFingerprint = fingerprint
                if (previous != null && previous != fingerprint) {
                    refreshStatus()
                }
            }
        }
    }

    /** A book that waits for its upload, as sync and this device have it. */
    private class Waiting(val novelUrl: String, val title: String?)

    override suspend fun upload(session: SyncSession, queue: suspend (SyncEdit) -> Unit): Boolean {
        if (lastAccount != null && lastAccount != session.accountId) reset()
        val generation = resetGeneration.get()
        val waiting = waiting(session.accountId).filter { book ->
            // What failed waits for a person, or for the next start of the app, before it is tried again.
            val transfer = _transfers.value[book.novelUrl]
            (transfer !is BookTransfer.Failed || !transfer.upload) && original(book.novelUrl) != null
        }
        if (waiting.isEmpty()) return false
        val locker = lockerFor(session)
        val status = try {
            locker.status()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        }
        if (!isStillCurrent(session.accountId, generation)) return false
        lastAccount = session.accountId
        recordStatus(session.accountId, status)
        // The account's locker is off: nothing goes, and nothing is wrong with the books.
        if (!status.enabled) return false
        if (storageFull) {
            val knownUsage = status.bookBytes != null && status.bookStorageLimitBytes != null
            val hasRoom = knownUsage && waiting.any { book ->
                val size = original(book.novelUrl)?.length() ?: 0L
                size in 1..LocalBooks.MAX_FILE_SIZE && status.fits(size)
            }
            if (!hasRoom) return false
            storageFull = false
        }
        var queued = false
        for (book in waiting) {
            if (!isStillCurrent(session.accountId, generation)) break
            val file = original(book.novelUrl) ?: continue
            val size = file.length()
            val novelFile = LocalBooks.file(book.novelUrl, size, uploadName(book.title, book.novelUrl))
            if (novelFile == null) {
                set(book.novelUrl, BookTransfer.Failed(BookFileProblem.TOO_LARGE, upload = true))
                continue
            }
            set(book.novelUrl, BookTransfer.Uploading)
            val outcome = transfer(upload = true, accountId = session.accountId, generation = generation) {
                // The name is the hash: a file that changed here is not the book's any more, and is not sent.
                if (LocalBooks.sha256(file) != novelFile.sha256) throw BookFileMismatchException("The original here changed")
                // Ask the locker directly: if it already holds these bytes, prepareUpload returns exists even at quota;
                // otherwise the service returns 402 before any file bytes are uploaded.
                locker.upload(novelFile) { file.inputStream() }
            }
            if (!isStillCurrent(session.accountId, generation)) break
            when (outcome) {
                null -> {
                    queue(SyncEdit.PutNovel(LocalBooks.parse(book.novelUrl)!!.novelId, LocalBooks.SOURCE_ID, book.novelUrl, file = novelFile))
                    queued = true
                    // Kept once the service answers the push that follows.
                    set(book.novelUrl, null)
                }
                else -> {
                    if (outcome.problem == BookFileProblem.STORAGE_FULL) {
                        storageFull = true
                    }
                    set(book.novelUrl, outcome)
                    // The locker or the network is down: the rest would fail the same way.
                    if (outcome.problem in STOPPING) break
                }
            }
        }
        if (queued) refreshAfterSync = true
        return queued
    }

    /**
     * Imported books in the library that the service holds with no file, and no file queued
     * for, but those whose file left the cloud. It first notes which books have a file in
     * the cloud, and which had one and have none now.
     */
    private suspend fun waiting(account: String): List<Waiting> {
        val rows = database.transaction { sql ->
            sql.execute(TABLE)
            val local = LocalBooks.SOURCE_ID
            sql.execute(
                "INSERT OR REPLACE INTO book_locker_files (account, url, state) SELECT ?, url, '$IN_CLOUD' FROM sync_novels " +
                    "WHERE sourceId = $local AND fileSha256 IS NOT NULL",
                listOf(account),
            )
            sql.execute(
                "UPDATE book_locker_files SET state = '$KEPT_LOCAL' WHERE account = ? AND state = '$IN_CLOUD' AND url IN " +
                    "(SELECT url FROM sync_novels WHERE sourceId = $local AND fileSha256 IS NULL)",
                listOf(account),
            )
            sql.query(
                "SELECT n.url, n.title FROM novels n JOIN sync_novels s ON s.sourceId = $local AND s.url = n.url " +
                    "WHERE n.favorite = 1 AND n.sourceId = $LOCAL_SOURCE_ID AND s.inLibrary = 1 AND s.fileSha256 IS NULL " +
                    "AND NOT EXISTS (SELECT 1 FROM book_locker_files k WHERE k.account = ? AND k.url = n.url AND k.state = '$KEPT_LOCAL') " +
                    "ORDER BY n.id",
                listOf(account),
            ) { Waiting(it.text(0)!!, it.text(1)) }
        }.filter { LocalBooks.parse(it.novelUrl) != null }
        if (rows.isEmpty()) return rows
        return SqlSyncStore(database).transaction {
            rows.filter { book ->
                val ref = RecordRef(RecordKind.NOVEL, LocalBooks.parse(book.novelUrl)!!.novelId)
                queuedFor(ref, 0).none { (it.edit as? SyncEdit.PutNovel)?.file != null }
            }
        }
    }

    /**
     * Downloads the file of the book at [novelUrl] from the Book Locker and makes the book
     * readable from it. False, with the reason in [transfers], when it could not. It goes on
     * when the caller is cancelled.
     */
    suspend fun download(novelUrl: String): Boolean = downloads.async { fetch(novelUrl) }.await()

    private suspend fun fetch(novelUrl: String): Boolean {
        val key = LocalBooks.parse(novelUrl) ?: return false
        val running = session() ?: return false
        val target = place(novelUrl) ?: return false
        // Of two that come at once, one begins.
        if (_transfers.getAndUpdate { it + (novelUrl to BookTransfer.Downloading) }[novelUrl] == BookTransfer.Downloading) return false
        touched()
        val expected = database.transaction { sql ->
            sql.query(
                "SELECT fileSha256, fileSize, fileFormat, fileMediaType, fileName FROM sync_novels WHERE id = ?", listOf(key.novelId),
            ) { row -> row.text(0)?.let { runCatching { NovelFile(it, row.long(1)!!, row.text(2)!!, row.text(3)!!, row.text(4)) }.getOrNull() } }
                .firstOrNull()
        }
        val hadFile = target.isFile
        var name: String? = expected?.fileName
        val generation = resetGeneration.get()
        val outcome = try {
            transfer(upload = false, accountId = running.accountId, generation = generation) {
                name = lockerFor(running).download(key.novelId, target, expected?.takeIf { it.sha256 == key.sha256 }).fileName
                imported(novelUrl, name).getOrThrow()
            }
        } catch (cancelled: CancellationException) {
            // Do not leave a newly downloaded file behind when importing it was cancelled.
            if (!hadFile && target.isFile) target.delete()
            set(novelUrl, null)
            throw cancelled
        }
        if (outcome != null && !hadFile && target.isFile) {
            // Keep the book cloud-only if importing the downloaded file failed so the user can retry.
            target.delete()
        }
        set(novelUrl, outcome)
        return outcome == null
    }

    /** Deletes the Book Locker's copy of the book at [novelUrl]. The copy here stays. */
    suspend fun removeFromCloud(novelUrl: String): Boolean {
        val key = LocalBooks.parse(novelUrl) ?: return false
        val running = session() ?: return false
        val generation = resetGeneration.get()
        var remainingBytes: Long? = null
        val outcome = transfer(upload = false, accountId = running.accountId, generation = generation) {
            remainingBytes = lockerFor(running).deleteFile(key.novelId).bookBytes
        }
        if (!isStillCurrent(running.accountId, generation)) return false
        // Gone already is what was asked for.
        val done = outcome == null || outcome.problem == BookFileProblem.NOT_FOUND
        if (done) {
            storageFull = false
            remainingBytes?.let { bytes -> storageUsage?.let { updateUsage(bytes, it.limitBytes, running.accountId) } }
            // It stays out of the cloud until a person asks again: the next sync would upload it.
            database.transaction { sql ->
                sql.execute(TABLE)
                sql.execute(
                    "INSERT OR REPLACE INTO book_locker_files (account, url, state) VALUES (?, ?, '$KEPT_LOCAL')",
                    listOf(running.accountId, novelUrl),
                )
            }
            changed()
        }
        set(novelUrl, if (done) null else outcome)
        return done
    }

    /** Lets the file of the book at [novelUrl] go up in the next sync: after a failure, or after it left the cloud. */
    suspend fun uploadAgain(novelUrl: String) {
        storageFull = false
        session()?.accountId?.let { account ->
            database.transaction { sql ->
                sql.execute(TABLE)
                sql.execute("DELETE FROM book_locker_files WHERE account = ? AND url = ?", listOf(account, novelUrl))
            }
        }
        set(novelUrl, null)
        changed()
    }

    /** Runs [block], and says what went wrong in it, or null when nothing did. */
    private suspend fun transfer(
        upload: Boolean,
        accountId: String,
        generation: Long,
        block: suspend () -> Unit,
    ): BookTransfer.Failed? {
        val problem = try {
            block()
            return null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: BookFileTooLargeException) {
            BookFileProblem.TOO_LARGE
        } catch (full: BookStorageExceededException) {
            if (isStillCurrent(accountId, generation)) {
                lastAccount = accountId
                updateUsage(full.bookBytes, full.bookStorageLimitBytes, accountId)
            }
            BookFileProblem.STORAGE_FULL
        } catch (_: BookFileBlockedException) {
            BookFileProblem.BLOCKED
        } catch (_: BookLockerUnavailableException) {
            BookFileProblem.UNAVAILABLE
        } catch (_: BookNotFoundException) {
            BookFileProblem.NOT_FOUND
        } catch (_: BookFileMismatchException) {
            BookFileProblem.DAMAGED
        } catch (_: BookLockerException) {
            BookFileProblem.FAILED
        } catch (_: SyncRemoteException) {
            BookFileProblem.FAILED
        } catch (_: Exception) {
            BookFileProblem.FAILED
        }
        return BookTransfer.Failed(problem, upload)
    }

    internal companion object {
        /**
         * The name a book's file goes up with: its title and the format's extension. A path
         * separator in a title ("Fate/Zero") is part of the title, not a folder.
         */
        fun uploadName(title: String?, novelUrl: String): String? {
            val format = LocalBooks.parse(novelUrl)?.format ?: return null
            val name = title?.replace('/', '-')?.replace('\\', '-')?.trim()?.ifEmpty { null } ?: return null
            return LocalBooks.fileName("$name.${format.wire}")
        }

        /**
         * Per account, books whose file the Book Locker held ([IN_CLOUD]), and those whose file
         * left it ([KEPT_LOCAL]). Not a table of Room's, nor of sync's: made when first needed.
         */
        private const val TABLE = "CREATE TABLE IF NOT EXISTS book_locker_files (account TEXT NOT NULL, url TEXT NOT NULL, " +
            "state TEXT NOT NULL, PRIMARY KEY (account, url))"
        private const val IN_CLOUD = "cloud"
        private const val KEPT_LOCAL = "local"

        /** A problem of the locker or the network, not of one file. */
        private val STOPPING = setOf(BookFileProblem.STORAGE_FULL, BookFileProblem.UNAVAILABLE, BookFileProblem.FAILED)
    }
}
