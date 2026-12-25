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
 * when somebody signs in later (see [LibraryMirror.watchPrivately]). Incognito lasts as long as
 * the process. In the app [IncognitoWrites] does it in every transaction, before anything else;
 * [follow] is there for the row to be right soon, also when nothing is written. A device that
 * never synced gets no table for it until incognito is first turned on.
 */
internal class SyncIncognito(private val database: SyncSqlDatabase) {
    suspend fun set(on: Boolean) = database.transaction { sql -> set(sql, on) }

    /**
     * Keeps the triggers in step with [enabled]. A write that fails is logged and tried
     * again, waiting twice as long each time up to [RETRY_MAX], until it holds or the switch
     * moves again: incognito must not stay on in the app and off for sync.
     */
    suspend fun follow(enabled: Flow<Boolean>, log: (Throwable) -> Unit = {}) = enabled.collectLatest { on ->
        var wait = RETRY_FIRST
        while (true) {
            try {
                set(on)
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
        /** In a transaction. */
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

        /** Runs [write] as if incognito were on. In a transaction, which ends with the switch as it was. */
        suspend fun privately(db: SupportSQLiteDatabase, write: suspend () -> Unit) {
            val on = isOn(db)
            val sql = SupportSyncSql(db)
            set(sql, true)
            write()
            set(sql, on)
        }

        /** What stays on this device, by chapter: `onlyHere` of its mark, and whether its place does. */
        class Kept(val marks: Map<Long, Int>, val places: Set<Long>)

        fun kept(db: SupportSQLiteDatabase): Kept {
            val marks = HashMap<Long, Int>()
            db.query("SELECT chapterId, onlyHere FROM ${LibraryMirror.READ_REQUESTS} WHERE onlyHere > 0").use { while (it.moveToNext()) marks[it.getLong(0)] = it.getInt(1) }
            val places = HashSet<Long>()
            if (hasPlaces(db)) db.query("SELECT chapterId FROM ${LibraryMirror.INCOGNITO_PROGRESS}").use { while (it.moveToNext()) places += it.getLong(0) }
            return Kept(marks, places)
        }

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
