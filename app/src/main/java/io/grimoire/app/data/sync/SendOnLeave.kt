package io.grimoire.app.data.sync

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import io.grimoire.app.data.preferences.IncognitoManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/**
 * Sends the reading place when the app is left. Android freezes an app soon after nobody
 * looks at it any more and closes the network to it, so the runner's own timer cannot be
 * relied on. The runner is asked to send at once, which mostly is enough, and [enqueue]
 * hands the system one piece of work that makes sure of it: later, offline, or after the
 * app was killed. With nothing to send nothing happens.
 *
 * Nothing is sent from Incognito, not even what was read before it: that goes with the
 * next sync after it.
 */
class SendOnLeave(
    private val runner: SyncRunner,
    private val scope: CoroutineScope,
    private val incognito: () -> Boolean,
    private val enqueue: () -> Unit,
) {
    /** The app was left, or read-aloud ended with nobody looking. Returns at once. */
    fun left() {
        if (incognito()) return
        scope.launch {
            try {
                if (runner.sendNow()) enqueue()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // The changes are kept, and go with the next sync.
                Log.w("GrimoireSync", "Could not send on leaving", failure)
            }
        }
    }
}

/**
 * What [SendOnLeave] could not see through: sends what waits as soon as there is a network,
 * through the app's one [SyncRunner]. In a new process the runner is started by the app
 * itself, for the account signed in then; with none there is nothing to do.
 */
@HiltWorker
class SendOnLeaveWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val runner: SyncRunner,
    private val incognito: IncognitoManager,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        if (sendAfterLeaving(runner) { incognito.enabled.value } == SyncRunner.Sending.LATER && runAttemptCount < MAX_TRIES) {
            Result.retry()
        } else {
            Result.success()
        }

    companion object {
        const val NAME = "sync_send_on_leave"

        /** With the wait doubling from half a minute, this goes on for more than a day. After it, the next sync sends. */
        private const val MAX_TRIES = 12

        fun request(): OneTimeWorkRequest = OneTimeWorkRequestBuilder<SendOnLeaveWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            // Before Android 12 expedited work runs as a foreground service with a notification, which this is not worth.
            .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST) }
            .build()

        /** One at a time. A new departure starts the waits over. */
        fun enqueue(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, request())
        }

        /** Ensures a network-constrained sync job is queued when going offline, without churning an existing one. */
        fun enqueueIfNeeded(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.KEEP, request())
        }
    }
}

/**
 * Has the system wake the app for what waits for a network. Not in Incognito: the work would end at once with everything
 * still waiting, and Android closes the network again after it, so each work would lead to the next.
 */
internal fun askForWork(incognito: () -> Boolean, enqueue: () -> Unit) {
    if (!incognito()) enqueue()
}

/** The work of [SendOnLeaveWorker], within [SEND_TIMEOUT] so that it never keeps the device awake for long. */
internal suspend fun sendAfterLeaving(runner: SyncRunner, incognito: () -> Boolean): SyncRunner.Sending {
    if (incognito()) return SyncRunner.Sending.STOPPED
    // The app starts the runner when its process starts, once the saved session is read.
    withTimeoutOrNull(START_TIMEOUT) { while (runner.connection == null) delay(100) } ?: return SyncRunner.Sending.STOPPED
    return withTimeoutOrNull(SEND_TIMEOUT) { runner.sendWaiting() } ?: SyncRunner.Sending.LATER
}

internal const val START_TIMEOUT = 10_000L
internal const val SEND_TIMEOUT = 45_000L
