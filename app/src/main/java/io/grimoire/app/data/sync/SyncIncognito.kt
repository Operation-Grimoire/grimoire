package io.grimoire.app.data.sync

import io.grimoire.reading.sync.SyncSqlDatabase

/**
 * Tells the mirror's triggers whether incognito is on. While it is, the reader's progress
 * and the chapters it opens stay on the device. Incognito lasts as long as the process:
 * the app sets it off at every start. A device that never synced gets no table for it
 * until incognito is first turned on.
 */
internal class SyncIncognito(private val database: SyncSqlDatabase) {
    suspend fun set(on: Boolean) = database.transaction { sql ->
        if (on) {
            sql.execute(LibraryMirror.INCOGNITO_TABLE)
            sql.execute("INSERT OR IGNORE INTO ${LibraryMirror.INCOGNITO} (id) VALUES (1)")
        } else if (sql.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?", listOf(LibraryMirror.INCOGNITO)) { it }.isNotEmpty()) {
            sql.execute("DELETE FROM ${LibraryMirror.INCOGNITO}")
        }
    }
}
