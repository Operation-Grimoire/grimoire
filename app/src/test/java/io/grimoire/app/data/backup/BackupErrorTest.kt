package io.grimoire.app.data.backup

import java.io.FileNotFoundException
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Test

class BackupErrorTest {

    @Test
    fun `a stored error is read back`() {
        BackupError.entries.forEach { assertEquals(it, BackupError.ofStored(it.name)) }
    }

    @Test
    fun `text stored by an older version never decides what is shown`() {
        assertEquals(BackupError.FOLDER_UNAVAILABLE, BackupError.ofStored("No backup folder selected"))
        assertEquals(BackupError.BACKUP_FAILED, BackupError.ofStored("Could not open output stream"))
        assertEquals(BackupError.BACKUP_FAILED, BackupError.ofStored("java.io.IOException: ENOSPC"))
    }

    @Test
    fun `a lost folder is told apart from a failed write`() {
        assertEquals(BackupError.FOLDER_UNAVAILABLE, BackupError.ofBackup(SecurityException()))
        assertEquals(BackupError.FOLDER_UNAVAILABLE, BackupError.ofBackup(IllegalArgumentException()))
        assertEquals(BackupError.WRITE_FAILED, BackupError.ofBackup(IOException()))
        assertEquals(BackupError.WRITE_FAILED, BackupError.ofBackup(FileNotFoundException()))
        assertEquals(BackupError.BACKUP_FAILED, BackupError.ofBackup(IllegalStateException()))
    }
}
