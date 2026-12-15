package io.grimoire.app.debug.sync

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import io.grimoire.app.di.AppStartHook

/** Turns sync back on when a debug build starts, if a developer had it on. */
@Module
@InstallIn(SingletonComponent::class)
object DebugSyncModule {
    @Provides
    @IntoSet
    fun resumeDebugSync(sync: dagger.Lazy<DebugSync>): AppStartHook = AppStartHook { sync.get().resume() }
}
