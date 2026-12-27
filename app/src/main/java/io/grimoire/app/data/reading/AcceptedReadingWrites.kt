package io.grimoire.app.data.reading

import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.sync.SyncIncognito
import javax.inject.Inject

/**
 * For explicit marks in either mode and automatic input already accepted in a public period. Room starts a queued
 * write with the switch as it is now. Scope the original decision to this operation,
 * leaving the usual private guard on every other write in the transaction.
 */
internal suspend fun SupportSQLiteDatabase.acceptedReading(write: suspend () -> Unit) {
    if (SyncIncognito.isOn(this)) SyncIncognito.marking(this, private = false, write)
    else write()
}

class AcceptedReadingWrites @Inject constructor(private val database: AppDatabase) {
    internal suspend fun save(write: suspend () -> Unit) = database.withTransaction {
        database.openHelper.writableDatabase.acceptedReading(write)
    }
}
