package io.grimoire.app.di

import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds

/**
 * Work a build variant adds to the start of the app, run at the end of
 * `GrimoireApp.onCreate`. A release build adds none; a debug build adds its
 * developer tools.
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
