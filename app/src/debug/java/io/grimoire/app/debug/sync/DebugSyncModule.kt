package io.grimoire.app.debug.sync

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import io.grimoire.app.di.AppStartHook
import io.grimoire.app.di.SyncHold
import io.grimoire.app.util.isMainProcess

/**
 * Turns sync back on when a debug build starts, if a developer had it on. Only in the
 * app's main process: a helper process runs `GrimoireApp.onCreate` too, and a second
 * engine on the same database would sync at the same time as the first.
 */
@Module
@InstallIn(SingletonComponent::class)
object DebugSyncModule {
    @Provides
    @IntoSet
    fun resumeDebugSync(@ApplicationContext context: Context, sync: dagger.Lazy<DebugSync>): AppStartHook =
        AppStartHook { if (isMainProcess(context)) sync.get().resume() }

    /** A saved `adb` connection keeps sign-in from starting the runner too, so the two never race. */
    @Provides
    fun debugSyncHold(sync: dagger.Lazy<DebugSync>): SyncHold = SyncHold { sync.get().holdsRunner() }
}
