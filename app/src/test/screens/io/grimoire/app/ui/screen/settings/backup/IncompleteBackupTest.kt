package io.grimoire.app.ui.screen.settings.backup

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.grimoire.app.R
import io.grimoire.app.data.backup.backupName
import io.grimoire.app.data.backup.confirmOmissions
import io.grimoire.app.data.backup.incompleteNotice
import io.grimoire.app.testing.ScreenTest
import org.junit.Assert.assertEquals
import org.junit.Test

class IncompleteBackupTest : ScreenTest() {
    @Test fun onlyAConfirmedCompleteCopyGetsTheLongerNotice() {
        assertEquals("Incomplete backup saved. Some entries (2) stayed on this device.",
            context.getString(incompleteNotice(keptComplete = false), 2))
        assertEquals("Incomplete backup saved. Some entries (2) stayed on this device. Your last complete backup is safe.",
            context.getString(incompleteNotice(keptComplete = true), 2))
    }

    @Test fun savingTheRestRequiresAnExplicitChoiceWithTheCurrentCount() {
        val events = mutableListOf<String>()
        compose.setContent { ConfirmIncompleteBackup(3, { events += "cancel" }, { events += "save" }) }
        compose.onNodeWithText(context.getString(R.string.backup_incomplete_question, 3)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.action_cancel)).performClick()
        assertEquals(listOf("cancel"), events)
        compose.onNodeWithText(context.getString(R.string.backup_save_rest)).performClick()
        assertEquals(listOf("cancel", "save"), events)
        assertEquals(true, confirmOmissions(false, 2, 3))
        assertEquals(false, confirmOmissions(false, 3, 3))
        assertEquals(false, confirmOmissions(true, 0, 3))
        assertEquals(false, confirmOmissions(false, 0, 0))
        assertEquals("grimoire_incomplete_3_backup.gz", backupName("grimoire_backup.gz", 3))
        assertEquals("grimoire_backup.gz", backupName("grimoire_backup.gz", 0))
        assertEquals(10L, wholeMegabytes(9_000_001))
        assertEquals(10L, wholeMegabytes(10_000_000))
    }
}
