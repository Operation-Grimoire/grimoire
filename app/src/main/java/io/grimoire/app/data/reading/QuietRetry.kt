package io.grimoire.app.data.reading

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Repeats work whose failure is not worth telling anyone, a few times and ever more slowly.
 * Called on the main thread by its owner, which calls [schedule] after a failure and [reset]
 * once the work is done.
 */
internal class QuietRetry(
    private val scope: CoroutineScope,
    private val delaysMillis: List<Long> = listOf(2_000, 5_000, 15_000, 30_000),
    private val retry: suspend () -> Unit,
) {
    private var waiting: Job? = null
    private var attempts = 0

    fun schedule() {
        if (waiting?.isActive == true) return
        val pause = delaysMillis.getOrNull(attempts) ?: return
        attempts++
        waiting = scope.launch {
            delay(pause)
            // The retry may schedule the next one.
            waiting = null
            retry()
        }
    }

    fun reset() {
        cancel()
        attempts = 0
    }

    fun cancel() {
        waiting?.cancel()
        waiting = null
    }
}
