package io.grimoire.app.data.backup

import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringSetPreferencesKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomaticBackupPolicyTest {
    @Test fun notifyOnlyOnceForEachTerminalFailureUntilRecovery() {
        val failed = BackupResult.Failure(BackupError.WRITE_FAILED)
        assertFalse(failed.needsNotice(0, ""))
        assertTrue(failed.needsNotice(2, ""))
        assertFalse(failed.needsNotice(2, BackupError.WRITE_FAILED.name))
        assertTrue(failed.needsNotice(2, BackupError.FOLDER_UNAVAILABLE.name))
        assertTrue(BackupResult.Failure(BackupError.FOLDER_UNAVAILABLE, false).needsNotice(0, ""))
    }

    private fun file(day: Int) = AutomaticBackupFile(
        "uri:$day",
        "grimoire_auto_backup_2026-11-${day.toString().padStart(2, '0')}_010203_004_" +
            "00000000-0000-0000-0000-000000000000.json.gz",
    )

    @Test fun `revoked access never retries and transient failures get three total attempts`() {
        (0..10).forEach { assertFalse(shouldRetryBackup(false, it)) }
        assertTrue(shouldRetryBackup(true, 0))
        assertTrue(shouldRetryBackup(true, 1))
        (2..10).forEach { assertFalse(shouldRetryBackup(true, it)) }
    }

    @Test fun `keep seven successful automatic backups and the current backup`() {
        val files = (1..10).map(::file)
        val tracked = files.map { it.uri }.toSet()
        assertEquals(listOf("uri:3", "uri:2", "uri:1"), automaticBackupsToDelete(files, tracked, "uri:10"))
        // A clock correction must not prune the backup that just succeeded.
        assertEquals(listOf("uri:4", "uri:3", "uri:2"), automaticBackupsToDelete(files, tracked, "uri:1"))
    }

    @Test fun `names alone never prove ownership and manual or renamed files never qualify`() {
        val files = (1..10).map(::file)
        val manual = AutomaticBackupFile("manual", "grimoire_backup_2026-11-01_010203.json.gz")
        val renamed = AutomaticBackupFile("renamed", "other.json.gz")
        val tracked = files.map { it.uri }.toSet() + manual.uri + renamed.uri
        val untracked = file(11)
        assertEquals(listOf("uri:3", "uri:2", "uri:1"), automaticBackupsToDelete(
            files + manual + renamed + untracked, tracked, "uri:10",
        ))
    }

    @Test fun `provider appended gzip extensions still allow owned retention`() {
        val files = (1..10).map { day ->
            file(day).let { it.copy(name = it.name + if (day % 2 == 0) ".gz" else ".gzip") }
        }
        val tracked = files.map { it.uri }.toSet()
        val stranger = file(11).let { it.copy(name = it.name + ".gz") }
        assertEquals(listOf("uri:3", "uri:2", "uri:1"),
            automaticBackupsToDelete(files + stranger, tracked, "uri:10"))
    }

    private fun partial(day: Int, count: Int) = file(day).let {
        it.copy(uri = "partial:$day", name = backupName(it.name, count))
    }

    @Test fun partialBackupsRotateByDateAcrossDifferentOmissionCounts() {
        val complete = (1..10).map(::file)
        val incomplete = (1..10).map { day -> partial(day, 1000 - day).let {
            it.copy(name = it.name + if (day % 2 == 0) ".gz" else ".gzip")
        } }
        val manual = AutomaticBackupFile("manual", backupName("grimoire_backup_2026-11-01_010203.json.gz", 3))
        val renamed = AutomaticBackupFile("renamed", "other.json.gz")
        val files = complete + incomplete + manual + renamed
        val tracked = files.map { it.uri }.toSet()
        val listed = files.reversed() + incomplete.first() + partial(11, 1)
        fun deletions(current: String) = automaticBackupsToDelete(listed, tracked, current, incomplete = true)
        assertEquals(listOf("partial:3", "partial:2", "partial:1"), deletions("partial:10"))
        assertEquals(listOf("partial:4", "partial:3", "partial:2"), deletions("partial:1"))
        assertTrue(deletions("partial:11").isEmpty())
        assertTrue(deletions("uri:10").isEmpty())
        assertEquals(listOf("uri:3", "uri:2", "uri:1"), automaticBackupsToDelete(listed, tracked, "uri:10"))
    }

    @Test fun anOldRegistryEntryOrAnUnrecognisedFileCannotPromiseACompleteBackup() {
        val complete = file(1)
        val current = partial(2, 7)
        val tracked = setOf(complete.uri)
        assertFalse(hasCompleteBackup(listOf(current), tracked, current.uri))
        assertFalse(hasCompleteBackup(listOf(current, complete), emptySet(), current.uri))
        assertFalse(hasCompleteBackup(listOf(current, complete.copy(name = current.name)), tracked, current.uri))
        assertFalse(hasCompleteBackup(listOf(complete), tracked, complete.uri))
        assertTrue(hasCompleteBackup(listOf(current, complete), tracked, current.uri))
    }

    @Test fun incompleteFilesNeverRotateCompleteCopies() {
        val complete = (1..10).map(::file)
        val incomplete = file(11).let { it.copy(name = backupName(it.name, 2)) }
        val files = complete + incomplete
        val tracked = files.map { it.uri }.toSet()
        assertTrue(automaticBackupsToDelete(files, tracked, incomplete.uri).isEmpty())
        val pruned = automaticBackupsToDelete(files, tracked, complete.last().uri)
        assertEquals(3, pruned.size)
        assertFalse(incomplete.uri in pruned)
        assertFalse(complete.last().uri in pruned)
    }

    @Test fun `missing latest file or a single good backup never permits deletion`() {
        val files = (1..10).map(::file)
        assertTrue(automaticBackupsToDelete(files, files.map { it.uri }.toSet(), "missing").isEmpty())
        assertTrue(automaticBackupsToDelete(listOf(file(1)), setOf("uri:1"), "uri:1").isEmpty())
    }

    @Test fun `restore cannot import deletion authority from a backup`() {
        val key = AUTOMATIC_BACKUP_REGISTRY_PREFIX + "folder"
        assertFalse(shouldExportPreference(key))
        assertFalse(shouldExportPreference(AUTOMATIC_BACKUP_REGISTRY_PREFIX + "incomplete:folder"))
        val prefs = mutablePreferencesOf()
        restoreBackupPreferences(prefs, listOf(BackupPreference(key, "ss", stringSet = listOf("uri:1"))))
        assertNull(prefs[stringSetPreferencesKey(key)])
    }
}
