package io.grimoire.app.data.backup

import androidx.compose.foundation.lazy.grid.GridCells
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.app.data.libraryupdate.isEligibleForLibrarySync
import io.grimoire.app.data.local.InstalledSourceIdentity
import io.grimoire.app.data.local.restoreSourceIds
import io.grimoire.app.data.local.entity.NovelEntity
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryRestoreTest {

    @Test fun privateMarksFollowTheExistingBookWithoutExposingItsShelf() {
        val url = "https://source.test/book"
        val sources = listOf(InstalledSourceIdentity(100, "https://source.test"))
        val categories = RestoredCategories(emptyList(), setOf(42L))
        val mark = BackupChapter("/1", "One", read = true, readProgress = 0.5f, privateMark = 2, privatePlace = true)
        for (here in listOf(7L, 100L)) for (saved in listOf(7L, 8L, 100L)) {
            val device = NovelEntity(id = 41, sourceId = here, url = url, title = "Here", categoryId = 42)
            val key = saved to url
            val target = restoreSourceIds(listOf(key), sources, setOf(here to url)).getValue(key)
            val existing = device.takeIf { it.sourceId == target }
            val backup = BackupNovel(target, url, "Book", chapters = listOf(mark))
            val book = requireNotNull(mergeBackupNovel(backup, existing, categories.target(backup, existing?.categoryId)))
            assertEquals(device.id, book.id)
            assertEquals(device.categoryId, book.categoryId)
            val public = mergeBackupChapter(mark.withoutPrivate(isHere = false), null, book.id)
            assertTrue(!public.read && public.readProgress == 0f)
            val restored = mergePrivate(mark, public, isNew = true)
            assertEquals(device.id, restored.novelId)
            assertTrue(restored.read && restored.readProgress == 0.5f)
        }
    }

    @Test fun aBackupWithOnlyTheFirstReadChapterCannotFinalizeAnOngoingWebNovel() {
        val here = NovelEntity(id = 1, sourceId = 7, url = "/book", title = "Book", favorite = true,
            status = NovelStatus.ONGOING.ordinal, lastUpdated = 100L)
        // Backups omit unread chapters, including the newly published ending.
        val there = BackupNovel(7, here.url, here.title, favorite = true, status = NovelStatus.COMPLETED.ordinal,
            lastUpdated = 200L, chapters = listOf(BackupChapter("/1", "One", read = true)))
        val restored = requireNotNull(mergeBackupNovel(there, here, null))
        assertTrue("No final list arrived on this device", isEligibleForLibrarySync(restored))
        assertEquals(here.lastUpdated, restored.lastUpdated)
        val fresh = requireNotNull(mergeBackupNovel(there, null, null))
        assertEquals(NovelStatus.UNKNOWN.ordinal, fresh.status)
        assertEquals(0L, fresh.lastUpdated)
        val explicit = there.copy(overrideStatus = NovelStatus.COMPLETED.ordinal)
        assertEquals(explicit.overrideStatus, mergeBackupNovel(explicit, here, null)?.overrideStatus)
        val local = there.copy(sourceId = io.grimoire.app.data.book.LOCAL_SOURCE_ID)
        assertEquals(local.status, mergeBackupNovel(local, here.copy(sourceId = local.sourceId), null)?.status)
    }

    @Test fun anUnsupportedBrowseColumnCountLeavesTheCurrentChoiceAlone() {
        val key = intPreferencesKey("browse_grid_columns")
        val prefs = mutablePreferencesOf(key to 3)
        restoreBackupPreferences(prefs, listOf(BackupPreference(key.name, "i", "5")))
        assertEquals(3, prefs[key] ?: 0)
    }

    @Test fun anOlderCompleteLockCanInitializeAnUnconfiguredDeviceOnce() {
        val key = stringPreferencesKey("hidden_pin_lock")
        val prefs = mutablePreferencesOf()
        val saved = io.grimoire.app.domain.auth.HiddenCategoriesAuthManager.encodeLock(
            io.grimoire.reading.sync.HiddenPin.hash("1234", ByteArray(16) { 7 }),
        )
        restoreBackupPreferences(prefs, listOf(BackupPreference(key.name, "s", saved)))
        assertEquals(saved, prefs[key])
        restoreBackupPreferences(prefs, listOf(BackupPreference(key.name, "s", "")))
        assertEquals(saved, prefs[key])
    }

    @Test fun anOldLockNeverReplacesTheLocalLockOrEnablesBiometrics() {
        val key = stringPreferencesKey("hidden_pin_lock")
        val prefs = mutablePreferencesOf(key to "local")
        restoreBackupPreferences(prefs, listOf(
            BackupPreference(key.name, "s", "other"),
            BackupPreference("hidden_pin_hash", "s", "a".repeat(64)),
            BackupPreference("hidden_pin_salt", "s", "salt"),
            BackupPreference("hidden_biometric_enabled", "b", "true"),
        ))
        assertEquals("local", prefs[key])
        assertEquals(1, prefs.asMap().size)
    }

    @Test fun anIncompleteLegacyLockLeavesPinSetupAvailable() {
        val prefs = mutablePreferencesOf()
        restoreBackupPreferences(prefs, listOf(BackupPreference("hidden_pin_hash", "s", "a".repeat(64))))
        assertTrue(prefs.asMap().isEmpty())
    }

    @Test fun exportedPreferencesExcludeTheCurrentLockAndDeviceSyncState() {
        val local = listOf("hidden_pin_lock", "hidden_pin_synced", "hidden_pin_unsent")
        assertEquals(emptyList<String>(), local.filter(::shouldExportPreference))
    }

    @Test fun aRestoreKeepsTheLocalDownloadQueueAndLibraryUpdateReport() {
        val local = listOf(
            BackupPreference("downloads_paused", "b", "true"),
            BackupPreference("library_update_last_run_at", "s", "123"),
            BackupPreference("library_update_last_run_message", "s", "Offline"),
            BackupPreference("library_update_last_run_success", "b", "false"),
        )
        val prefs = mutablePreferencesOf()
        restoreBackupPreferences(prefs, local)
        assertTrue(prefs.asMap().isEmpty())
        assertTrue(local.none { shouldExportPreference(it.key) })
    }

    @Test fun restoringAnotherDevicesSyncMarkersDoesNotChangeLocalPinReconciliation() {
        val prefs = mutablePreferencesOf()
        restoreBackupPreferences(prefs, listOf(
            BackupPreference("hidden_pin_synced", "s", "other:5"),
            BackupPreference("hidden_pin_unsent", "b", "true"),
        ))
        assertTrue(prefs.asMap().isEmpty())
    }

    @Test fun aSourceEpubKeepsItsLocalCoverWhenRestoringAnotherDevicesProgress() {
        val here = NovelEntity(id = 1, sourceId = 7, url = "/a", title = "A", thumbnailUrl = "file:///epub_covers/here.png")
        val there = BackupNovel(7, "/a", "A", thumbnailUrl = "file:///epub_covers/there.png")
        assertEquals(here.effectiveCoverModel(), mergeBackupNovel(there, here, null)!!.effectiveCoverModel())
        val web = "https://example.org/cover.jpg"
        assertEquals(web, mergeBackupNovel(there.copy(thumbnailUrl = web), here, null)!!.thumbnailUrl)
        assertEquals(null, portableCover("content://photos/5"))
        assertEquals("//example.org/cover.jpg", portableCover("//example.org/cover.jpg"))
    }

    @Test fun anInvalidColumnCountInAnOldBackupLeavesTheLibraryGridUsable() {
        val old = Json.decodeFromString<BackupFile>(
            """{"version":1,"createdAt":1,"preferences":[{"key":"library_grid_columns","type":"i","value":"0"}]}""",
        )
        val prefs = mutablePreferencesOf()
        restoreBackupPreferences(prefs, old.preferences)
        GridCells.Fixed(prefs[intPreferencesKey("library_grid_columns")] ?: 3)
    }

    @Test fun restoringSettingsPreservesTheFolderGrantedToThisDevice() {
        val key = stringPreferencesKey("backup_folder_uri")
        val folder = "content://documents/tree/here"
        val prefs = mutablePreferencesOf(key to folder)
        restoreBackupPreferences(prefs, listOf(BackupPreference(key.name, "s", "content://documents/tree/there")))
        assertEquals(folder, prefs[key])
        for (name in listOf(key.name, "backup_enabled", "backup_last_auto_at", "backup_last_auto_file",
                "backup_last_auto_success", "backup_last_auto_message", "backup_notified_failure")) {
            assertTrue(!shouldExportPreference(name))
            val cleared = mutablePreferencesOf()
            restoreBackupPreferences(cleared, listOf(BackupPreference(name, expectedBackupPreferenceType(name)!!, "true")))
            assertTrue(cleared.asMap().isEmpty())
        }
    }
}
