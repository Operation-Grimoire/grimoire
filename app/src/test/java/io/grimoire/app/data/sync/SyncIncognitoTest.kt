package io.grimoire.app.data.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncIncognitoTest {
    @Test fun aDeviceThatNeverSyncedGetsATableOnlyWhenIncognitoIsOn() = runBlocking {
        val database = LibraryDatabase()
        val incognito = SyncIncognito(database)
        fun rows() = database.sql.query("SELECT COUNT(*) FROM sqlite_master WHERE name = '${LibraryMirror.INCOGNITO}'") { it.long(0) }.single()
        incognito.set(false)
        assertEquals(0L, rows())
        incognito.set(true)
        incognito.set(true)
        assertEquals(listOf("1"), database.rows(LibraryMirror.INCOGNITO))
        incognito.set(false)
        assertEquals(emptyList<String>(), database.rows(LibraryMirror.INCOGNITO))
    }
}
