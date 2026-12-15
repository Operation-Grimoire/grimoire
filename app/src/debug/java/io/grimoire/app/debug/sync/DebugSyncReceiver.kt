package io.grimoire.app.debug.sync

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Takes the [DebugSyncCommand]s of a developer. The debug manifest guards it with
 * `android.permission.DUMP`, which `adb shell` holds and no installed app can, so
 * only a connected computer can start or steer sync. A release build has neither the
 * receiver nor this class.
 *
 * What came of a command is the broadcast's result data, which `am broadcast` prints,
 * and a line under the [DebugSync.TAG] log tag.
 */
class DebugSyncReceiver : BroadcastReceiver() {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Access {
        fun debugSync(): DebugSync
    }

    override fun onReceive(context: Context, intent: Intent) {
        val command = try {
            DebugSyncCommand.parse(intent.action, intent::getStringExtra) ?: return
        } catch (refused: IllegalArgumentException) {
            answer(Activity.RESULT_CANCELED, "refused: ${refused.message}")
            return
        }
        val sync = EntryPointAccessors.fromApplication(context.applicationContext, Access::class.java).debugSync()
        val pending = goAsync()
        sync.scope.launch {
            val (code, text) = try {
                Activity.RESULT_OK to sync.handle(command)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Activity.RESULT_CANCELED to "failed: ${failure.javaClass.simpleName}: ${failure.message}"
            }
            Log.i(DebugSync.TAG, text)
            try {
                pending.setResult(code, text, null)
            } finally {
                pending.finish()
            }
        }
    }

    private fun answer(code: Int, text: String) {
        Log.w(DebugSync.TAG, text)
        if (isOrderedBroadcast) setResult(code, text, null)
    }
}
