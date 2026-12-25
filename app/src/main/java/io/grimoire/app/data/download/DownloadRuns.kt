package io.grimoire.app.data.download

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The chapters each novel has had their turn with since its queue was last empty, so that a page
 * can say "3 of 12". The database does not keep which chapters were asked for together, so after
 * a restart of the app the count begins with what still waits.
 */
@Singleton
class DownloadRuns @Inject constructor() {
    private val _started = MutableStateFlow<Map<Long, Set<Long>>>(emptyMap())

    /** Chapter ids by novel id. */
    val started: StateFlow<Map<Long, Set<Long>>> = _started.asStateFlow()

    fun start(novelId: Long, chapterId: Long) =
        _started.update { it + (novelId to it[novelId].orEmpty() + chapterId) }

    /** New chapters were asked for: a novel that is not among those [stillRunning] begins again. */
    fun forgetFinished(stillRunning: Set<Long>) = _started.update { it.filterKeys(stillRunning::contains) }
}
