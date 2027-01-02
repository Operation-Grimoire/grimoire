package io.grimoire.app.data.storage

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.data.book.BookFileStore
import io.grimoire.app.data.book.BookImporter
import io.grimoire.reading.sync.SyncIds
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.library.LibraryRemoval
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.reading.ActiveReaderTracker
import io.grimoire.app.data.sync.BookLockerSync
import io.grimoire.app.data.sync.BookTransfer
import io.grimoire.reading.sync.BookFileBlockedException
import io.grimoire.reading.sync.BookNotFoundException
import io.grimoire.app.data.sync.RoomSyncDatabase
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.app.data.tts.TtsPlaybackManager
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.URI
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The confirmation applies to these removals only, and to the files they had when they were measured. A second
 * removal of the same book has another serial, and another file of it was not part of the question.
 */
class RemovedFiles internal constructor(
    internal val books: Map<Long, Measured> = emptyMap(),
    val originals: Long = 0,
    val images: Long = 0,
    val text: Long = 0,
    val covers: Long = 0,
) {
    val bytes get() = originals + images + text + covers
}

/** The original a person was asked about. Without one here, [size] is 0. */
internal data class Measured(val hash: String?, val size: Long)

private data class Removal(
    val serial: Long, val id: Long, val url: String, val cover: String?, val source: Long, val hash: String?, val storedAs: String?,
) {
    val fromSource get() = source != LOCAL_SOURCE_ID
    val transfer get() = if (fromSource) SyncIds.novelId(source, url) else url
    val original get() = if (fromSource) checkNotNull(storedAs) else url
}

/**
 * Membership is committed before any cleanup. A small local journal records both Room and sync changes,
 * even if the process dies before an observer runs. It is deliberately independent of account state.
 */
@Singleton
class RemovedBookFiles internal constructor(
    private val db: SyncSqlDatabase,
    private val files: BookFileStore,
    private val root: File,
    private val locker: BookLockerSync,
    private val busy: (Long, String, List<Long>) -> Boolean,
    private val repair: suspend (String) -> Boolean,
    private val signedInAs: (String) -> Boolean = { true },
    private val repairSource: suspend (Long, String) -> Boolean = { _, _ -> false },
) {
    @Inject constructor(
        database: AppDatabase,
        files: BookFileStore,
        @ApplicationContext context: Context,
        locker: BookLockerSync,
        removal: LibraryRemoval,
        reader: ActiveReaderTracker,
        tts: dagger.Lazy<TtsPlaybackManager>,
        importer: BookImporter,
        account: AccountSync,
    ) : this(
        RoomSyncDatabase(database), files, context.filesDir, locker,
        busy = { id, url, chapters ->
            removal.removed.value?.let { it.canUndo && id in it.ids } == true ||
                tts.get().usesBook(id) || reader.bookIsOpen(url) || chapters.any(reader::isActive)
        },
        repair = { importer.importKept(it, null).isSuccess },
        repairSource = { source, url -> importer.repairSource(source, url) == null },
        signedInAs = { subject -> (account.state.value.account as? AccountState.SignedIn)?.account?.subject == subject },
    )

    @Volatile private var installed = false

    internal suspend fun reclaim() = files.reclaim(db)

    internal suspend fun install() {
        if (installed) return
        db.transaction { sql ->
            if (sql.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='removed_book_files'") { true }.isEmpty()) {
                sql.execute(
                    "CREATE TABLE removed_book_files(serial INTEGER PRIMARY KEY AUTOINCREMENT, novelId INTEGER UNIQUE NOT NULL, " +
                        "url TEXT NOT NULL, state TEXT NOT NULL DEFAULT 'waiting')",
                )
                sql.execute("INSERT INTO removed_book_files(novelId,url) SELECT id,url FROM novels WHERE sourceId=$LOCAL_SOURCE_ID AND favorite=0")
            }
            sql.execute(
                "CREATE TRIGGER IF NOT EXISTS book_left AFTER UPDATE OF favorite ON novels " +
                    "WHEN NEW.sourceId=$LOCAL_SOURCE_ID AND OLD.favorite=1 AND NEW.favorite=0 BEGIN " +
                    "DELETE FROM removed_book_files WHERE novelId=NEW.id; " +
                    "INSERT INTO removed_book_files(novelId,url) VALUES(NEW.id,NEW.url); END",
            )
            sql.execute(
                "CREATE TRIGGER IF NOT EXISTS source_book_left AFTER UPDATE OF favorite ON novels " +
                    "WHEN OLD.favorite=1 AND NEW.favorite=0 AND EXISTS(SELECT 1 FROM novel_files WHERE novelId=NEW.id) BEGIN " +
                    "DELETE FROM removed_book_files WHERE novelId=NEW.id; " +
                    "INSERT INTO removed_book_files(novelId,url) VALUES(NEW.id,NEW.url); " +
                    "UPDATE novel_files SET uploadAccount=NULL WHERE novelId=NEW.id; END",
            )
            sql.execute(
                "CREATE TRIGGER IF NOT EXISTS book_returned AFTER UPDATE OF favorite ON novels " +
                    "WHEN NEW.favorite=1 BEGIN DELETE FROM removed_book_files WHERE novelId=NEW.id AND state IN ('waiting','kept'); END",
            )
            sql.execute(
                "CREATE TRIGGER IF NOT EXISTS book_forgotten AFTER DELETE ON novels BEGIN " +
                    "DELETE FROM removed_book_files WHERE novelId=OLD.id; END",
            )
        }
        installed = true
    }

    private suspend fun rows(where: String): List<Removal> = db.transaction { sql ->
        sql.query(
            "SELECT r.serial,n.id,n.url,n.thumbnailUrl,n.sourceId,f.sha256,f.storedAs FROM removed_book_files r " +
                "JOIN novels n ON n.id=r.novelId AND n.url=r.url LEFT JOIN novel_files f ON f.novelId=n.id " +
                "WHERE (n.sourceId=$LOCAL_SOURCE_ID OR f.novelId IS NOT NULL) AND " +
                where,
        ) { Removal(it.long(0)!!, it.long(1)!!, it.text(2)!!, it.text(3), it.long(4)!!, it.text(5), it.text(6)) }
    }

    private suspend fun clearable() = rows("n.favorite=0 AND r.state!='cleared'")
    private suspend fun pending() = rows("n.favorite=0 AND r.state IN ('waiting','clearing')")
    private suspend fun returned() = rows("n.favorite=1")

    private fun Removal.images() = File(root, "chapter_images/$id")

    private fun Removal.ownedCover(sql: SyncSql): File? {
        val uri = cover ?: return null
        val file = runCatching { File(URI(uri)) }.getOrNull() ?: return null
        if (file.parentFile != File(root, "epub_covers") || !file.isFile) return null
        return file.takeIf {
            sql.query("SELECT 1 FROM novels WHERE id!=? AND (thumbnailUrl=? OR customCoverPath=?) LIMIT 1",
                listOf(id, uri, file.path)) { true }.isEmpty()
        }
    }

    private fun Removal.available(sql: SyncSql): Boolean {
        if (sql.query(
                "SELECT 1 FROM removed_book_files r JOIN novels n ON n.id=r.novelId AND n.url=r.url " +
                    "WHERE r.serial=? AND n.favorite=0 AND n.sourceId=? AND " +
                    "((n.sourceId=$LOCAL_SOURCE_ID AND NOT EXISTS (SELECT 1 FROM novels other WHERE other.id!=n.id AND other.url=n.url)) " +
                    "OR EXISTS (SELECT 1 FROM novel_files WHERE novelId=n.id AND storedAs=?))",
                listOf(serial, source, storedAs),
            ) { true }.isEmpty()) return false
        return !inUse(sql)
    }

    private fun Removal.inUse(sql: SyncSql): Boolean =
        locker.transfers.value[transfer] == BookTransfer.Downloading || locker.transfers.value[transfer] == BookTransfer.Uploading ||
            busy(id, url, sql.query("SELECT id FROM chapters WHERE novelId=?", listOf(id)) { it.long(0)!! })

    suspend fun measure(): RemovedFiles {
        install()
        var total = RemovedFiles()
        val books = mutableMapOf<Long, Measured>()
        for (book in clearable()) {
            val sizes = db.transaction { sql ->
                if (!book.available(sql)) return@transaction null
                val text = sql.query(
                    "SELECT COALESCE(SUM(length(content)),0) FROM chapter_content WHERE chapterId IN (SELECT id FROM chapters WHERE novelId=?)",
                    listOf(book.id),
                ) { it.long(0)!! }.single()
                text to (book.ownedCover(sql)?.length() ?: 0L)
            } ?: continue
            val originals = files.original(book.original)?.length() ?: 0L
            val images = book.images().walkTopDown().filter { it.isFile }.sumOf { it.length() }
            if (originals + images + sizes.first + sizes.second == 0L) continue
            books[book.serial] = Measured(book.hash, originals)
            total = RemovedFiles(books, total.originals + originals, total.images + images, total.text + sizes.first, total.covers + sizes.second)
        }
        return total
    }

    suspend fun clear(confirmed: RemovedFiles) {
        install()
        for (book in clearable()) {
            val asked = confirmed.books[book.serial] ?: continue
            files.changes.withLock {
                // Another file has come since: it stays, and the next question measures it.
                if (Measured(book.hash, files.original(book.original)?.length() ?: 0L) == asked) discard(book) { true }
            }
        }
    }

    /** One observer serializes sweeps. Storage can measure or explicitly clear during a network call. */
    internal suspend fun sweep(ready: Boolean = true, waits: ConfirmationWaits = ConfirmationWaits()): Boolean {
        install()
        // A crash after the text commit can leave a perfectly good original on an offline device.
        for (book in returned()) restore(book)
        if (!ready) return false
        var deferred = false
        val copies = locker.copyChecks(signedInAs)
        val pending = pending()
        waits.retain(copies.accountId, pending.mapTo(HashSet()) { it.serial })
        for (book in pending) {
            if (waits.waiting(book.serial)) continue
            if (!db.transaction { book.available(it) }) {
                if (db.transaction { book.inUse(it) }) deferred = true
                continue
            }
            val key = if (book.fromSource) null else LocalBooks.parse(book.url)
            val hash = book.hash ?: key?.sha256
            val file = files.original(book.original)
            val size = file?.length() ?: 0L
            val check = if (hash != null && file != null && size in 1..LocalBooks.MAX_FILE_SIZE && LocalBooks.sha256(file) == hash) {
                try {
                    copies.confirm(book.url, size, book.source, hash)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: BookNotFoundException) {
                    null
                } catch (_: BookFileBlockedException) {
                    null
                } catch (failure: Exception) {
                    // Unrelated transfers can wake this observer many times before the next sync.
                    waits.failed(book.serial, (failure as? SyncRemoteException)?.retryAfterSeconds)
                    continue
                }
            } else null
            if (check == null) {
                db.transaction { sql ->
                    // A partial pull or a queued upload can temporarily hide the cloud copy.
                    sql.execute(
                        "UPDATE removed_book_files SET state='kept' WHERE serial=? AND state='waiting' " +
                            "AND NOT EXISTS (SELECT 1 FROM sync_state WHERE fullResync!=0) " +
                            "AND NOT EXISTS (SELECT 1 FROM sync_outbox WHERE record=? AND rejection IS NULL)",
                        listOf(book.serial, key?.novelId ?: book.transfer),
                    )
                }
                continue
            }
            files.changes.withLock {
                // The network call ran outside the lock. A same-length replacement may have
                // taken the original's place in the meantime.
                if (hash != null && file?.isFile == true && file.length() == size && LocalBooks.sha256(file) == hash) {
                    discard(book, check)
                }
            }
        }
        return deferred
    }

    private suspend fun discard(book: Removal, allowed: (SyncSql) -> Boolean) {
        val ready = db.transaction { sql ->
            if (!book.available(sql) || !allowed(sql)) return@transaction false
            val chapters = "SELECT id FROM chapters WHERE novelId=?"
            sql.execute("DELETE FROM chapter_content WHERE chapterId IN ($chapters)", listOf(book.id))
            sql.execute("DELETE FROM chapter_download_state WHERE chapterId IN ($chapters)", listOf(book.id))
            sql.execute("UPDATE chapters SET downloadStatus=0 WHERE novelId=?", listOf(book.id))
            sql.execute("UPDATE removed_book_files SET state='clearing' WHERE serial=?", listOf(book.serial))
            true
        }
        // Only after SQLite committed. Keep the original to the very last. A re-add or restore
        // cannot run between this second check and unlinking the files (same database writer).
        if (ready) db.transaction { sql ->
            if (!book.available(sql) || !allowed(sql)) return@transaction
            val images = book.images()
            if (images.exists() && !images.deleteRecursively()) return@transaction
            val cover = book.ownedCover(sql)
            if (cover != null && !cover.delete()) return@transaction
            val original = files.original(book.original)
            if (original != null && !original.delete()) return@transaction
            if (book.fromSource) {
                sql.execute("DELETE FROM novel_files WHERE novelId=? AND storedAs=?", listOf(book.id, book.storedAs))
                sql.execute("DELETE FROM removed_book_files WHERE serial=?", listOf(book.serial))
            } else sql.execute("UPDATE removed_book_files SET state='cleared' WHERE serial=?", listOf(book.serial))
        }
    }

    /** A file that is gone comes from the Book Locker as that of any other book does: by itself, or when a person asks. */
    private suspend fun restore(book: Removal) {
        if (files.original(book.original) == null) return
        val ready = db.transaction { sql ->
            sql.query("SELECT 1 FROM chapter_content cc JOIN chapters c ON c.id=cc.chapterId WHERE c.novelId=? LIMIT 1",
                listOf(book.id)) { true }.isNotEmpty()
        } || if (book.fromSource) repairSource(book.source, book.url) else repair(book.url)
        if (ready) db.transaction { it.execute("DELETE FROM removed_book_files WHERE serial=?", listOf(book.serial)) }
    }
}

/** One observer owns these waits. A new removal has a different serial, even for the same file. */
internal class ConfirmationWaits(private val now: () -> Long = System::currentTimeMillis) {
    private class Wait(val until: Long, var synced: Boolean = false)
    private val failed = mutableMapOf<Long, Wait>()
    private var account: String? = null

    fun retain(owner: String?, pending: Set<Long>) {
        if (account != owner) failed.clear()
        account = owner
        failed.keys.retainAll(pending)
    }

    fun failed(serial: Long, seconds: Long?) {
        val start = now()
        val until = seconds?.let { start + it.coerceIn(0L, (Long.MAX_VALUE - start) / 1000) * 1000 }
        failed[serial] = Wait(until ?: 0L)
    }

    fun synced() {
        failed.values.forEach { it.synced = true }
    }

    fun waiting(serial: Long): Boolean {
        val wait = failed[serial] ?: return false
        if (!wait.synced || now() < wait.until) return true
        failed.remove(serial)
        return false
    }

    // A sync during Retry-After allows one check at expiry. A further failure needs another sync.
    fun next() = failed.values.asSequence().filter { it.synced }.minOfOrNull { it.until }
}

@Singleton
class RemovedBookObserver internal constructor(
    private val files: RemovedBookFiles,
    private val books: BookLockerSync,
    private val ready: Flow<Boolean>,
    private val synced: Flow<Unit>,
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Inject constructor(
        files: RemovedBookFiles, database: AppDatabase, removal: LibraryRemoval,
        books: BookLockerSync, sync: SyncRunner, account: AccountSync,
    ) : this(
        files, books, combine(
            database.novelDao().getFavoriteKeys().distinctUntilChanged(),
            removal.removed, sync.live, account.state.map { it.account }.distinctUntilChanged(),
        ) { _, _, live, state ->
            state == AccountState.SignedOut || (state is AccountState.SignedIn && live?.session?.accountId == state.account.subject)
        }, sync.synced,
    )

    suspend fun observe() = coroutineScope {
        try {
            files.reclaim()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Unreadable database: leave all originals in place and retry at the next startup.
        }
        val retry = MutableStateFlow(0L)
        val waits = ConfirmationWaits(now)
        // Carry the last successful sync through conflation, even if a transfer changes at the same time.
        val successes = synced.map { Any() }.onStart { emit(Any()) }
        var seen: Any? = null
        var wake: kotlinx.coroutines.Job? = null
        var retryAt = Long.MAX_VALUE
        combine(ready, books.version, successes, retry) { active, _, success, _ -> active to success }
            .conflate().collect { (active, success) ->
                if (seen !== success) {
                    waits.synced()
                    seen = success
                }
                try {
                    val busy = files.sweep(active, waits)
                    val next = if (active) waits.next() else null
                    val at = minOf(if (busy) now() + 5_000L else Long.MAX_VALUE, next ?: Long.MAX_VALUE)
                    // Transfers must not keep moving a busy book's five-second check into the future.
                    if (at == Long.MAX_VALUE || at < retryAt || wake?.isActive != true) {
                        wake?.cancel()
                        retryAt = at
                        if (at != Long.MAX_VALUE) wake = launch { delay(at - now()); retry.value++ }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A full disk must not prevent startup. The journal survives for the next change.
                }
            }
    }
}
