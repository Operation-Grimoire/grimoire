package io.grimoire.app.data.sync

import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncIncognitoTest {
    @Test fun aDeviceThatNeverSyncedGetsATableOnlyWhenIncognitoIsOn() = runBlocking {
        val database = LibraryDatabase()
        val incognito = IncognitoSwitch(database)
        fun rows() = database.sql.query("SELECT COUNT(*) FROM sqlite_master WHERE name = '${LibraryMirror.INCOGNITO}'") { it.long(0) }.single()
        incognito.set(false)
        assertEquals(0L, rows())
        incognito.set(true)
        incognito.set(true)
        assertEquals(listOf("1"), database.rows(LibraryMirror.INCOGNITO))
        incognito.set(false)
        assertEquals(emptyList<String>(), database.rows(LibraryMirror.INCOGNITO))
    }

    private var on = false

    /** The app on what is on the disk, as it is after a start. */
    private fun start(database: LibraryDatabase) = IncognitoWrites(database.support) { on }

    private fun IncognitoWrites.write(succeeds: Boolean = true, block: (IncognitoWrites) -> Unit = {}): Boolean {
        beginTransaction()
        val private = SyncIncognito.isOn(this)
        block(this)
        if (succeeds) setTransactionSuccessful()
        endTransaction()
        return private
    }

    @Test fun theFirstWriteAfterTheSwitchMovedKnowsIt() {
        val database = LibraryDatabase()
        val app = start(database)
        assertFalse(app.write())
        on = true
        assertTrue(app.write())
        on = false
        assertFalse(app.write())
    }

    @Test fun aWriteThatFailedLeavesTheSwitchToTheNextOne() {
        val app = start(LibraryDatabase())
        on = true
        assertTrue(app.write(succeeds = false))
        assertTrue(app.write())
        on = false
        assertFalse(app.write(succeeds = false))
        assertFalse(app.write())
    }

    /** The transaction of [SyncIncognito.follow] may wait for its turn while the switch moves on and the reader reads. */
    @Test fun aSwitchThatWaitedForItsTurnPassesOnWhatItSaysByThen() = runBlocking {
        for (now in listOf(true, false)) {
            val database = LibraryDatabase()
            on = !now
            val app = start(database)
            app.write()
            val turn = CompletableDeferred<Unit>()
            val waiting = CompletableDeferred<Unit>()
            val queued = object : SyncSqlDatabase {
                override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T = withContext(NonCancellable) {
                    waiting.complete(Unit)
                    turn.await()
                    app.beginTransaction()
                    try {
                        block(SupportSyncSql(app)).also { app.setTransactionSuccessful() }
                    } finally {
                        app.endTransaction()
                    }
                }
            }
            val following = launch { SyncIncognito(queued).follow(MutableStateFlow(on)) }
            waiting.await()
            on = now
            repeat(2) { assertEquals(now, app.write()) }
            turn.complete(Unit)
            following.cancelAndJoin()
            assertEquals("The switch says $now", now, app.write())
            assertEquals(now, app.write())
        }
    }

    /** The process ended while incognito was on, and it is off after every start. */
    @Test fun theFirstWriteAfterAStartIsNoLongerPrivate() {
        val database = LibraryDatabase()
        on = true
        assertTrue(start(database).write())
        on = false
        assertTrue("Still on the disk", SyncIncognito.isOn(database.support))
        assertFalse(start(database).write())
        assertFalse(SyncIncognito.isOn(database.support))
    }
}
