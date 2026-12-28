package io.grimoire.app.data.sync

import android.database.Cursor
import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.reading.sync.SyncSqlRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.Callable

/**
 * Sync's view of the app's Room database. A sync transaction is a Room transaction,
 * so what sync writes and what it queues are saved together, and Room's observers
 * see the tables it changed.
 */
class RoomSyncDatabase(private val database: AppDatabase) : SyncSqlDatabase {
    override suspend fun <T> read(block: (SyncSql) -> T): T = withContext(Dispatchers.IO) {
        block(SupportSyncSql(database.openHelper.readableDatabase))
    }

    override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T = database.withTransaction {
        // Room keeps the transaction on one thread and one connection; so do these statements.
        block(SupportSyncSql(database.openHelper.writableDatabase))
    }

    override fun <T> transactionNow(block: (SyncSql) -> T): T =
        database.runInTransaction(Callable { block(SupportSyncSql(database.openHelper.writableDatabase)) })
}

/** Sync's statements on [connection], inside whatever transaction it is in. */
internal class SupportSyncSql(private val connection: SupportSQLiteDatabase) : SyncSql {
    override fun execute(sql: String, args: List<Any?>) =
        if (args.isEmpty()) connection.execSQL(sql) else connection.execSQL(sql, args.toTypedArray())

    override fun <T> query(sql: String, args: List<Any?>, read: (SyncSqlRow) -> T): List<T> =
        connection.query(SimpleSQLiteQuery(sql, args.toTypedArray())).use { cursor ->
            val row = Row(cursor)
            buildList { while (cursor.moveToNext()) add(read(row)) }
        }

    private class Row(private val cursor: Cursor) : SyncSqlRow {
        override fun text(column: Int): String? = if (cursor.isNull(column)) null else cursor.getString(column)
        override fun long(column: Int): Long? = if (cursor.isNull(column)) null else cursor.getLong(column)
        override fun double(column: Int): Double? = if (cursor.isNull(column)) null else cursor.getDouble(column)
    }
}
