package io.grimoire.app.ui.screen.reader

import kotlinx.coroutines.CancellationException

/**
 * Runs [save] before the reader closes and returns whether everything was saved. In every other
 * case the reader stays open, so [resume] runs. That includes cancellation: the activity can be
 * recreated while a save is pending, and the reader's state outlives it.
 */
internal suspend fun saveBeforeExit(
    save: suspend () -> Boolean,
    onFailure: (Exception) -> Unit,
    resume: () -> Unit,
): Boolean {
    val saved = try {
        save()
    } catch (cancelled: CancellationException) {
        resume()
        throw cancelled
    } catch (failure: Exception) {
        onFailure(failure)
        false
    }
    if (!saved) resume()
    return saved
}
