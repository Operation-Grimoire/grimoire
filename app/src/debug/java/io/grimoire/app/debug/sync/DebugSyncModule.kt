package io.grimoire.app.debug.sync

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import io.grimoire.app.di.AppStartHook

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

    private fun isMainProcess(context: Context): Boolean {
        val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            context.getSystemService(ActivityManager::class.java)
                .runningAppProcesses.orEmpty().firstOrNull { it.pid == Process.myPid() }?.processName
        }
        return name == context.applicationInfo.processName
    }
}
