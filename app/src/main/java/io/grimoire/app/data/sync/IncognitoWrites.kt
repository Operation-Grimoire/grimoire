package io.grimoire.app.data.sync

import android.database.sqlite.SQLiteTransactionListener
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper

/**
 * What is private is decided in one place: the row of [LibraryMirror.INCOGNITO], which the triggers
 * look at. Every transaction that writes begins by setting it to what the switch in the app says
 * then, and nothing else passes the switch on. The switch moves at once and lasts as long as the
 * process, while the row is on the disk. So whatever is written after the switch moved, or after a
 * start that follows one with incognito on, is written with the database knowing it, however busy
 * that is. Room makes each of its writes in a transaction.
 *
 * Nothing is remembered of the row: it is read each time, so it cannot differ from what is thought of it.
 */
internal class IncognitoWritesFactory(
    private val delegate: SupportSQLiteOpenHelper.Factory,
    private val enabled: () -> Boolean,
) : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val helper = delegate.create(configuration)
        return object : SupportSQLiteOpenHelper by helper {
            override val writableDatabase: SupportSQLiteDatabase get() = IncognitoWrites(helper.writableDatabase, enabled)
            override val readableDatabase: SupportSQLiteDatabase get() = IncognitoWrites(helper.readableDatabase, enabled)
        }
    }
}

internal class IncognitoWrites(
    private val database: SupportSQLiteDatabase,
    private val enabled: () -> Boolean,
) : SupportSQLiteDatabase by database {
    override fun beginTransaction() = begin { database.beginTransaction() }

    override fun beginTransactionNonExclusive() = begin { database.beginTransactionNonExclusive() }

    override fun beginTransactionWithListener(transactionListener: SQLiteTransactionListener) =
        begin { database.beginTransactionWithListener(transactionListener) }

    override fun beginTransactionWithListenerNonExclusive(transactionListener: SQLiteTransactionListener) =
        begin { database.beginTransactionWithListenerNonExclusive(transactionListener) }

    private inline fun begin(begin: () -> Unit) {
        val outermost = !database.inTransaction()
        begin()
        // A full disk can leave only a database that takes no writes.
        if (!outermost || database.isReadOnly) return
        try {
            val on = enabled()
            if (SyncIncognito.isOn(database) != on) SyncIncognito.set(SupportSyncSql(database), on)
        } catch (failure: Throwable) {
            database.endTransaction()
            throw failure
        }
    }
}
