package io.grimoire.app.data.sync

import androidx.sqlite.db.SupportSQLiteDatabase
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest

/**
 * Tells the mirror's triggers whether incognito is on. While it is, the reader's progress,
 * the marks and the chapters it opens stay on the device, also when incognito is over and
 * when somebody signs in later (see [LibraryMirror.watchPrivately]). Incognito lasts until the
 * reader turns it off, also over a restart of the process. [IncognitoWrites] does it at the
 * beginning of every transaction, and nothing else does; [follow] is there for the row to be right
 * soon, also when nothing is written. A device that never synced gets no table for it until
 * incognito is first turned on.
 */
internal class SyncIncognito(private val database: SyncSqlDatabase) {
    /**
     * Writes nothing each time [enabled] moves: the transaction itself passes the switch on, as it is
     * by then. A transaction may wait long for its turn, so what the switch said before it does not
     * go in. One that fails is logged and tried
     * again, waiting twice as long each time up to [RETRY_MAX], until it holds or the switch
     * moves again: incognito must not stay on in the app and off for sync.
     */
    suspend fun follow(enabled: Flow<Boolean>, log: (Throwable) -> Unit = {}) = enabled.collectLatest {
        var wait = RETRY_FIRST
        while (true) {
            try {
                database.transaction { }
                return@collectLatest
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                log(failure)
                delay(wait)
                wait = (wait * 2).coerceAtMost(RETRY_MAX)
            }
        }
    }

    companion object {
        /** In a transaction. For [IncognitoWrites], and [marking] until it ends. */
        fun set(sql: SyncSql, on: Boolean) {
            if (on) {
                LibraryMirror.watchPrivately(sql)
                sql.execute("INSERT OR IGNORE INTO ${LibraryMirror.INCOGNITO} (id) VALUES (1)")
            } else if (sql.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?", listOf(LibraryMirror.INCOGNITO)) { it }.isNotEmpty()) {
                sql.execute("DELETE FROM ${LibraryMirror.INCOGNITO}")
            }
        }

        /** Whether the triggers take what is written now for private. In the transaction of the write. */
        fun isOn(db: SupportSQLiteDatabase): Boolean {
            fun any(sql: String) = db.query(sql).use { it.moveToFirst() }
            return any("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = '${LibraryMirror.INCOGNITO}'") &&
                any("SELECT 1 FROM ${LibraryMirror.INCOGNITO}")
        }

        /**
         * Runs [write] with what it writes taken for private, or not, whatever the switch says: for what
         * was read before, and is only put back. In a transaction, which goes on with the switch as it was.
         */
        suspend fun marking(db: SupportSQLiteDatabase, private: Boolean, write: suspend () -> Unit) {
            val on = isOn(db)
            val sql = SupportSyncSql(db)
            set(sql, private)
            write()
            set(sql, on)
        }

        /** What stays on this device, by chapter: `onlyHere` of its mark, and whether its place does. */
        class Kept(val marks: Map<Long, Int>, val places: Set<Long>)

        /** Of the novel in row [novelId]. In the transaction that reads the chapters, or the two may not belong together. */
        fun kept(db: SupportSQLiteDatabase, novelId: Long): Kept {
            val ofNovel = "JOIN chapters c ON c.id = k.chapterId WHERE c.novelId = ?"
            val marks = HashMap<Long, Int>()
            db.query("SELECT k.chapterId, k.onlyHere FROM ${LibraryMirror.READ_REQUESTS} k $ofNovel AND k.onlyHere > 0", arrayOf<Any>(novelId))
                .use { while (it.moveToNext()) marks[it.getLong(0)] = it.getInt(1) }
            val places = HashSet<Long>()
            if (hasPlaces(db)) {
                db.query("SELECT k.chapterId FROM ${LibraryMirror.INCOGNITO_PROGRESS} k $ofNovel", arrayOf<Any>(novelId))
                    .use { while (it.moveToNext()) places += it.getLong(0) }
            }
            return Kept(marks, places)
        }

        /** The chapter in row [id] is unread already, and that it is stays here. A mark that was asked for stays one. */
        fun keepUnread(db: SupportSQLiteDatabase, id: Long) = db.execSQL(
            "INSERT OR IGNORE INTO ${LibraryMirror.READ_REQUESTS} (chapterId, read, at, onlyHere) VALUES (?, 0, 0, 1)", arrayOf<Any>(id),
        )

        /**
         * Preserves a legacy private mark (`onlyHere = 1` or [LibraryMirror.ONLY_HERE_DATED]) restored
         * from an older backup, and clears any `sync_changes` read note produced after [afterChangeId].
         */
        fun keepMark(db: SupportSQLiteDatabase, id: Long, read: Boolean, onlyHere: Int, afterChangeId: Long = 0L) {
            if (onlyHere <= 0) return
            db.execSQL(
                "INSERT OR REPLACE INTO ${LibraryMirror.READ_REQUESTS} (chapterId, read, at, onlyHere) VALUES (?, ?, 0, ?)",
                arrayOf<Any>(id, if (read) 1 else 0, onlyHere),
            )
            if (hasTable(db, "sync_changes")) {
                db.execSQL(
                    "DELETE FROM sync_changes WHERE kind = '${LibraryMirror.CHAPTER}' AND localId = ? AND field = '${LibraryMirror.READ}' AND id > ?",
                    arrayOf<Any>(id, afterChangeId),
                )
            }
        }

        private fun hasTable(db: SupportSQLiteDatabase, name: String): Boolean =
            db.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?", arrayOf<Any>(name)).use { it.moveToFirst() }

        /** The chapter in row [to] took the state of the one in row [from]: what is private of that stays private. */
        fun follow(db: SupportSQLiteDatabase, from: Long, to: Long) {
            for (sql in FOLLOW) if (sql !== FOLLOW.first() || hasPlaces(db)) db.execSQL(sql, arrayOf<Any>(to, from))
        }

        private fun hasPlaces(db: SupportSQLiteDatabase): Boolean =
            db.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = '${LibraryMirror.INCOGNITO_PROGRESS}'").use { it.moveToFirst() }

        private val FOLLOW = listOf(
            "INSERT OR IGNORE INTO ${LibraryMirror.INCOGNITO_PROGRESS} (chapterId) SELECT ? FROM ${LibraryMirror.INCOGNITO_PROGRESS} WHERE chapterId = ?",
            "INSERT OR REPLACE INTO ${LibraryMirror.READ_REQUESTS} (chapterId, read, at, onlyHere) SELECT ?, read, 0, onlyHere " +
                "FROM ${LibraryMirror.READ_REQUESTS} WHERE chapterId = ? AND onlyHere > 0",
        )

        const val RETRY_FIRST = 500L
        const val RETRY_MAX = 30_000L
    }
}
