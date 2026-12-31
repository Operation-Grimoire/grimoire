package io.grimoire.app.domain.auth

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/** Android's installer, opened by the app for an offer. */
internal interface OfferInstallTrip {
    /** Right before the app opens the installer. */
    fun started()

    /** The installer answered, or could not be opened. */
    fun ended()
}

/**
 * Locks hidden categories at once when the screen turns off, and once the app was left for
 * [GRACE_MILLIS]. Leaving does not lock at once: the file picker, a share sheet and the in-app browser
 * also put the app in the background.
 *
 * One trip gets longer, up to [TRIP_MILLIS] from its start: the app opened Android's installer for an
 * offer while Android does not let it install yet, so the installer sends the reader to the "Install
 * unknown apps" setting. The extra time ends as soon as the app is on screen again, the
 * installer answers, or the reader goes home or to the recent apps. From then on [GRACE_MILLIS]
 * since the app was left counts, so leaving at second 105 locks at second 135: the limit shortens nobody's
 * [GRACE_MILLIS].
 *
 * Android tells the process late that it was left, and a sleeping device tells it on waking only. When the
 * reader went elsewhere before that, the time away counts from there.
 *
 * In memory only: a new process starts locked. Android 11 ends the process when the reader allows the
 * app to install, so there the longer time does not help. Main thread only.
 */
@Singleton
class HiddenRelock internal constructor(
    private val scope: CoroutineScope,
    /** Goes on while the device sleeps, which the wait below does not. */
    private val now: () -> Long,
    private val mayInstall: () -> Boolean,
    /** Calls back when the reader goes home or to the recent apps. Returns how to stop watching. */
    private val watchLeaving: (() -> Unit) -> () -> Unit,
    private val lock: () -> Unit,
) : OfferInstallTrip {
    @Inject constructor(@ApplicationContext context: Context, auth: dagger.Lazy<HiddenCategoriesAuthManager>) : this(
        ProcessLifecycleOwner.get().lifecycleScope,
        SystemClock::elapsedRealtime,
        { context.packageManager.canRequestPackageInstalls() },
        { left -> watchLeaving(context, left) },
        { auth.get().lock() },
    )

    private var leftAt: Long? = null
    /** The reader turned to something else during a trip, and Android has not said yet that the app was left. */
    private var turnedAwayAt: Long? = null
    private var tripUntil: Long? = null
    private var stopWatching: (() -> Unit)? = null
    private var waiting: Job? = null
    private var limit: Job? = null

    override fun started() {
        if (mayInstall()) return
        endTrip()
        turnedAwayAt = null
        tripUntil = now() + TRIP_MILLIS
        stopWatching = watchLeaving(::turnedAway)
        limit?.cancel()
        // Also when the app is never left: the installer can stay open over it.
        limit = scope.launch {
            delay(TRIP_MILLIS)
            endTrip()
            // This wait stands still while the device sleeps. The app was in use for all of it.
            turnedAwayAt = null
        }
    }

    // Home can precede both the installer answer and a late stop. Keep the first sign
    // even if the gesture might have been cancelled, so time asleep still counts.
    private fun turnedAway() {
        if (leftAt == null) turnedAwayAt = now()
        ended()
    }

    override fun ended() {
        if (tripUntil == null) return
        endTrip()
        if (leftAt != null) lockWhenDue()
    }

    /**
     * The screen turned off: locked now, whatever was waited for. Told twice, by the screen
     * that pauses and by Android's broadcast, whichever comes first.
     */
    fun screenOff() {
        waiting?.cancel()
        waiting = null
        limit?.cancel()
        endTrip()
        leftAt = null
        turnedAwayAt = null
        lock()
    }

    /** The app is no longer on screen. */
    fun left() {
        leftAt = turnedAwayAt ?: now()
        turnedAwayAt = null
        lockWhenDue()
    }

    /** The app has the reader's attention again. It may have lost it without ever being [left]. */
    fun resumed() {
        val since = turnedAwayAt ?: return
        turnedAwayAt = null
        if (now() >= since + GRACE_MILLIS) lock()
    }

    /** The app is on screen again. */
    fun returned() {
        val late = leftAt != null && now() >= due()
        waiting?.cancel()
        waiting = null
        leftAt = null
        limit?.cancel()
        endTrip()
        if (late) lock()
    }

    private fun due() = maxOf((leftAt ?: now()) + GRACE_MILLIS, tripUntil ?: 0L)

    private fun lockWhenDue() {
        waiting?.cancel()
        waiting = scope.launch {
            delay(due() - now())
            leftAt = null
            endTrip()
            lock()
        }
    }

    private fun endTrip() {
        tripUntil = null
        stopWatching?.invoke()
        stopWatching = null
    }

    internal companion object {
        const val GRACE_MILLIS = 30_000L
        const val TRIP_MILLIS = 120_000L

        private fun watchLeaving(context: Context, left: () -> Unit): () -> Unit {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = left()
            }
            // Android sends this one for the home and recents buttons and gestures.
            @Suppress("DEPRECATION")
            val actions = IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
            ContextCompat.registerReceiver(context, receiver, actions, ContextCompat.RECEIVER_NOT_EXPORTED)
            return { context.unregisterReceiver(receiver) }
        }
    }
}
