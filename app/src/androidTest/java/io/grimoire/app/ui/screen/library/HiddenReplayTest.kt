package io.grimoire.app.ui.screen.library

import io.grimoire.app.domain.auth.whileShelvesVisible
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HiddenReplayTest {
    @Test fun backDropsAnUnlockedListButKeepsOrdinaryRowsWhileTheQueryWaits() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            val unlocked = MutableStateFlow(true)
            val ordinary = MutableStateFlow(false)
            val answer = MutableStateFlow(true)
            fun page(lock: MutableStateFlow<Boolean>) = flow<String?> {
                answer.first { it }
                emit(if (lock.value) "Private" else "Public")
            }.stateIn(scope, whileShelvesVisible(lock), null)

            val hiddenPage = page(unlocked)
            val publicPage = page(ordinary)
            withTimeout(15_000) {
                val readers = launch {
                    launch { hiddenPage.collect {} }
                    launch { publicPage.collect {} }
                }
                hiddenPage.first { it == "Private" }
                publicPage.first { it == "Public" }
                readers.cancelAndJoin()
                delay(5_100)
                answer.value = false
                unlocked.value = false
                // No observer or database response is needed to expire the private cache.
                withTimeout(2_000) { while (hiddenPage.value != null) delay(10) }
                assertNull(hiddenPage.value)
                assertEquals("Public", publicPage.value)
                answer.value = true
                assertEquals("Public", hiddenPage.first { it != null })

                // Relocking with a subscriber must restart the filtered query too.
                unlocked.value = true
                val visiblePage = page(unlocked)
                val visible = launch { visiblePage.collect {} }
                visiblePage.first { it == "Private" }
                answer.value = false
                unlocked.value = false
                visiblePage.first { it == null }
                answer.value = true
                assertEquals("Public", visiblePage.first { it != null })
                visible.cancelAndJoin()
            }
        } finally {
            scope.cancel()
        }
    }
}
