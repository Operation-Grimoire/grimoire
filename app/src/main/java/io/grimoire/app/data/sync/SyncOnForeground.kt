package io.grimoire.app.data.sync

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

/**
 * Asks for a sync each time the app comes to the foreground, and says when it leaves. It
 * watches the process, so moving between the app's own screens, or a rotation, is not
 * coming back. [SyncRunner.returned] decides whether one runs.
 */
internal class SyncOnForeground(
    private val background: () -> Unit = {},
    private val refresh: () -> Unit,
) : DefaultLifecycleObserver {
    override fun onStart(owner: LifecycleOwner) = refresh()
    override fun onStop(owner: LifecycleOwner) = background()
}
