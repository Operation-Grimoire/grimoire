package io.grimoire.app.ui.screen.browse

import io.grimoire.app.ui.screen.settings.hidden.HiddenBookPrompt
import io.grimoire.app.ui.screen.settings.hidden.hiddenBookPrompt
import io.grimoire.app.data.local.dao.CatalogBook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import io.grimoire.app.data.local.entity.NovelEntity
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The page asks for the PIN of the hidden categories whenever `canAccess` is false. */
class NovelAccessTest {
    /** The page's own rule on a view model of which only the two values it reads exist. */
    private fun canAccess(book: CatalogBook?, unlocked: Boolean = false): Boolean {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val page = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, NovelDetailViewModel::class.java) as NovelDetailViewModel
        fun set(name: String, value: Any) =
            NovelDetailViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(page, value)
        set("book", MutableStateFlow(book))
        set("isUnlocked", MutableStateFlow(unlocked))
        return page.canAccess
    }

    @Test fun allBookEntryPointsRequireAKnownHiddenShelfBeforePrompting() {
        for (hidden in listOf(false, null, true)) for (hasPin in listOf(false, null, true)) {
            assertNull(hiddenBookPrompt(hidden, unlocked = true, hasPin = hasPin))
            if (hidden != true || hasPin == null) assertNull(hiddenBookPrompt(hidden, unlocked = false, hasPin = hasPin))
        }
        assertEquals(HiddenBookPrompt.SET_UP, hiddenBookPrompt(true, unlocked = false, hasPin = false))
        assertEquals(HiddenBookPrompt.UNLOCK, hiddenBookPrompt(true, unlocked = false, hasPin = true))
    }

    private val book = NovelEntity(id = 1, title = "Book", url = "/book", sourceId = 7)

    @Test fun anEmptySyncedBookCanLoadAfterUnlockUnlessItWasReplaced() = runTest {
        for (replaced in listOf(false, true)) {
            val hidden = CatalogBook(book, hidden = true)
            val current = MutableStateFlow<CatalogBook?>(hidden)
            val open = MutableStateFlow(false)
            val allowed = async { awaitChapterAccess(book.id, current, open) }
            testScheduler.runCurrent()
            assertFalse(allowed.isCompleted)
            if (replaced) current.value = hidden.copy(novel = book.copy(id = 2))
            open.value = true
            assertEquals(!replaced, allowed.await())
        }
    }

    @Test fun `a book that never loaded is not a hidden book`() =
        assertTrue("Pull to refresh asks for a PIN", canAccess(null))

    @Test fun `only a hidden book asks to unlock`() {
        assertTrue(canAccess(CatalogBook(book, hidden = false)))
        assertFalse(canAccess(CatalogBook(book, hidden = true)))
        assertTrue(canAccess(CatalogBook(book, hidden = true), unlocked = true))
    }
}
