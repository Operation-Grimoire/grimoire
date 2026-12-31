package io.grimoire.app.data.backup

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import io.grimoire.app.testing.AndroidJvmTest
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class LibraryUpgradeTest : AndroidJvmTest() {
    private val marker get() = context.noBackupFilesDir.resolve("restore-library")
    private fun upgrade() = LibraryUpgrade(context, PreferenceDataStoreFactory.create {
        context.filesDir.resolve("upgrade.preferences_pb")
    }) { error("Unexpected backup request") }

    private fun helper(upgrade: LibraryUpgrade) = upgrade.beforeFirstUse(FrameworkSQLiteOpenHelperFactory()).create(
        SupportSQLiteOpenHelper.Configuration.builder(context).name("library.db")
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) = Unit
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            }).build(),
    )

    @Test fun damageStopsTheOpenerWithoutDeletingTheOriginal() {
        val file = context.getDatabasePath("library.db")
        file.parentFile!!.mkdirs()
        val original = ByteArray(8192) { (it + 1).toByte() }
        file.writeBytes(original)
        val upgrade = upgrade()
        val helper = helper(upgrade)
        val executor = Executors.newSingleThreadExecutor()
        val opening = executor.submit { helper.writableDatabase }
        try {
            runBlocking { withTimeout(10_000) { upgrade.state.first { it == LibraryUpgrade.Status.DAMAGED } } }
            assertTrue(context.noBackupFilesDir.resolve("library-damaged").isDirectory)
            assertArrayEquals(original, file.readBytes())
            assertFalse(opening.isDone)
        } finally {
            opening.cancel(true)
            executor.shutdownNow()
            executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)
            helper.close()
        }
    }

    @Test fun failedSettingsKeepTheMarkerAndRetryOnlySettingsAcrossRestart() = runBlocking {
        assertTrue(marker.createNewFile())
        val first = upgrade()
        val pending = PendingBackupSettings(listOf(BackupPreference("reader", "s", "large")))
        helper(first).use { helper ->
            val db = helper.writableDatabase
            assertEquals(LibraryUpgrade.Status.RESTORE, first.state.value)
            db.beginTransaction()
            try { db.markLibraryRestored() } finally { db.endTransaction() }
            assertFalse(db.libraryRestored())
            first.restore(library = {
                db.markLibraryRestored()
                RestoreResult.Success(2, 4, pending)
            })
            assertEquals(LibraryUpgrade.Status.SETTINGS_FAILED, first.state.value)
            assertTrue(marker.exists())
            first.retryRestore()
            first.restore(settingsOnly = { assertSame(pending, it); false })
            assertEquals(LibraryUpgrade.Status.SETTINGS_FAILED, first.state.value)
            assertTrue(marker.exists())
        }
        val again = upgrade()
        helper(again).use {
            it.writableDatabase
            assertEquals(LibraryUpgrade.Status.SETTINGS_FAILED, again.state.value)
            again.retryRestore()
            again.restore(settingsOnly = { saved -> assertNull(saved); true })
            assertEquals(LibraryUpgrade.Status.READY, again.state.value)
            assertFalse(marker.exists())
        }
    }

    @Test fun continuingWithoutSettingsEndsRecovery() = runBlocking {
        assertTrue(marker.createNewFile())
        val upgrade = upgrade()
        helper(upgrade).use {
            it.writableDatabase
            upgrade.restore(library = { RestoreResult.Success(1, 1, PendingBackupSettings(emptyList())) })
            assertEquals(LibraryUpgrade.Status.SETTINGS_FAILED, upgrade.state.value)
            upgrade.finishRestore()
            assertFalse(marker.exists())
            assertEquals(LibraryUpgrade.Status.READY, upgrade.state.value)
        }
    }
}
