package io.grimoire.app.data.sync

import android.database.sqlite.SQLiteTransactionListener
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper

/**
 * Passes the incognito switch to the database as the first statement of every transaction that
 * writes. The switch moves at once in the app, and lasts as long as the process, while the row
 * the triggers look at is on the disk. So whatever is written after the switch moved, or after
 * a start that follows one with incognito on, is written with the database knowing it, however
 * busy that is. Room makes each of its writes in a transaction.
 */
internal class IncognitoWritesFactory(
    private val delegate: SupportSQLiteOpenHelper.Factory,
    private val enabled: () -> Boolean,
) : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val helper = delegate.create(configuration)
        val switch = IncognitoRow(enabled)
        return object : SupportSQLiteOpenHelper by helper {
            override val writableDatabase: SupportSQLiteDatabase get() = IncognitoWrites(helper.writableDatabase, switch)
            override val readableDatabase: SupportSQLiteDatabase get() = IncognitoWrites(helper.readableDatabase, switch)
        }
    }
}

/** The row in the database, and what is known of it. Used by one transaction that writes at a time. */
internal class IncognitoRow(private val enabled: () -> Boolean) {
    /** What the row was found to say. Null once it was written: that transaction may yet be rolled back. */
    @Volatile
    private var found: Boolean? = null

    fun follow(db: SupportSQLiteDatabase) {
        val on = enabled()
        if (found == on) return
        found = on.takeIf { SyncIncognito.isOn(db) == on }
        if (found == null) SyncIncognito.set(SupportSyncSql(db), on)
    }
}

internal class IncognitoWrites(
    private val database: SupportSQLiteDatabase,
    private val row: IncognitoRow,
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
        if (!outermost) return
        try {
            row.follow(database)
        } catch (failure: Throwable) {
            database.endTransaction()
            throw failure
        }
    }
}
