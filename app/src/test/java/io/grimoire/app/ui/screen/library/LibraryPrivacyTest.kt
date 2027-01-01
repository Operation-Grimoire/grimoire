package io.grimoire.app.ui.screen.library

import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryPrivacyTest {

    @Test
    fun `search state starts empty before lock state settles and masks private text synchronously on lock`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val saved = SavedStateHandle()
        val unlocked = MutableStateFlow(true)
        val store = LibrarySearchStore(
            savedStateHandle = saved,
            isUnlocked = unlocked,
            scope = CoroutineScope(backgroundScope.coroutineContext + dispatcher),
        )

        // Before the first emission settles, search starts empty and inactive.
        assertEquals(LibrarySearchState(), store.state.value)

        store.open()
        store.set("Private Title")
        runCurrent()
        assertEquals(LibrarySearchState(query = "Private Title", active = true, isPrivate = true, privateEpoch = 0L), store.state.value)
        assertEquals("", saved.get<String>("library_search_query").orEmpty())

        // Even before clearPrivateOnLock or coroutine dispatch runs, visible(false) masks synchronously.
        unlocked.value = false
        assertEquals(LibrarySearchState(), store.state.value.visible(isUnlocked = false))

        store.clearPrivateOnLock()
        runCurrent()
        assertEquals(LibrarySearchState(), store.state.value)

        // Re-unlocking later does not revive the cleared private query.
        unlocked.value = true
        runCurrent()
        assertEquals(LibrarySearchState(), store.state.value)
    }

    @Test
    fun `late IME commit from an unlocked search after lock is refused and never saved as ordinary`() = runTest {
        val saved = SavedStateHandle()
        val unlocked = MutableStateFlow(true)
        val store = LibrarySearchStore(
            savedStateHandle = saved,
            isUnlocked = unlocked,
            scope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)),
        )

        store.open()
        store.set("Secr")
        val unlockedEpoch = requireNotNull(store.state.value.privateEpoch)

        // Lock arrives before the keyboard flushes its final composing text.
        unlocked.value = false
        store.clearPrivateOnLock()
        assertEquals(LibrarySearchState(), store.state.value)

        // Late callback from the unlocked field must neither reopen search nor persist to SavedStateHandle.
        store.set("Secret Book", fromPrivateEpoch = unlockedEpoch)
        assertEquals(LibrarySearchState(), store.state.value)
        assertEquals("", saved.get<String>("library_search_query").orEmpty())

        // Even after unlocking again, a callback from the previous unlocked epoch stays rejected.
        unlocked.value = true
        store.set("Secret Book", fromPrivateEpoch = unlockedEpoch)
        assertEquals(LibrarySearchState(), store.state.value)
        assertEquals("", saved.get<String>("library_search_query").orEmpty())

        // Ordinary search while locked still works normally.
        unlocked.value = false
        store.clearPrivateOnLock()
        store.open()
        store.set("Harbor", fromPrivateEpoch = null)
        assertEquals(LibrarySearchState(query = "Harbor", active = true, isPrivate = false, privateEpoch = null), store.state.value)
        assertEquals("Harbor", saved.get<String>("library_search_query"))
    }

    @Test
    fun `public search persists while untouched, and editing it while unlocked clears cleanly on lock`() = runTest {
        val saved = SavedStateHandle()
        val unlocked = MutableStateFlow(false)
        val store = LibrarySearchStore(
            savedStateHandle = saved,
            isUnlocked = unlocked,
            scope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)),
        )

        store.open()
        store.set("Harbor")
        assertEquals(LibrarySearchState(query = "Harbor", active = true, isPrivate = false), store.state.value)
        assertEquals("Harbor", saved.get<String>("library_search_query"))

        // Unlocking and relocking without touching search preserves the public query.
        unlocked.value = true
        assertEquals(LibrarySearchState(query = "Harbor", active = true, isPrivate = false), store.state.value)
        unlocked.value = false
        store.clearPrivateOnLock()
        assertEquals(LibrarySearchState(query = "Harbor", active = true, isPrivate = false), store.state.value)

        // Editing while unlocked stays out of SavedStateHandle and clears on lock.
        unlocked.value = true
        store.set("Secret Novel")
        assertEquals(LibrarySearchState(query = "Secret Novel", active = true, isPrivate = true, privateEpoch = 1L), store.state.value)
        assertEquals("Harbor", saved.get<String>("library_search_query"))

        unlocked.value = false
        store.clearPrivateOnLock()
        assertEquals(LibrarySearchState(), store.state.value)
        assertEquals("", saved.get<String>("library_search_query"))
    }

    @Test
    fun `download confirmations drop sensitive batches on lock and keep public batches`() {
        val clock = 1_000L
        val confirmations = DownloadConfirmations { clock }
        confirmations.add(count = 2, sensitive = false)
        confirmations.add(count = 3, sensitive = true)
        assertEquals(2, confirmations.pending.value.size)

        confirmations.clearSensitive()
        val remaining = confirmations.pending.value
        assertEquals(1, remaining.size)
        assertEquals(2, remaining.single().count)
        assertFalse(remaining.single().sensitive)
        assertTrue(confirmations.remainingMillis(remaining.single()) > 0L)
    }
}
