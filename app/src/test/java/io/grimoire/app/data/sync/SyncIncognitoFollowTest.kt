package io.grimoire.app.data.sync

import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SyncIncognitoFollowTest {
    private val database = LibraryDatabase()

    private val enabled = MutableStateFlow(false)
    private val app = IncognitoWrites(database.support) { enabled.value }

    /** Fails while [failing] is above zero, as a locked database would. */
    private var failing = 0
    private var tries = 0
    private val flaky = object : SyncSqlDatabase {
        override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T {
            tries++
            if (failing > 0) {
                failing--
                throw IllegalStateException("database is locked")
            }
            app.beginTransaction()
            return try {
                block(SupportSyncSql(app)).also { app.setTransactionSuccessful() }
            } finally {
                app.endTransaction()
            }
        }
    }

    private fun on() = database.sql.query(
        "SELECT COUNT(*) FROM sqlite_master m WHERE m.name = '${LibraryMirror.INCOGNITO}'",
    ) { it.long(0) }.single() == 1L && database.rows(LibraryMirror.INCOGNITO).isNotEmpty()

    @Test fun aFailedSwitchIsLoggedAndTriedAgainUntilItHolds() = runTest {
        val logged = ArrayList<Throwable>()
        val following = launch { SyncIncognito(flaky).follow(enabled) { logged += it } }
        runCurrent()
        failing = 3
        enabled.value = true
        runCurrent()
        assertEquals(false, on())
        advanceTimeBy(SyncIncognito.RETRY_FIRST + SyncIncognito.RETRY_FIRST * 2 + SyncIncognito.RETRY_FIRST * 4 - 1)
        assertEquals(false, on())
        advanceTimeBy(2)
        assertEquals(true, on())
        assertEquals(listOf("database is locked"), logged.map { it.message }.distinct())
        assertEquals(3, logged.size)
        following.cancel()
    }

    @Test fun aNewerSwitchTakesThePlaceOfOneStillTrying() = runTest {
        enabled.value = true
        failing = 1
        val following = launch { SyncIncognito(flaky).follow(enabled) }
        runCurrent()
        assertEquals(false, on())
        enabled.value = false
        runCurrent()
        val after = tries
        advanceTimeBy(SyncIncognito.RETRY_MAX * 4)
        assertEquals(false, on())
        assertEquals(after, tries)
        following.cancel()
    }

    @Test fun theWaitStopsGrowingAtItsLimit() = runTest {
        enabled.value = true
        failing = 20
        val following = launch { SyncIncognito(flaky).follow(enabled) }
        advanceTimeBy(SyncIncognito.RETRY_MAX * 10)
        // Bounded waits keep trying: far more than the doubling alone would allow in this time.
        assertEquals(true, tries > 10)
        following.cancel()
    }
}
