package io.grimoire.app.ui.screen.library

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.grimoire.app.R
import io.grimoire.app.testing.ScreenTest
import org.junit.Assert.assertEquals
import org.junit.Test

class BookImportPreviewDialogTest : ScreenTest() {
    @Test fun anImportCanBeLeftUntilItIsWritten() {
        val writing = mutableStateOf(false)
        var left = 0
        compose.setContent {
            BookImportPreviewDialog(staged = null, importing = true, canLeave = !writing.value, onConfirm = {}, onDismiss = { left++ })
        }
        val cancel = context.getString(R.string.action_cancel)
        compose.onNodeWithText(context.getString(R.string.book_import_add)).assertIsNotEnabled()
        compose.onNodeWithText(cancel).assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(1, left)
            writing.value = true
        }
        compose.onNodeWithText(cancel).assertIsNotEnabled()
    }
}
