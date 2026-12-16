package io.grimoire.app.di

import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds

/**
 * Work added to the start of the app, run at the end of `GrimoireApp.onCreate`:
 * account sync in every build, and a debug build's developer tools.
 */
fun interface AppStartHook {
    fun onAppStart()
}

@Module
@InstallIn(SingletonComponent::class)
abstract class AppStartModule {
    /** Declared here so that a variant that adds nothing has an empty set. */
    @Multibinds
    abstract fun appStartHooks(): Set<AppStartHook>
}
