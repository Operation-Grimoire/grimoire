package io.grimoire.reading.sync

/**
 * The SQLite database that holds sync, as [SqlSyncStore] sees it. Android wraps
 * its Room database, desktop a JDBC connection.
 */
interface SyncSqlDatabase {
    /** One read without a mirror pass. A platform may use a read-only connection for the query. */
    suspend fun <T> read(block: (SyncSql) -> T): T = transaction { block(it) }

    /** Runs [block] in one write transaction. If it throws, nothing it wrote is kept. */
    suspend fun <T> transaction(block: suspend (SyncSql) -> T): T
}

/**
 * Statements inside one transaction, all on the connection that holds it: the store
 * reads `last_insert_rowid()` and `changes()` after a statement. An argument is a
 * String, a Long, a Double or null.
 */
interface SyncSql {
    fun execute(sql: String, args: List<Any?> = emptyList())

    /** Every row of the result, each read by [read]. */
    fun <T> query(sql: String, args: List<Any?> = emptyList(), read: (SyncSqlRow) -> T): List<T>
}

/** One row of a result. Columns count from 0; null is an SQL NULL. */
interface SyncSqlRow {
    fun text(column: Int): String?
    fun long(column: Int): Long?
    fun double(column: Int): Double?
}
