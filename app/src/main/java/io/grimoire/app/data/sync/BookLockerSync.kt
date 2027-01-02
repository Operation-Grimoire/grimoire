package io.grimoire.app.data.sync

import io.grimoire.app.data.book.BookImportFailure
import io.grimoire.app.data.book.BookNotWantedException
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.book.bookImportFailure
import io.grimoire.app.data.book.newSourceFile
import io.grimoire.app.data.book.repairFailure
import io.grimoire.reading.sync.BookFetchResult
import io.grimoire.reading.sync.BookFetchRule
import io.grimoire.reading.sync.BookNotWrittenException
import io.grimoire.reading.sync.BookRest
import io.grimoire.reading.sync.BookFileChangedException
import io.grimoire.reading.sync.BookTransferException
import io.grimoire.reading.sync.SyncFeatures
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.BookFileBlockedException
import io.grimoire.reading.sync.BookFileMismatchException
import io.grimoire.reading.sync.BookFileRefusal
import io.grimoire.reading.sync.BookFileTooLargeException
import io.grimoire.reading.sync.BookLockerRemote
import io.grimoire.reading.sync.BookLockerUnavailableException
import io.grimoire.reading.sync.BookNotFoundException
import io.grimoire.reading.sync.BookStorageExceededException
import io.grimoire.reading.sync.SyncPause
import io.grimoire.reading.sync.DeletedBookFile
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.NovelFile
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.SourceFileConsent
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.WantedBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
enum class BookFileProblem(val pause: SyncPause? = null) {
    PLAN_ENDED(SyncPause.PLAN_ENDED),
    DEVICE(SyncPause.DEVICE),
    PAUSED(SyncPause.UNKNOWN),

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

    /** The book's file, but no EPUB that can be read. */
    UNREADABLE,

    /** An EPUB without any text. */
    NO_TEXT,

    /** The network or the service failed: it is tried again later. */
    FAILED,

    /** Deleting a download did not work, for a reason on this device. */
    NOT_DELETED;

    companion object {
        fun paused(reason: SyncPause) = entries.first { it.pause == reason }
    }
}

/** What one book's file is doing on this device. */
sealed interface BookTransfer {
    data object Uploading : BookTransfer

    data object Downloading : BookTransfer

    data class Failed(val problem: BookFileProblem, val upload: Boolean) : BookTransfer
}

/** Account Book Locker storage usage reported by the service, in bytes. */
data class BookLockerUsage(
    val usedBytes: Long,
    val limitBytes: Long,
    val trial: Boolean = false,
    val trialEndsAt: String? = null,
)

/** Account-scoped Book Locker availability and storage usage as last reported by the service. */
data class AccountBookLocker(
    val account: String,
    val enabled: Boolean,
    val usage: BookLockerUsage?,
    val paused: Boolean = false,
)

/** One book's file as this device sees it: here, in the Book Locker, or both. */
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
    val source: Boolean = false,
    val localHash: String? = null,
    val cloudHash: String? = null,
    val account: String? = null,
    val canUpload: Boolean = true,
    val resumeNumber: Double? = null,
    val resumeTitle: String? = null,
    val uploadPending: Boolean = false,
    val hasResume: Boolean = false,
    /** The download began by itself: a tap takes it over. */
    val byItself: Boolean = false,
    /** The account's whole library is here. Before that, a file can still be missing from the book's record. */
    val libraryKnown: Boolean = false,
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

    /** Which of [edits] may carry their file now. The same check protects the object and the edit that keeps it. */
    suspend fun sourceFileConsent(account: String, edits: List<SyncEdit.PutNovel>) = SourceFileConsent(emptySet())

    /** Clears in-memory state when signing out or switching accounts. */
    fun reset() {}
}

/**
 * Imported books and chosen source EPUBs in the Book Locker.
 *
 * - **Upload**, after a sync: each imported book in the library that the service holds
 *   without a file, whose original is here, goes up once, then a `putNovel` with its
 *   file is queued so the service keeps it. Nothing goes when the account's locker is off.
 *   A file that fails waits; nothing it does holds back the library's sync.
 * - **Download**, when asked ([download]) or by itself ([fetchByItself], see [LockerDownloads]): the file of a book that came from sync goes to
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
    private val original: (key: String) -> File?,
    private val place: (key: String) -> File?,
    private val imported: suspend (novelUrl: String, fileName: String?) -> Result<*>,
    /** The session of the running sync, or null when sync is off. */
    private val session: () -> SyncSession?,
    /** Asks for a sync, after something changed the service's records. */
    private val changed: () -> Unit = {},
    /** A download goes on here when the page it was asked for on is left. */
    private val downloads: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val sourceImported: suspend (Long, String, File, String) -> Result<*> = { _, _, _, _ -> error("No importer") },
    private val unlocked: () -> Boolean = { false },
    private val signedInAccount: () -> String? = { session()?.accountId },
    /** Shared with the picker. [imported] runs with this lock already held. */
    private val fileChanges: Mutex = Mutex(),
    /** As [imported] and [sourceImported], for a download that began by itself. It asks [Unasked.isWanted] where it writes. */
    private val importedByItself: suspend (Long, String, File, NovelFile, (SyncSql) -> Boolean) -> Result<*> = { _, _, _, _, _ -> error("No importer") },
) : SyncedBookFiles {
    private val _transfers = MutableStateFlow<Map<String, BookTransfer>>(emptyMap())

    /** Transfers by import URL or source novel sync id, so identical addresses never collide. */
    val transfers: StateFlow<Map<String, BookTransfer>> = _transfers.asStateFlow()

    private val _version = MutableStateFlow(0L)

    /** Moves on whenever what [view] says may have changed. */
    val version: StateFlow<Long> = _version.asStateFlow()

    private val _accountStorage = MutableStateFlow<AccountBookLocker?>(null)

    /** Latest Book Locker availability and usage for the signed-in account, or null before known. */
    val accountStorage: StateFlow<AccountBookLocker?> = _accountStorage.asStateFlow()

    private val statusRefreshLock = Mutex()
    private val cloudRemovalLock = Mutex()

    private fun touched() = _version.update { it + 1 }

    /** Why a book did not come by itself was noted after its transfer had ended: its page reads that now. */
    internal fun fetchFailed() = touched()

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
        // A refusal belongs to the old allowance. Even a full new plan can link bytes it already holds.
        val previous = storageUsage
        val renewed = _accountStorage.value?.paused == true && limit != null && limit > 0
        val changed = previous != null && (
            previous.trial != status.trial ||
                previous.trialEndsAt != status.trialEndsAt ||
                limit != null && previous.limitBytes != limit
            )
        if (limit == 0L || renewed || changed) {
            storageFull = false
            val before = _transfers.getAndUpdate { transfers ->
                transfers.filterValues { it !is BookTransfer.Failed || it.problem != BookFileProblem.STORAGE_FULL }
            }
            if (before.values.any { it is BookTransfer.Failed && it.problem == BookFileProblem.STORAGE_FULL }) touched()
        }
        val usage = if (status.enabled && used != null && limit != null && used >= 0 && limit > 0) {
            BookLockerUsage(used, limit)
        } else {
            null
        }
        if (enabled != (status.enabled && limit != 0L)) {
            enabled = status.enabled && limit != 0L
            touched()
        }
        if (usage != null) {
            updateUsage(usage.usedBytes, usage.limitBytes, account, status.trial, status.trialEndsAt)
        } else {
            if (storageUsage != null) {
                storageUsage = null
                touched()
            }
            val next = AccountBookLocker(account, status.enabled && limit != 0L, null, paused = limit == 0L)
            if (_accountStorage.value != next) _accountStorage.value = next
        }
    }

    private fun updateUsage(
        usedBytes: Long?,
        limitBytes: Long?,
        account: String? = lastAccount ?: session()?.accountId,
        trial: Boolean = _accountStorage.value?.takeIf { it.account == account }?.usage?.trial == true,
        trialEndsAt: String? = _accountStorage.value?.takeIf { it.account == account }?.usage?.trialEndsAt,
    ) {
        if (usedBytes != null && limitBytes != null && usedBytes >= 0 && limitBytes > 0) {
            val next = BookLockerUsage(usedBytes, limitBytes, trial, trialEndsAt.takeIf { trial })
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
            "SELECT id, fileSha256, fileSize FROM sync_novels WHERE fileSha256 IS NOT NULL ORDER BY id",
        ) { "${it.text(0)}:${it.text(1)}:${it.long(2)}" }.joinToString("|")
    }

    private fun set(novelUrl: String, transfer: BookTransfer?) {
        _transfers.update { if (transfer == null) it - novelUrl else it + (novelUrl to transfer) }
        touched()
    }

    /** Whether the service takes the files of source books of [account]. It may say so with any sync, see [version]. */
    internal suspend fun takesSourceBooks(account: String): Boolean = features(account).sourceBookFiles

    private suspend fun features(account: String?): SyncFeatures = SqlSyncStore(database).transaction {
        state()?.takeIf { it.account == account }?.features ?: SyncFeatures()
    }

    /** Re-read after a download, an import or a local deletion, including while signed out. */
    fun localChanged(sourceId: Long, url: String) {
        set(if (sourceId == LOCAL_SOURCE_ID) url else SyncIds.novelId(sourceId, url), null)
        changed()
    }

    /** A missing file changes the card without changing any rows or needing a sync. */
    internal fun repairFailed(failure: BookImportFailure) {
        if (failure == BookImportFailure.MISSING_ORIGINAL) touched()
    }

    /** Snapshot the choice when the extension download starts. Do not enroll a signed-out device. */
    fun uploadOwner(): String? {
        val account = signedInAccount() ?: return null
        val locker = accountStorage.value
        // A zero allowance pauses transfers, not the choice made for this download.
        return account.takeUnless { locker?.account == account && !locker.enabled && !locker.paused }
    }

    suspend fun view(novelUrl: String, sourceId: Long = LOCAL_SOURCE_ID): BookFileView? {
        val source = sourceId != LOCAL_SOURCE_ID
        val key = if (source) null else LocalBooks.parse(novelUrl) ?: return null
        val id = key?.novelId ?: SyncIds.novelId(sourceId, novelUrl)
        val account = session()?.accountId
        val flags = if (source) features(account) else SyncFeatures()
        return database.transaction { sql ->
            sql.execute(LOCKER_FILES)
            val sameAccount = account != null && account == lastAccount
            val current = !source || account != null && sql.query(
                "SELECT 1 FROM sync_state WHERE account=?", listOf(account),
            ) { true }.isNotEmpty()
            val records = SyncRecords(sql)
            val record = if (current) records.novel(id) else null
            val local = if (source) sourceRow(sql, sourceId, novelUrl) else null
            val reserved = if (account != null) sql.query(
                "SELECT state,deletedThrough FROM book_locker_files WHERE account=? AND novelId=?", listOf(account, id),
            ) { it.text(0) to it.long(1) }.singleOrNull() else null
            val removed = reserved?.first == KEPT_LOCAL
            // A deletion receipt outranks the mirror until a newer attachment arrives.
            val deleted = (reserved?.second ?: 0) >= (record?.seq ?: Long.MAX_VALUE)
            val cloud = record?.file?.takeIf {
                if (source) it.format == "epub" && local?.favorite == true && record.inLibrary && !deleted
                else !deleted && it.sha256 == key?.sha256
            }
            val moving = transfers.value[if (source) id else novelUrl]
            val transfer = moving ?: cloud?.takeIf { account != null && original(if (source) local?.file.orEmpty() else novelUrl) == null }
                ?.let { LockerMarks.problem(sql, id, it.sha256) }?.let { BookTransfer.Failed(it, upload = false) }
            if (source && (local == null || local.hidden && !unlocked() ||
                    local.hash == null && cloud == null && record?.file == null && transfer == null)) return@transaction null
            val hash = local?.hash ?: key?.sha256
            val here = hash != null && original(if (source) checkNotNull(local?.file) else novelUrl) != null
            val kept = source || removed || reserved?.first == IN_CLOUD && record != null
            // A local import can be waiting even before its first push reaches the service.
            // A download also needs this account's explicit upload choice.
            val uploadPending = when {
                account == null || !here || (record?.file != null && !deleted) || removed || reserved?.first == IN_CLOUD -> false
                source -> local?.favorite == true && local.owner == account && flags.sourceBookFiles
                else -> sql.query(
                    "SELECT 1 FROM novels WHERE sourceId=? AND url=? AND favorite=1",
                    listOf(LOCAL_SOURCE_ID, novelUrl),
                ) { true }.isNotEmpty()
            }
            val resume = if (cloud != null && !here) records.resume(id) else null
            val chapter = resume?.let { records.chapterState(it.chapterId) }
            // No complete chapter list yet. A finished opening may advance or wrap,
            // so it can be named only if Continue would stay on the opening itself. What another edition
            // calls it is no number of a chapter here.
            val known = (resume == null || !isOfAnother(sql, sourceId, novelUrl, resume)) && (chapter?.read != true || io.grimoire.reading.place.ContinueRule.isBeingReread(
                io.grimoire.reading.place.ContinueChapter(true, progress = chapter.progress?.fraction ?: 0.0,
                    firstReadAt = chapter.firstReadAt), resume?.hlc?.wallMillis,
            ))
            BookFileView(
                local = here, inCloud = cloud != null, syncing = account != null,
                transfer = transfer.takeUnless { source && !here && cloud == null },
                keptLocal = kept && cloud == null, lockerEnabled = if (sameAccount) enabled else null,
                storageUsage = if (sameAccount) storageUsage else null, source = source,
                localHash = hash, cloudHash = cloud?.sha256, account = account,
                canUpload = !source || local?.favorite == true && flags.sourceBookFiles && (!sameAccount || enabled != false),
                hasResume = resume != null,
                resumeNumber = (resume?.chapterNumber ?: chapter?.chapterNumber).takeIf { known },
                resumeTitle = (resume?.chapterTitle ?: chapter?.chapterTitle).takeIf { known },
                uploadPending = uploadPending,
                byItself = moving == BookTransfer.Downloading && isByItself(if (source) id else novelUrl),
                libraryKnown = account != null && sql.query(
                    "SELECT 1 FROM sync_state WHERE account=?", listOf(account),
                ) { true }.isNotEmpty() && LockerMarks.isComplete(sql),
            )
        }
    }

    private fun isOfAnother(sql: SyncSql, sourceId: Long, novelUrl: String, resume: SyncRecord.Resume): Boolean =
        sql.query("SELECT id FROM novels WHERE sourceId=? AND url=?", listOf(sourceId, novelUrl)) { it.long(0)!! }.firstOrNull()
            ?.let { novel ->
                val chapters = SourceChapters(sql)
                chapters.here(novel, resume).let { chapters.isOfAnother(novel, it.novelId, it.chapterId, it.chapterTitle, it.hlc) }
            } == true

    /** [file] is the name of the original among the kept ones: with [hash], or with neither. */
    private data class SourceRow(val favorite: Boolean, val hidden: Boolean, val hash: String?, val owner: String?, val file: String?)

    private fun sourceRow(sql: SyncSql, sourceId: Long, url: String): SourceRow? = sql.query(
        "SELECT n.favorite, c.isHidden, f.sha256, f.uploadAccount, f.storedAs FROM novels n " +
            "LEFT JOIN categories c ON c.id=n.categoryId LEFT JOIN novel_files f ON f.novelId=n.id " +
            "WHERE n.sourceId=? AND n.url=?", listOf(sourceId, url),
    ) { SourceRow(it.long(0) == 1L, it.long(1) == 1L, it.text(2), it.text(3), it.text(4)) }.singleOrNull()

    /**
     * A cached file record can outlive a deletion on the website. Ask for a fresh download
     * authorization and recheck the account and record inside the final local transaction.
     * Never send the book, fetch its body or use a different account to prove a copy exists.
     */
    internal fun copyChecks(signedInAs: (String) -> Boolean) = CopyChecks(signedInAs)

    /** What a person has to know before the EPUB of a source leaves this device. */
    internal enum class DeleteWarning {
        /** The service says it has none, or no account ever had this book's file. */
        ONLY_COPY,
        /** The service has a file of this book, but not this one. */
        OTHER_EDITION,
        /** Nobody answered, or what came is no proof. */
        UNKNOWN,
    }

    /** [proof] is there when the Book Locker holds this very file. It is asked once more when the file goes. Else it may hold another one. */
    internal class SourceCopy(val warning: DeleteWarning, val proof: ((SyncSql) -> Boolean)? = null, val holds: String? = null)

    /** What to ask before the EPUB goes, and the other file that the Book Locker [holds] by the answer it gave. */
    internal data class DeleteQuestion(val warning: DeleteWarning, val holds: String? = null)

    /** Whether the Book Locker holds the very file that is here. */
    internal sealed interface HeldCopy {
        /** It does. [proof] is asked once more in the transaction that deletes the file here. */
        class Held(val proof: (SyncSql) -> Boolean) : HeldCopy

        class Refused(val problem: BookFileProblem) : HeldCopy
    }

    /** One status check per sweep, always bound to the same session. */
    internal inner class CopyChecks(private val signedInAs: (String) -> Boolean) {
        private val owner = session()
        val accountId get() = owner?.accountId
        private val generation = resetGeneration.get()
        private var enabled: Boolean? = null

        suspend fun confirm(
            url: String, size: Long, sourceId: Long = LOCAL_SOURCE_ID, originalHash: String? = null,
            requireRemoved: Boolean = true,
        ): ((SyncSql) -> Boolean)? = (ask(url, size, sourceId, originalHash, requireRemoved) as? HeldCopy.Held)?.proof

        /** As [confirm], with the reason when there is no proof. Fails when nobody answers. */
        suspend fun ask(
            url: String, size: Long, sourceId: Long = LOCAL_SOURCE_ID, originalHash: String? = null,
            requireRemoved: Boolean = true,
        ): HeldCopy {
            val unknown = HeldCopy.Refused(BookFileProblem.NOT_DELETED)
            val source = sourceId != LOCAL_SOURCE_ID
            val key = if (source) null else LocalBooks.parse(url) ?: return unknown
            val id = key?.novelId ?: SyncIds.novelId(sourceId, url)
            val hash = key?.sha256 ?: originalHash ?: return unknown
            val running = owner ?: return unknown
            fun revision(sql: SyncSql) = held(sql, running, url, id, sourceId, hash, size, key?.format?.wire ?: "epub", requireRemoved)
            val known = database.transaction { sql ->
                sql.execute(LOCKER_FILES)
                revision(sql)
            } ?: return unknown
            val locker = lockerFor(running)
            if (enabled == null) enabled = locker.status().enabled
            if (enabled != true) return HeldCopy.Refused(BookFileProblem.UNAVAILABLE)
            val copy = locker.prepareDownload(id).file
            if (copy.sha256 != hash || copy.size != size || copy.format != (key?.format?.wire ?: "epub")) {
                return HeldCopy.Refused(BookFileProblem.DAMAGED)
            }
            return HeldCopy.Held { sql -> revision(sql) == known }
        }

        /** The state of the record that names this very file, or null when nothing here says the cloud has it. */
        private fun held(
            sql: SyncSql, running: SyncSession, url: String, id: String, sourceId: Long, hash: String, size: Long,
            format: String, requireRemoved: Boolean,
        ): Long? {
            val source = sourceId != LOCAL_SOURCE_ID
            if (!signedInAs(running.accountId) || !isStillCurrent(running.accountId, generation) || transfers.value[if (source) id else url] != null) return null
            if (source) {
                val row = sourceRow(sql, sourceId, url) ?: return null
                if (row.favorite == requireRemoved || row.hash != hash || row.hidden && !unlocked()) return null
            }
            return sql.query(
                "SELECT n.seq FROM sync_novels n JOIN sync_state s ON s.id = 1 WHERE s.account = ? " +
                    "AND s.fullResync = 0 AND n.id = ? AND n.fileSha256 = ? AND n.fileSize = ? AND n.fileFormat = ? " +
                    "AND NOT EXISTS (SELECT 1 FROM book_locker_files WHERE account = s.account AND novelId = n.id AND (state = '$KEPT_LOCAL' OR deletedThrough >= n.seq))",
                listOf(running.accountId, id, hash, size, format),
            ) { it.long(0) }.singleOrNull()
        }

        /**
         * What the Book Locker has of a source EPUB, by a fresh answer: another device can have sent a file, or
         * removed it, since the last sync. [hash] is null when the file here is not known. Fails when nobody answers.
         */
        suspend fun find(sourceId: Long, url: String, hash: String?, size: Long): SourceCopy {
            require(sourceId != LOCAL_SOURCE_ID)
            val id = SyncIds.novelId(sourceId, url)
            val running = owner ?: return SourceCopy(
                if (database.transaction { sql -> mayBeKept(sql, sourceId, url, id) }) DeleteWarning.UNKNOWN else DeleteWarning.ONLY_COPY,
            )
            if (!signedInAs(running.accountId)) return SourceCopy(DeleteWarning.UNKNOWN)
            fun revision(sql: SyncSql) = hash?.let { held(sql, running, url, id, sourceId, it, size, "epub", requireRemoved = false) }
            val known = database.transaction { sql ->
                sql.execute(LOCKER_FILES)
                revision(sql)
            }
            val locker = lockerFor(running)
            val copy = try {
                locker.prepareDownload(id).file
            } catch (_: BookNotFoundException) {
                return SourceCopy(DeleteWarning.ONLY_COPY)
            }
            if (hash != null && copy.sha256 != hash) return SourceCopy(DeleteWarning.OTHER_EDITION, holds = copy.sha256)
            if (known == null || copy.size != size || copy.format != "epub") return SourceCopy(DeleteWarning.UNKNOWN, holds = copy.sha256)
            if (enabled == null) enabled = locker.status().enabled
            if (enabled != true) return SourceCopy(DeleteWarning.UNKNOWN, holds = copy.sha256)
            return SourceCopy(DeleteWarning.UNKNOWN, proof = { sql -> revision(sql) == known })
        }

        /** Nobody is signed in now. An account that was can still hold the file. */
        private fun mayBeKept(sql: SyncSql, sourceId: Long, url: String, id: String): Boolean {
            sql.execute(LOCKER_FILES)
            return sql.query("SELECT 1 FROM sync_state LIMIT 1") { true }.isNotEmpty() ||
                sql.query("SELECT 1 FROM book_locker_files WHERE novelId = ? AND state != '$KEPT_LOCAL' LIMIT 1", listOf(id)) { true }.isNotEmpty() ||
                sourceRow(sql, sourceId, url)?.owner != null
        }
    }

    override suspend fun synced(report: SyncReport) {
        val account = session()?.accountId ?: return
        val features = features(account)
        if (report.completedPull) {
            // Here, and not where books download: also without the switch a deletion is of the files there are now.
            database.transaction { LockerMarks.settle(it) }
            _transfers.update { transfers ->
                transfers.filterValues { it !is BookTransfer.Failed || it.problem.pause == null }
            }
            touched()
        }
        for (conflict in report.fileConflicts) {
            disarm(account, conflict.novelId, conflict.requested.sha256)
            set(conflict.novelId, null)
        }
        // Stop after the attachment is observed, even if another device supplied the winning edition.
        if (report.pushed > 0 || report.pulled > 0) {
            database.transaction { sql ->
                sql.execute(
                    "UPDATE novel_files SET uploadAccount=NULL WHERE uploadAccount=? AND novelId IN (" +
                        "SELECT n.id FROM novels n JOIN sync_novels s ON s.sourceId=n.sourceId AND s.url=n.url " +
                        "WHERE s.fileSha256 IS NOT NULL AND EXISTS (SELECT 1 FROM sync_state WHERE account=?))",
                    listOf(account, account),
                )
            }
        }
        if (report.fileRefusals.isNotEmpty()) {
            for (refusal in report.fileRefusals) {
                val source = refusal.source
                val key = if (source) refusal.novelId else refusal.file.novelUrl
                // [remember] has decided already. A file that still may go is no failure to show.
                if (source && (!features.sourceBookFiles && refusal.reason == BookFileRefusal.Reason.INVALID_FILE ||
                        armed(account, refusal.novelId, refusal.file.sha256))) {
                    set(key, null)
                    continue
                }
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
                set(key, BookTransfer.Failed(problem, upload = true))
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

    private suspend fun disarm(account: String, id: String, hash: String) = database.transaction { disarm(it, account, id, hash) }

    private suspend fun armed(account: String, id: String, hash: String) = database.transaction { sql ->
        sql.query("SELECT 1 FROM novel_files WHERE uploadAccount=? AND sha256=? AND novelId IN ($ROWS_OF_NOVEL)", listOf(account, hash, id)) { true }
            .isNotEmpty()
    }

    private data class Waiting(
        val sourceId: Long, val novelUrl: String, val id: String, val title: String?,
        val hash: String?, val size: Long?, val name: String?, val storedAs: String?,
    ) {
        val source get() = sourceId != LocalBooks.SOURCE_ID
        val key get() = if (source) id else novelUrl
        val path get() = if (source) checkNotNull(storedAs) else novelUrl
    }

    /** What a source edition is asked about: exactly this file of this novel. */
    private class SourceFile(val source: Long, val url: String, val id: String, val hash: String, val size: Long)

    override suspend fun sourceFileConsent(account: String, edits: List<SyncEdit.PutNovel>): SourceFileConsent =
        consent(account, edits.mapNotNull { edit -> edit.file?.let { SourceFile(edit.sourceId, edit.novelUrl, edit.novelId, it.sha256, it.size) } })

    private suspend fun consent(book: Waiting, account: String) = consent(
        account,
        if (book.hash == null || book.size == null) emptyList()
        else listOf(SourceFile(book.sourceId, book.novelUrl, book.id, book.hash, book.size)),
    )

    private suspend fun eligible(book: Waiting, account: String) =
        !book.source || consent(book, account).let { book.id in it.novelIds && it.holds() }

    /** One look at all [files], so that none was allowed at another time than the rest. The same look says later whether that still holds. */
    private suspend fun consent(account: String, files: List<SourceFile>): SourceFileConsent {
        if (files.isEmpty() || session()?.accountId != account || !features(account).sourceBookFiles) return SourceFileConsent(emptySet())
        val generation = resetGeneration.get()
        val allowed = database.transaction { allowed(it, account, files) }
        return SourceFileConsent(allowed.keys) {
            database.transactionNow { allowed(it, account, files) } == allowed &&
                isStillCurrent(account, generation) && (true !in allowed.values || unlocked())
        }
    }

    /** The ids of those [files] that may go to [account] now, each with whether it takes an open shelf. */
    private fun allowed(sql: SyncSql, account: String, files: List<SourceFile>): Map<String, Boolean> {
        sql.execute(LOCKER_FILES)
        return files.groupBy { it.id }.mapNotNull { (id, asked) ->
            val rows = asked.map { file ->
                sourceRow(sql, file.source, file.url)?.takeIf { row ->
                    row.favorite && row.owner == account && row.hash == file.hash &&
                        (!row.hidden || unlocked()) && row.file?.let(original)?.length() == file.size &&
                        sql.query(
                            "SELECT 1 FROM sync_novels n JOIN sync_state s ON s.id=1 AND s.account=? " +
                                "WHERE n.id=? AND n.inLibrary=1 AND n.fileSha256 IS NULL " +
                                "AND NOT EXISTS (SELECT 1 FROM book_locker_files WHERE account=s.account " +
                                "AND novelId=n.id AND state='$KEPT_LOCAL')", listOf(account, id),
                        ) { true }.isNotEmpty()
                } ?: return@mapNotNull null
            }
            id to rows.any { it.hidden }
        }.toMap()
    }

    override suspend fun upload(session: SyncSession, queue: suspend (SyncEdit) -> Unit): Boolean {
        if (lastAccount != null && lastAccount != session.accountId) reset()
        val generation = resetGeneration.get()
        val candidates = waiting(session.accountId, features(session.accountId).sourceBookFiles).filter { book ->
            // What failed waits for a person, or for the next start of the app, before it is tried again.
            val transfer = _transfers.value[book.key]
            (transfer !is BookTransfer.Failed || !transfer.upload || book.source && transfer.problem == BookFileProblem.FAILED) &&
                original(book.path) != null && eligible(book, session.accountId)
        }
        if (candidates.isEmpty()) return false
        val locker = lockerFor(session)
        val status = try {
            locker.status()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SyncRemoteException) {
            if (failure.pause != null) throw failure
            return false
        } catch (_: Exception) {
            return false
        }
        if (!isStillCurrent(session.accountId, generation)) return false
        lastAccount = session.accountId
        recordStatus(session.accountId, status)
        // A zero allowance is temporary. Keep source upload choices for the next sync.
        // An enabled locker may still have an import's bytes, so check those hashes first.
        val paused = status.bookStorageLimitBytes == 0L
        if (paused && !status.enabled) throw BookStorageExceededException(status.bookBytes, 0L, "Book Locker paused")
        if (!status.enabled) {
            for (book in candidates.filter { it.source }) {
                disarm(session.accountId, book.id, checkNotNull(book.hash))
                set(book.key, BookTransfer.Failed(BookFileProblem.UNAVAILABLE, upload = true))
            }
            return false
        }
        val waiting = if (paused) candidates.filterNot { it.source } else candidates
        if (storageFull && !paused) {
            val knownUsage = status.bookBytes != null && status.bookStorageLimitBytes != null
            val hasRoom = knownUsage && waiting.any { book ->
                val size = original(book.path)?.length() ?: 0L
                size in 1..LocalBooks.MAX_FILE_SIZE && status.fits(size)
            }
            if (!hasRoom) return false
            storageFull = false
        }
        var queued = false
        for (book in waiting) {
            if (!isStillCurrent(session.accountId, generation)) break
            val file = original(book.path) ?: continue
            val size = file.length()
            val novelFile = if (book.source) {
                if (size in 1..LocalBooks.MAX_FILE_SIZE) NovelFile(
                    checkNotNull(book.hash), size, "epub", "application/epub+zip", book.name,
                ) else null
            } else LocalBooks.file(book.novelUrl, size, uploadName(book.title, book.novelUrl))
            if (novelFile == null) {
                if (book.source) disarm(session.accountId, book.id, checkNotNull(book.hash))
                set(book.key, BookTransfer.Failed(BookFileProblem.TOO_LARGE, upload = true))
                continue
            }
            set(book.key, BookTransfer.Uploading)
            var prepared = !book.source
            val outcome = transfer(session.accountId, generation, uploadKey = book.key) {
                // The name is the hash: a file that changed here is not the book's any more, and is not sent.
                if (LocalBooks.sha256(file) != novelFile.sha256) throw BookFileMismatchException("The original here changed")
                // Ask the locker directly: if it already holds these bytes, prepareUpload returns exists even at quota;
                // otherwise the service returns 402 before any file bytes are uploaded.
                if (book.source) {
                    val flags = features(session.accountId)
                    if (!flags.sourceBookFiles || !eligible(book, session.accountId) ||
                        !isStillCurrent(session.accountId, generation)) return@transfer
                    if (book.size != size) throw BookFileMismatchException("The local size changed")
                    prepared = locker.uploadIfAllowed(book.sourceId, book.novelUrl, novelFile, flags, {
                        if (isStillCurrent(session.accountId, generation)) consent(book, session.accountId)
                        else SourceFileConsent(emptySet())
                    }) { file.inputStream() } != null
                } else locker.upload(novelFile) { file.inputStream() }
            }
            if (!isStillCurrent(session.accountId, generation)) break
            when (outcome) {
                null -> {
                    if (prepared && eligible(book, session.accountId)) {
                        queue(SyncEdit.PutNovel(book.id, book.sourceId, book.novelUrl, file = novelFile))
                        queued = true
                    }
                    // Kept once the service answers the push that follows.
                    set(book.key, null)
                }
                else -> {
                    if (outcome.problem == BookFileProblem.STORAGE_FULL) {
                        storageFull = true
                    }
                    if (book.source && outcome.problem != BookFileProblem.FAILED) {
                        disarm(session.accountId, book.id, novelFile.sha256)
                    }
                    set(book.key, outcome)
                    // The locker or the network is down: the rest would fail the same way.
                    if (outcome.problem in STOPPING) break
                }
            }
        }
        if (paused && waiting.size < candidates.size && isStillCurrent(session.accountId, generation)) {
            throw BookStorageExceededException(status.bookBytes, 0L, "Book Locker paused")
        }
        if (queued) refreshAfterSync = true
        return queued
    }

    /** A previously seen cloud file that disappeared is never an instruction to upload it again. */
    private suspend fun waiting(account: String, sources: Boolean): List<Waiting> {
        val rows = database.transaction { sql ->
            migrateLockerFiles(sql)
            val local = LocalBooks.SOURCE_ID
            sql.execute(
                "INSERT OR REPLACE INTO book_locker_files (account, novelId, state) " +
                    "SELECT ?, n.id, '$IN_CLOUD' FROM sync_novels n " +
                    "LEFT JOIN book_locker_files k ON k.account = ? AND k.novelId = n.id " +
                    "WHERE n.fileSha256 IS NOT NULL AND (k.novelId IS NULL OR " +
                    "(k.state IN ('retry', '$KEPT_LOCAL') AND n.seq > k.deletedThrough))",
                listOf(account, account),
            )
            sql.execute(
                "UPDATE book_locker_files SET state = '$KEPT_LOCAL' WHERE account = ? AND state = '$IN_CLOUD' AND novelId IN " +
                    "(SELECT id FROM sync_novels WHERE fileSha256 IS NULL)", listOf(account),
            )
            sql.query(
                "SELECT s.sourceId,n.url,s.id,n.title,f.sha256,f.size,f.fileName,f.storedAs FROM novels n " +
                    "JOIN sync_novels s ON s.sourceId=CASE WHEN n.sourceId=$LOCAL_SOURCE_ID THEN $local ELSE n.sourceId END AND s.url=n.url " +
                    "LEFT JOIN novel_files f ON f.novelId=n.id " +
                    "WHERE n.favorite=1 AND s.inLibrary=1 AND s.fileSha256 IS NULL AND " +
                    "(n.sourceId=$LOCAL_SOURCE_ID OR (?=1 AND f.uploadAccount=?)) " +
                    "AND NOT EXISTS (SELECT 1 FROM book_locker_files k WHERE k.account=? AND k.novelId=s.id AND k.state='$KEPT_LOCAL') " +
                    "ORDER BY n.id", listOf(if (sources) 1 else 0, account, account),
            ) { Waiting(it.long(0)!!, it.text(1)!!, it.text(2)!!, it.text(3), it.text(4), it.long(5), it.text(6), it.text(7)) }
        }.filter { it.source || LocalBooks.parse(it.novelUrl) != null }
        if (rows.isEmpty()) return rows
        return SqlSyncStore(database).transaction {
            rows.filter { book ->
                queuedFor(RecordRef(RecordKind.NOVEL, book.id), 0).none { (it.edit as? SyncEdit.PutNovel)?.file != null }
            }
        }
    }

    /**
     * Downloads a book because a person asked, and goes on when its page is left. One that is on its way by itself
     * is theirs from now on. Bulk library actions use a source sync id or the existing import URL, and note the tap of
     * all their books themselves, before the first: [isNoted].
     */
    suspend fun download(key: String, isNoted: Boolean = false): Boolean {
        val imported = LocalBooks.parse(key)
        if (!isNoted) database.transaction { LockerMarks.byHand(it, imported?.novelId ?: key) }
        takeOver(key)?.await()?.let {
            // Another file took the place of this one meanwhile, and the tap is for the book. An import is its file.
            if (it != BookFetchResult.Skipped || imported != null) return it == BookFetchResult.Fetched
        }
        return downloads.async {
            if (imported != null) fetch(imported.novelId, LocalBooks.SOURCE_ID, key)
            else {
                val record = database.read { SyncRecords(it).novel(key) } ?: return@async BookFetchResult.Skipped
                if (record.sourceId == LocalBooks.SOURCE_ID) return@async BookFetchResult.Skipped
                fetch(key, record.sourceId, record.novelUrl)
            }
        }.await() == BookFetchResult.Fetched
    }

    /** A download nobody asked for. It ends with the worker that runs it, unless a person [taken] it over. */
    private inner class Unasked(val book: WantedBook, val key: String, private val mayAsk: () -> Boolean) {
        private val account = session()?.accountId
        private val generation = resetGeneration.get()
        @Volatile var taken = false
        @Volatile var left = false
        lateinit var job: Deferred<BookFetchResult>

        /** Right before each request: not on a network that only a person may use. */
        fun checkNetwork() {
            if (!taken && !mayAsk()) throw NoFreeNetworkException()
        }

        /**
         * The one question that everything about the book goes by: still the same account and file, in the library and
         * in a category that is known, not deleted here, nothing of it here, and its run not stopped. It is asked before
         * the request and again, under the lock of the files, in the transaction that stores the book, also once a
         * person took it over.
         */
        fun isWanted(sql: SyncSql): Boolean = account != null && !left && isStillCurrent(account, generation) &&
            MissingBook.find(sql, book.novelId).any { it.sha256 == book.sha256 && it.size == book.size && it.file?.let(original) == null }
    }

    private val unaskedLock = Any()
    private var unasked: Unasked? = null

    /** Whether a person took over the transfer that began by itself. For tests. */
    internal val isTakenOver: Boolean get() = synchronized(unaskedLock) { unasked?.taken == true }

    private fun isByItself(key: String) = synchronized(unaskedLock) { unasked?.key == key }

    private suspend fun takeOver(key: String): Deferred<BookFetchResult>? {
        val running = synchronized(unaskedLock) { unasked?.takeIf { it.key == key }?.also { if (!it.left) it.taken = true } } ?: return null
        if (running.taken) return running.job
        // Its worker was stopped a moment ago. What it began has to be gone first.
        running.job.join()
        return null
    }

    /**
     * Downloads the [book] that [LockerDownloads] chose, also from a hidden category that is locked. Its end is told to
     * the caller and not to the screen. Cancelled, it stops and keeps nothing. [mayAsk] says whether the network is one
     * for downloads that nobody asked for.
     */
    internal suspend fun fetchByItself(book: WantedBook, mayAsk: () -> Boolean = { true }): BookFetchResult {
        val record = database.read { SyncRecords(it).novel(book.novelId) } ?: return BookFetchResult.Skipped
        val transfer = Unasked(book, if (record.sourceId == LocalBooks.SOURCE_ID) record.novelUrl else book.novelId, mayAsk)
        transfer.job = downloads.async(start = CoroutineStart.LAZY) { fetch(book.novelId, record.sourceId, record.novelUrl, transfer) }
        synchronized(unaskedLock) { unasked = transfer }
        transfer.job.invokeOnCompletion { synchronized(unaskedLock) { if (unasked === transfer) unasked = null } }
        return try {
            val result = transfer.job.await()
            // How it ended is for the person to see now.
            if (transfer.taken && result != BookFetchResult.Fetched) BookFetchResult.Skipped else result
        } catch (_: CancellationException) {
            val stops = synchronized(unaskedLock) { !transfer.taken.also { if (!it) transfer.left = true } }
            if (stops) withContext(NonCancellable) { transfer.job.cancelAndJoin() }
            currentCoroutineContext().ensureActive()
            // Signed out.
            BookFetchResult.Stopped
        }
    }

    private class NoFreeNetworkException : Exception()

    /** The file is right, and the book could not be made of it. */
    private class NotStoredException(cause: Throwable) : Exception(cause)

    private fun resultOf(failure: Throwable): BookFetchResult = when (failure) {
        is BookNotWantedException -> BookFetchResult.Skipped
        is NoFreeNetworkException -> BookFetchResult.Stopped
        is NotStoredException -> when (repairFailure(checkNotNull(failure.cause))) {
            BookImportFailure.NO_SPACE -> BookFetchResult.Full
            else -> unreadable(failure.cause!!)?.let { BookFetchResult.Rests(BookRest.Reason.UNREADABLE, it.name) }
                ?: BookFetchResult.Rests(BookRest.Reason.CUT_SHORT)
        }
        else -> BookFetchResult.of(failure)
    }

    private suspend fun fetch(id: String, sourceId: Long, url: String, unasked: Unasked? = null): BookFetchResult {
        val source = sourceId != LocalBooks.SOURCE_ID
        val key = if (source) id else url
        val running = session() ?: return BookFetchResult.Stopped
        val generation = resetGeneration.get()
        val account = running.accountId
        fun open(row: SourceRow) = !row.hidden || unlocked()
        // A person may ask for an import they only look at. One that leaves the library meanwhile does not come.
        suspend fun inLibrary() = database.read { sql ->
            sql.query("SELECT 1 FROM novels WHERE sourceId=? AND url=? AND favorite=1", listOf(LOCAL_SOURCE_ID, url)) { true }.isNotEmpty()
        }
        val member = !source && inLibrary()
        // The file that may come now. Null when none may: the book left, it is locked, or its file is here.
        suspend fun wanted(): NovelFile? = database.transaction { sql ->
            // Nobody sees what comes by itself, so a locked shelf does not keep it from coming.
            if (unasked != null) SyncRecords(sql).novel(id)?.file?.takeIf { unasked.isWanted(sql) }
            else if (!source) SyncRecords(sql).novel(id)?.file?.takeIf { it.novelUrl == url }
            else {
                val local = sourceRow(sql, sourceId, url) ?: return@transaction null
                if (!local.favorite || !open(local) ||
                    local.file?.let(original) != null ||
                    sql.query("SELECT 1 FROM sync_state WHERE account=?", listOf(account)) { true }.isEmpty()
                ) return@transaction null
                val record = SyncRecords(sql).novel(id)?.takeIf { it.inLibrary } ?: return@transaction null
                sql.execute(LOCKER_FILES)
                if (sql.query(
                        "SELECT 1 FROM book_locker_files WHERE account=? AND novelId=? AND deletedThrough>=?",
                        listOf(account, id, record.seq),
                    ) { true }.isNotEmpty()) return@transaction null
                record.file?.takeIf { it.format == "epub" }
            }
        }
        suspend fun isDeletedSinceTheTap() = unasked == null && database.transaction { LockerMarks.isDeletedHere(it, id) }
        val expected = wanted()
        if ((source || unasked != null) && expected == null || isDeletedSinceTheTap()) return BookFetchResult.Skipped
        if (!isStillCurrent(account, generation)) return BookFetchResult.Stopped
        // The importer gives a source file its name. This one only says where the download can wait next to it.
        val destination = place(if (source) newSourceFile() else url) ?: return BookFetchResult.Skipped
        if (_transfers.getAndUpdate { it + (key to BookTransfer.Downloading) }[key] == BookTransfer.Downloading) return BookFetchResult.Skipped
        touched()
        var target: File? = null
        var outcome: BookTransfer.Failed? = null
        var success = false
        var broken: Throwable? = null
        try {
            outcome = transfer(account, generation, failed = { broken = it }) {
                // A source may be replaced on this device during the GET. Only commit under the importer lock.
                val temp = try {
                    File.createTempFile("book-", ".part", destination.parentFile)
                } catch (failure: java.io.IOException) {
                    throw BookNotWrittenException(failure)
                }
                target = temp
                suspend fun request() = if (unasked == null) lockerFor(running).download(id, temp, expected)
                else lockerFor(running).download(id, temp, expected) { unasked.checkNetwork() }
                val file = try {
                    request()
                } catch (failure: BookTransferException) {
                    // Where the store no longer takes this address, a new one does no harm, if the first question still
                    // has the same answer. Nor does asking a person's question again after the connection broke.
                    val again = failure.status == 403 || failure.status == null && unasked?.taken != false
                    if (!again) throw failure
                    if (unasked?.taken == false) delay(BookFetchRule.SPACING_MILLIS)
                    if (wanted() != expected || !isStillCurrent(account, generation)) throw failure
                    request()
                }
                check(isStillCurrent(account, generation))
                if (isDeletedSinceTheTap()) throw BookNotWantedException()
                if (unasked != null) {
                    importedByItself(if (source) sourceId else LOCAL_SOURCE_ID, url, temp, file, unasked::isWanted).getOrElse { throw stored(it) }
                    success = true
                } else if (source) {
                    val row = database.read { sourceRow(it, sourceId, url) }
                    if (row == null || !row.favorite || !open(row)) throw BookNotWantedException()
                    sourceImported(sourceId, url, temp, file.sha256).getOrElse { throw stored(it) }
                    success = true
                } else fileChanges.withLock {
                    check(isStillCurrent(account, generation))
                    if (member && !inLibrary()) throw BookNotWantedException()
                    // A picker may have committed the same book during the GET. Only roll back
                    // a file we placed, and finish rollback before letting another writer in.
                    val new = !destination.isFile
                    if (new && !temp.renameTo(destination)) throw java.io.IOException("Cannot keep the book")
                    try {
                        imported(url, file.fileName).getOrElse { throw stored(it) }
                        success = true
                    } finally {
                        if (new && !success) destination.delete()
                    }
                }
            }
            // The record may be old. The next sync says what the account has now.
            if ((source || unasked != null) && outcome?.problem in setOf(BookFileProblem.DAMAGED, BookFileProblem.NOT_FOUND)) changed()
            return when {
                !isStillCurrent(account, generation) -> BookFetchResult.Stopped
                success -> BookFetchResult.Fetched
                else -> broken?.let(::resultOf) ?: BookFetchResult.Stopped
            }
        } finally {
            target?.delete()
            if (isStillCurrent(account, generation)) set(key, outcome.takeUnless { unasked?.taken == false })
        }
    }

    private fun stored(failure: Throwable): Throwable =
        failure as? CancellationException ?: failure.cause as? BookNotWantedException ?: NotStoredException(failure)

    /** Bind the question to the account and edition shown, never to a later recomposition. */
    suspend fun removeFromCloud(
        novelUrl: String, sourceId: Long = LOCAL_SOURCE_ID, displayed: BookFileView? = null,
    ): Boolean {
        val source = sourceId != LOCAL_SOURCE_ID
        val id = if (source) SyncIds.novelId(sourceId, novelUrl) else LocalBooks.parse(novelUrl)?.novelId ?: return false
        val running = session() ?: return false
        val generation = resetGeneration.get()
        if (source && (displayed?.account != running.accountId || displayed.cloudHash == null)) return false
        return cloudRemovalLock.withLock {
            deleteCloudCopy(novelUrl, sourceId, id, running, generation, displayed)
        }
    }

    private suspend fun deleteCloudCopy(
        novelUrl: String, sourceId: Long, novelId: String, running: SyncSession, generation: Long, displayed: BookFileView?,
    ): Boolean {
        val source = sourceId != LOCAL_SOURCE_ID
        val key = if (source) novelId else novelUrl
        // Reserve the local copy before asking. Even a lost reply can mean DELETE succeeded.
        val reserved = database.transaction { sql ->
            if (!isStillCurrent(running.accountId, generation)) return@transaction false
            val path = if (source) {
                val row = sourceRow(sql, sourceId, novelUrl) ?: return@transaction false
                if (row.hash == null || row.hash != displayed?.localHash || row.hidden && !unlocked()) return@transaction false
                checkNotNull(row.file)
            } else novelUrl
            if (original(path)?.isFile != true) return@transaction false
            migrateLockerFiles(sql)
            sql.execute(
                "INSERT OR REPLACE INTO book_locker_files (account, novelId, state, deletedThrough) VALUES (?, ?, '$KEPT_LOCAL', NULL)",
                listOf(running.accountId, novelId),
            )
            true
        }
        if (!reserved || !isStillCurrent(running.accountId, generation)) return false
        var deletion: DeletedBookFile? = null
        var stale = false
        val outcome = transfer(running.accountId, generation) {
            val remote = lockerFor(running)
            deletion = try {
                if (source) remote.deleteFile(novelId, checkNotNull(displayed?.cloudHash)) else remote.deleteFile(novelId)
            } catch (_: BookFileChangedException) {
                stale = true
                null
            }
        }
        if (!isStillCurrent(running.accountId, generation)) return false
        if (stale) {
            database.transaction { sql ->
                sql.execute(
                    "DELETE FROM book_locker_files WHERE account=? AND novelId=? AND deletedThrough IS NULL",
                    listOf(running.accountId, novelId),
                )
            }
            set(key, null)
            changed()
            return false
        }
        val done = outcome == null || outcome.problem == BookFileProblem.NOT_FOUND
        if (done) {
            database.transaction { sql ->
                sql.execute(
                    "UPDATE book_locker_files SET deletedThrough = COALESCE(?, (SELECT seq FROM sync_novels WHERE id = ?), 0) " +
                        "WHERE account = ? AND novelId = ? AND state = '$KEPT_LOCAL'",
                    listOf(deletion?.novel?.seq, novelId, running.accountId, novelId),
                )
            }
            storageFull = false
            deletion?.bookBytes?.let { bytes -> storageUsage?.let { updateUsage(bytes, it.limitBytes, running.accountId) } }
            changed()
        }
        set(key, if (done) null else outcome)
        return done
    }

    suspend fun uploadAgain(novelUrl: String, sourceId: Long = LOCAL_SOURCE_ID, displayed: BookFileView? = null) {
        val account = session()?.accountId ?: return
        val source = sourceId != LOCAL_SOURCE_ID
        val id = if (source) SyncIds.novelId(sourceId, novelUrl) else LocalBooks.parse(novelUrl)?.novelId ?: return
        if (source && (displayed?.account != account || !displayed.canUpload || !features(account).sourceBookFiles)) return
        cloudRemovalLock.withLock {
            database.transaction { sql ->
                if (session()?.accountId != account) return@transaction
                if (source) {
                    val row = sourceRow(sql, sourceId, novelUrl) ?: return@transaction
                    if (!row.favorite || row.hash == null || row.hash != displayed?.localHash || row.hidden && !unlocked()) return@transaction
                    sql.execute(
                        "UPDATE novel_files SET uploadAccount=? WHERE novelId=(SELECT id FROM novels WHERE sourceId=? AND url=?)",
                        listOf(account, sourceId, novelUrl),
                    )
                }
                migrateLockerFiles(sql)
                // Permission to send the file again is not evidence that the service has it.
                sql.execute(
                    "UPDATE book_locker_files SET state='retry', deletedThrough=COALESCE(deletedThrough, 0) " +
                        "WHERE account=? AND novelId=?", listOf(account, id),
                )
            }
        }
        storageFull = false
        set(if (source) id else novelUrl, null)
        changed()
    }

    /** Runs [block], and says what went wrong in it, or null when nothing did. */
    private suspend fun transfer(
        accountId: String,
        generation: Long,
        uploadKey: String? = null,
        failed: (Throwable) -> Unit = {},
        block: suspend () -> Unit,
    ): BookTransfer.Failed? {
        val upload = uploadKey != null
        val problem = try {
            try {
                block()
            } catch (failure: Exception) {
                // A request that was stopped can look like a broken connection.
                currentCoroutineContext().ensureActive()
                failed(failure)
                throw failure
            }
            return null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (full: BookStorageExceededException) {
            if (full.pause != null && uploadKey != null) {
                if (isStillCurrent(accountId, generation)) set(uploadKey, null)
                throw full
            }
            if (isStillCurrent(accountId, generation)) {
                lastAccount = accountId
                updateUsage(full.bookBytes, full.bookStorageLimitBytes, accountId)
            }
            problemOf(full)
        } catch (failure: SyncRemoteException) {
            if (failure.pause != null && uploadKey != null) {
                if (isStillCurrent(accountId, generation)) set(uploadKey, null)
                throw failure
            }
            problemOf(failure)
        } catch (failure: NotStoredException) {
            unreadable(checkNotNull(failure.cause)) ?: BookFileProblem.FAILED
        } catch (failure: Exception) {
            problemOf(failure)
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

        /** What an answer of the Book Locker, or none, means for the reader. */
        fun problemOf(failure: Exception): BookFileProblem = when (failure) {
            is BookFileTooLargeException -> BookFileProblem.TOO_LARGE
            is BookStorageExceededException -> failure.pause?.let { BookFileProblem.paused(it) } ?: BookFileProblem.STORAGE_FULL
            is BookFileBlockedException -> BookFileProblem.BLOCKED
            is BookLockerUnavailableException -> BookFileProblem.UNAVAILABLE
            is BookNotFoundException -> BookFileProblem.NOT_FOUND
            is BookFileMismatchException -> BookFileProblem.DAMAGED
            is SyncRemoteException -> failure.pause?.let { BookFileProblem.paused(it) } ?: when (failure.failure) {
                RemoteFailure.INVALID, RemoteFailure.QUOTA_EXCEEDED, RemoteFailure.ACCOUNT_UNAVAILABLE -> BookFileProblem.UNAVAILABLE
                else -> BookFileProblem.FAILED
            }
            else -> BookFileProblem.FAILED
        }

        /** Why the right file is no book, or null when something else kept it from being stored. */
        fun unreadable(failure: Throwable): BookFileProblem? = when (bookImportFailure(failure, BookImportFailure.ADD_FAILED)) {
            BookImportFailure.NO_TEXT -> BookFileProblem.NO_TEXT
            BookImportFailure.INVALID_EPUB, BookImportFailure.UNSUPPORTED_FILE -> BookFileProblem.UNREADABLE
            else -> null
        }

        private const val ROWS_OF_NOVEL = "SELECT n.id FROM novels n JOIN sync_novels s ON s.sourceId=n.sourceId AND s.url=n.url WHERE s.id=?"

        private fun disarm(sql: SyncSql, account: String, id: String, hash: String) = sql.execute(
            "UPDATE novel_files SET uploadAccount=NULL WHERE uploadAccount=? AND sha256=? AND novelId IN ($ROWS_OF_NOVEL)",
            listOf(account, hash, id),
        )

        /**
         * In the transaction that takes the answer: a missing object is sent once more, everything else waits for a
         * person. The app can stop right after it, and must not begin to count again.
         */
        internal fun remember(sql: SyncSql, account: String, refusal: BookFileRefusal, features: SyncFeatures) {
            if (!refusal.source || !features.sourceBookFiles && refusal.reason == BookFileRefusal.Reason.INVALID_FILE) return
            if (refusal.reason == BookFileRefusal.Reason.FILE_MISSING) {
                sql.execute(LOCKER_FILES)
                sql.execute(
                    "INSERT OR IGNORE INTO book_locker_files(account,novelId,state) VALUES(?,?,'retry')", listOf(account, refusal.novelId),
                )
                if (sql.query("SELECT changes()") { it.long(0) }.single() == 1L) return
            }
            disarm(sql, account, refusal.novelId, refusal.file.sha256)
        }

        private const val IN_CLOUD = "cloud"
        private const val KEPT_LOCAL = "local"

        /** A problem of the locker or the network, not of one file. */
        private val STOPPING = setOf(BookFileProblem.STORAGE_FULL, BookFileProblem.UNAVAILABLE, BookFileProblem.FAILED)
    }
}
