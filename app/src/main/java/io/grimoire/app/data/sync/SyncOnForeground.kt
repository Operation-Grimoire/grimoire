package io.grimoire.app.data.sync

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

/**
 * Asks for a sync each time the app comes to the foreground. It watches the process, so
 * moving between the app's own screens, or a rotation, is not coming back.
 * [SyncRunner.refresh] decides whether one runs.
 */
internal class SyncOnForeground(private val refresh: () -> Unit) : DefaultLifecycleObserver {
    override fun onStart(owner: LifecycleOwner) = refresh()
}
