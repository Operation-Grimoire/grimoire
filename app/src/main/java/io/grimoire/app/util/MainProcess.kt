package io.grimoire.app.util

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process

/**
 * Whether this is the app's main process. A helper process runs `GrimoireApp.onCreate`
 * too, and work that must happen once per app (a sync runner on the database) belongs
 * to the main one only.
 */
fun isMainProcess(context: Context): Boolean {
    val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        Application.getProcessName()
    } else {
        context.getSystemService(ActivityManager::class.java)
            .runningAppProcesses.orEmpty().firstOrNull { it.pid == Process.myPid() }?.processName
    }
    return name == context.applicationInfo.processName
}
