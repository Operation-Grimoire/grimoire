package io.grimoire.app.data.tts

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.data.local.entity.ChapterEntity
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * UI-facing façade for read-aloud playback. Re-exposes [TtsPlaybackManager]'s state
 * flows and keeps service/intent plumbing out of ViewModels and Composables.
 */
@Singleton
class TtsController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val manager: TtsPlaybackManager,
) {
    val state: StateFlow<TtsPlaybackState> = manager.state
    val nowPlaying: StateFlow<TtsNowPlaying?> = manager.nowPlaying
    val chapterContent: StateFlow<TtsChapterContent?> = manager.chapterContent
    val progress: StateFlow<TtsProgress> = manager.progress
    val savedPlaces: SharedFlow<SpokenPlace> = manager.savedPlaces
    val failure: StateFlow<TtsFailure?> = manager.failure
    internal val completionNotice = manager.completionNotice

    /** Starts reading a chapter aloud, reusing already-loaded chapter data. */
    fun play(
        pkg: String,
        novelId: Long,
        chapterUrl: String,
        chapters: List<ChapterEntity>,
        startIndex: Int,
        input: TtsChapterInput?,
    ) {
        manager.prepare(pkg, novelId, chapterUrl, chapters, startIndex, input)
        val intent = Intent(context, TtsPlaybackService::class.java)
            .setAction(TtsPlaybackService.ACTION_START)
        ContextCompat.startForegroundService(context, intent)
    }

    fun togglePlayPause() = manager.togglePlayPause()
    fun stop() = manager.stop()
    fun next() = manager.skipNext()
    fun previous() = manager.skipPrevious()
    fun clearFailure() = manager.clearFailure()
    internal fun dismissCompletionError() = manager.dismissCompletionError()
    internal fun retryCompletionSave() = manager.retryCompletionSave()
}
