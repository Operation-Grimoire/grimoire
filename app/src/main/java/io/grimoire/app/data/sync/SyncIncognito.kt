package io.grimoire.app.data.sync

import io.grimoire.reading.sync.SyncSqlDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest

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
        const val RETRY_FIRST = 500L
        const val RETRY_MAX = 30_000L
    }
}
