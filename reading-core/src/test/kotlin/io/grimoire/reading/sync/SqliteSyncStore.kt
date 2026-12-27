package io.grimoire.reading.sync

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.SortedMap
import java.util.TreeMap

/** A SQLite database in memory that holds the tables of [SyncSchema]. */
class SqliteDatabase : SyncSqlDatabase {
    private val connection = DriverManager.getConnection("jdbc:sqlite::memory:").apply { autoCommit = false }
    private val lock = Mutex()

    private val sql = object : SyncSql {
        override fun execute(sql: String, args: List<Any?>) {
            prepare(sql, args).use { it.execute() }
        }

        override fun <T> query(sql: String, args: List<Any?>, read: (SyncSqlRow) -> T): List<T> =
            prepare(sql, args).use { statement ->
                statement.executeQuery().use { rows ->
                    val row = Row(rows)
                    buildList { while (rows.next()) add(read(row)) }
                }
            }
    }

    init {
        SyncSchema.statements.forEach { sql.execute(it) }
        connection.commit()
    }

    override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T = lock.withLock {
        try {
            block(sql).also { connection.commit() }
        } catch (failure: Throwable) {
            connection.rollback()
            throw failure
        }
    }

    private fun prepare(sql: String, args: List<Any?>): PreparedStatement {
        // This SQLite takes more; the oldest one the Android app runs on does not.
        require(args.size <= 999) { "More arguments than SQLite 3.18 takes in one statement" }
        return connection.prepareStatement(sql).also { args.forEachIndexed { at, arg -> it.setObject(at + 1, arg) } }
    }

    private class Row(private val rows: ResultSet) : SyncSqlRow {
        override fun text(column: Int): String? = rows.getString(column + 1)
        override fun long(column: Int): Long? = rows.getLong(column + 1).takeUnless { rows.wasNull() }
        override fun double(column: Int): Double? = rows.getDouble(column + 1).takeUnless { rows.wasNull() }
    }
}

/** [SqlSyncStore] on SQLite in memory. */
class SqliteSyncStore(
    val database: SqliteDatabase = SqliteDatabase(),
    mirror: SyncMirror? = null,
) : TestSyncStore, SyncStore by SqlSyncStore(database, mirror) {
    override val state: SyncState? get() = runBlocking { transaction { state() } }

    override val outbox: SortedMap<Long, QueuedEdit>
        get() = runBlocking {
            transaction {
                val rows = queued(0, Int.MAX_VALUE).associateByTo(TreeMap()) { it.position }
                for (entry in queuedExtensions(0, Int.MAX_VALUE)) {
                    rows[if (entry.position in rows) -entry.position else entry.position] = entry
                }
                rows
            }
        }

    override val records: Map<RecordRef, SyncRecord>
        get() = runBlocking { database.transaction { SyncRecords(it).all() } }.associateBy { it.ref }

    override val lock: HiddenLockRecord? get() = runBlocking { transaction { hiddenLock() } }

    override val pendingLock: PendingHiddenLock? get() = runBlocking { transaction { pendingHiddenLock() } }
}
