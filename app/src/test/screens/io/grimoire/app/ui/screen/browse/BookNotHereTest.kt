package io.grimoire.app.ui.screen.browse

import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import io.grimoire.app.R
import io.grimoire.app.testing.ScreenTest
import io.grimoire.app.ui.component.rememberBookPicker
import org.junit.Assert.assertEquals
import org.junit.Test

/** The page of an imported book that has nothing to read here: one sentence, and what helps. */
class BookNotHereTest : ScreenTest() {
    private var what by mutableStateOf(BookNotHere.SIGN_IN)
    private var problem by mutableStateOf<String?>(null)
    private var importing by mutableStateOf(false)
    private val taps = ArrayList<String>()

    private fun text(id: Int) = compose.onNodeWithText(context.getString(id))
    private fun buttons(count: Int) = compose.onAllNodes(hasClickAction()).assertCountEquals(count)

    private fun show() = compose.setContent {
        BookNotHereCard(what, problem, importing, onSignIn = { taps += "sign in" }, onImport = { taps += "import" }, onDownload = { taps += "download" })
    }

    @Test fun signedOutItOffersToSignInAndToImport() {
        show()
        text(R.string.book_not_here).assertIsDisplayed()
        buttons(2)
        text(R.string.novel_log_in).performClick()
        text(R.string.book_import_file).performClick()
        compose.runOnIdle { assertEquals(listOf("sign in", "import"), taps) }
    }

    @Test fun withoutAFileInTheBookLockerItAsksForTheFile() {
        what = BookNotHere.IMPORT
        show()
        text(R.string.book_not_here).assertIsDisplayed()
        buttons(1)
        text(R.string.book_import_file).performClick()
        compose.runOnIdle { assertEquals(listOf("import"), taps) }
    }

    @Test fun whyATapFailedTakesThePlaceOfTheSentence() {
        what = BookNotHere.IMPORT
        problem = context.getString(R.string.book_locker_error_not_found)
        show()
        text(R.string.book_locker_error_not_found).assertIsDisplayed()
        text(R.string.book_not_here).assertDoesNotExist()
        buttons(1)
        text(R.string.book_import_file).assertIsDisplayed()

        compose.runOnIdle {
            what = BookNotHere.DOWNLOAD
            problem = context.getString(R.string.book_locker_error_failed)
        }
        text(R.string.book_locker_error_failed).assertIsDisplayed()
        text(R.string.book_not_here).assertDoesNotExist()
        buttons(1)
        text(R.string.book_locker_download).performClick()
        compose.runOnIdle { assertEquals(listOf("download"), taps) }
    }

    @Test fun whileTheFileIsReadNothingCanBeTapped() {
        what = BookNotHere.IMPORT
        importing = true
        show()
        text(R.string.book_import_reading).assertIsDisplayed()
        text(R.string.book_not_here).assertDoesNotExist()
        buttons(0)
    }

    /** What the picker gives back. Closed, it gives nothing. */
    @Test fun aClosedPickerDoesNothing() {
        var result: Uri? = null
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                @Suppress("UNCHECKED_CAST")
                dispatchResult(requestCode, result as O)
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = registry
        }
        val picked = ArrayList<Uri>()
        lateinit var picker: ActivityResultLauncher<Array<String>>
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) { picker = rememberBookPicker { picked += it } }
        }
        compose.runOnIdle { picker.launch(arrayOf("*/*")) }
        compose.runOnIdle { assertEquals(emptyList<Uri>(), picked) }
        val file = Uri.parse("content://books/one.epub")
        result = file
        compose.runOnIdle { picker.launch(arrayOf("*/*")) }
        compose.runOnIdle { assertEquals(listOf(file), picked) }
    }
}
