package io.grimoire.app.data.storage

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.data.book.BookFileStore
import io.grimoire.app.data.book.BookImporter
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.library.LibraryRemoval
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.reading.ActiveReaderTracker
import io.grimoire.app.data.sync.BookLockerSync
import io.grimoire.app.data.sync.BookTransfer
import io.grimoire.app.data.sync.BookFileProblem
import io.grimoire.reading.sync.BookFileBlockedException
import io.grimoire.reading.sync.BookNotFoundException
import io.grimoire.app.data.sync.RoomSyncDatabase
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.app.data.tts.TtsPlaybackManager
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.URI
import javax.inject.Inject
import javax.inject.Singleton

/** The confirmation applies to these removals only. A second removal of the same book has another serial. */
class RemovedFiles internal constructor(
    internal val serials: Set<Long> = emptySet(),
    val originals: Long = 0,
    val images: Long = 0,
    val text: Long = 0,
    val covers: Long = 0,
) {
    val bytes get() = originals + images + text + covers
}

private data class Removal(val serial: Long, val id: Long, val url: String, val cover: String?)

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
        signedInAs = { subject -> (account.state.value.account as? AccountState.SignedIn)?.account?.subject == subject },
    )

    @Volatile private var installed = false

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
            "SELECT r.serial,n.id,n.url,n.thumbnailUrl FROM removed_book_files r " +
                "JOIN novels n ON n.id=r.novelId AND n.url=r.url WHERE n.sourceId=$LOCAL_SOURCE_ID AND " +
                where,
        ) { Removal(it.long(0)!!, it.long(1)!!, it.text(2)!!, it.text(3)) }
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
                    "WHERE r.serial=? AND n.favorite=0 AND n.sourceId=$LOCAL_SOURCE_ID " +
                    "AND NOT EXISTS (SELECT 1 FROM novels other WHERE other.id!=n.id AND other.url=n.url)",
                listOf(serial),
            ) { true }.isEmpty()) return false
        return !inUse(sql)
    }

    private fun Removal.inUse(sql: SyncSql): Boolean =
        locker.transfers.value[url] == BookTransfer.Downloading || locker.transfers.value[url] == BookTransfer.Uploading ||
            busy(id, url, sql.query("SELECT id FROM chapters WHERE novelId=?", listOf(id)) { it.long(0)!! })

    suspend fun measure(): RemovedFiles {
        install()
        var total = RemovedFiles()
        val serials = mutableSetOf<Long>()
        for (book in clearable()) {
            val sizes = db.transaction { sql ->
                if (!book.available(sql)) return@transaction null
                val text = sql.query(
                    "SELECT COALESCE(SUM(length(content)),0) FROM chapter_content WHERE chapterId IN (SELECT id FROM chapters WHERE novelId=?)",
                    listOf(book.id),
                ) { it.long(0)!! }.single()
                text to (book.ownedCover(sql)?.length() ?: 0L)
            } ?: continue
            val originals = files.original(book.url)?.length() ?: 0L
            val images = book.images().walkTopDown().filter { it.isFile }.sumOf { it.length() }
            if (originals + images + sizes.first + sizes.second == 0L) continue
            serials += book.serial
            total = RemovedFiles(serials, total.originals + originals, total.images + images, total.text + sizes.first, total.covers + sizes.second)
        }
        return total
    }

    suspend fun clear(confirmed: RemovedFiles) {
        install()
        for (book in clearable()) if (book.serial in confirmed.serials) {
            files.changes.withLock { discard(book) { true } }
        }
    }

    /** One observer serializes sweeps. Storage can measure or explicitly clear during a network call. */
    internal suspend fun sweep(ready: Boolean = true, afterSync: Boolean = true): Boolean {
        install()
        // A crash after the text commit can leave a perfectly good original on an offline device.
        for (book in returned()) restore(book, ready, afterSync)
        if (!ready) return false
        var deferred = false
        val copies = locker.copyChecks(signedInAs)
        for (book in pending()) {
            if (!db.transaction { book.available(it) }) {
                if (db.transaction { book.inUse(it) }) deferred = true
                continue
            }
            val key = LocalBooks.parse(book.url)
            val file = files.original(book.url)
            val size = file?.length() ?: 0L
            val check = if (key != null && file != null && size in 1..LocalBooks.MAX_FILE_SIZE && LocalBooks.sha256(file) == key.sha256) {
                try {
                    copies.confirm(book.url, size)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: BookNotFoundException) {
                    null
                } catch (_: BookFileBlockedException) {
                    null
                } catch (_: Exception) {
                    // A network failure proves nothing. Wait for the next sync.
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
                        listOf(book.serial, key?.novelId),
                    )
                }
                continue
            }
            files.changes.withLock {
                // The network call ran outside the lock. A same-length replacement may have
                // taken the original's place in the meantime.
                if (key != null && file?.isFile == true && file.length() == size && LocalBooks.sha256(file) == key.sha256) {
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
            val original = files.original(book.url)
            if (original != null && !original.delete()) return@transaction
            sql.execute("UPDATE removed_book_files SET state='cleared' WHERE serial=?", listOf(book.serial))
        }
    }

    private suspend fun restore(book: Removal, readyForCloud: Boolean, afterSync: Boolean) {
        val ready = if (files.original(book.url) != null) {
            db.transaction { sql ->
                sql.query("SELECT 1 FROM chapter_content cc JOIN chapters c ON c.id=cc.chapterId WHERE c.novelId=? LIMIT 1",
                    listOf(book.id)) { true }.isNotEmpty()
            } || repair(book.url)
        } else {
            if (!readyForCloud) return
            val view = locker.view(book.url) ?: return
            val retry = afterSync && view.transfer == BookTransfer.Failed(BookFileProblem.FAILED, upload = false)
            view.inCloud && view.syncing && (view.transfer == null || retry) && locker.download(book.url)
        }
        if (ready) db.transaction { it.execute("DELETE FROM removed_book_files WHERE serial=?", listOf(book.serial)) }
    }
}

@Singleton
class RemovedBookObserver @Inject constructor(
    private val files: RemovedBookFiles,
    private val database: AppDatabase,
    private val removal: LibraryRemoval,
    private val books: BookLockerSync,
    private val sync: SyncRunner,
    private val account: AccountSync,
) {
    suspend fun observe() = coroutineScope {
        val retry = MutableStateFlow(0L)
        var lastSync = 0L
        val readiness = combine(
            database.novelDao().getFavoriteUrlsBySource(LOCAL_SOURCE_ID).distinctUntilChanged(),
            removal.removed, books.version, sync.live, account.state.map { it.account }.distinctUntilChanged(),
        ) { _, _, _, live, state ->
            state == AccountState.SignedOut || (state is AccountState.SignedIn && live?.session?.accountId == state.account.subject)
        }
        var wake: kotlinx.coroutines.Job? = null
        combine(readiness, sync.synced.scan(0L) { count, _ -> count + 1 }, retry) { ready, count, _ ->
            ready to count
        }.conflate().collect { (ready, count) ->
            try {
                val afterSync = count != lastSync
                if (ready) lastSync = count
                if (files.sweep(ready, afterSync) && wake?.isActive != true) {
                    wake = launch { delay(5_000); retry.value++ }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A full disk must not prevent startup. The journal survives for the next change.
            }
        }
    }
}
