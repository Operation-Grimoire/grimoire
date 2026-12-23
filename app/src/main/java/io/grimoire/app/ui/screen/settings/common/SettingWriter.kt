package io.grimoire.app.ui.screen.settings.common

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Saves settings that apply as soon as they are changed. Writes run one at a time in the
 * order they were made, and one that has begun finishes even when the screen is closed.
 */
internal class SettingWriter(private val scope: CoroutineScope) {
    private val mutex = Mutex()

    fun write(block: suspend () -> Unit): Job = scope.launch {
        withContext(NonCancellable) { mutex.withLock { block() } }
    }
}
