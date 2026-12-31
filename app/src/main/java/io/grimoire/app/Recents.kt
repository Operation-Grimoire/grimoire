package io.grimoire.app

import android.os.PowerManager
import android.os.Build
import android.app.Activity
import android.app.Application
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.annotation.RequiresApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.lifecycleScope
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.domain.auth.RecentsPictures
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
@RequiresApi(33)
internal class Recents @Inject constructor(
    auth: HiddenCategoriesAuthManager,
    database: dagger.Lazy<AppDatabase>,
) : Application.ActivityLifecycleCallbacks {
    val pictures = RecentsPictures<Activity> { activity, enabled -> activity.setRecentsScreenshotEnabled(enabled) }

    init {
        auth.observeSession(pictures::sessionChanged)
        ProcessLifecycleOwner.get().lifecycleScope.launch(Dispatchers.IO) {
            pictures.session.collectLatest { session ->
                if (!session.unlocked) return@collectLatest
                val db = database.get()
                db.invalidationTracker.createFlow("categories").collect {
                    // Cover a first hidden category arriving via settings, restore or sync
                    // while the PIN is already open. Stay covered during the lookup.
                    pictures.categoriesChanged(session, hidden = true)
                    if (db.categoryDao().getAllOnce().none { it.isHidden }) {
                        pictures.categoriesChanged(session, hidden = false)
                    }
                }
            }
        }
    }

    override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) =
        pictures.created(activity, showsBooks = activity is MainActivity)
    override fun onActivityDestroyed(activity: Activity) = pictures.destroyed(activity)
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}

/**
 * Whether hidden categories are open, or were until the screen went off: the screen-off lock can
 * come before the pause, with the old page still drawn. Without a PIN they are never open.
 */
@Composable
private fun MainActivity.rememberHiddenShown(): () -> Boolean {
    val power = getSystemService(PowerManager::class.java)
    var shown by remember { mutableStateOf(hiddenAuth.isUnlocked.value) }
    LaunchedEffect(Unit) {
        hiddenAuth.isUnlocked.collect { open -> if (open || power.isInteractive) shown = open }
    }
    DisposableEffect(Unit) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) shown = hiddenAuth.isUnlocked.value
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    return { shown || hiddenAuth.isUnlocked.value }
}

/** Before Android 13: the same cover for the time the screen is off, until the locked page is composed. */
@Composable
internal fun MainActivity.CoverWhileScreenOff() {
    val background by rememberUpdatedState(MaterialTheme.colorScheme.background.toArgb())
    var uncover by remember { mutableStateOf<(() -> Unit)?>(null) }
    val hiddenShown = rememberHiddenShown()
    DisposableEffect(Unit) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE && uncover == null && hiddenShown() &&
                !getSystemService(PowerManager::class.java).isInteractive
            ) {
                uncover = coverWindows(background)
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            uncover?.invoke()
        }
    }
    val state by lifecycle.currentStateAsState()
    val covered = uncover ?: return
    if (state != Lifecycle.State.RESUMED) return
    LaunchedEffect(covered) {
        // One frame to recompose, and the next is drawn without the cover.
        withFrameNanos { }
        withFrameNanos { }
        covered()
        uncover = null
    }
}

// Android can snapshot the whole task when another app owns the top activity.
// Cover our windows, including dialogs, without detaching the page or changing focus.
private fun MainActivity.coverWindows(color: Int): () -> Unit {
    val decor = window.decorView
    val token = (decor.layoutParams as? WindowManager.LayoutParams)?.token
    // Dialogs can only be found from Android 10 on.
    val roots = if (Build.VERSION.SDK_INT >= 29) WindowInspector.getGlobalWindowViews() else listOf(decor)
    val restore = roots.filter { root ->
        val owner = (root.layoutParams as? WindowManager.LayoutParams)?.token
        root === decor || owner != null && (owner == token || owner == decor.windowToken)
    }.map { root ->
        val foreground = root.foreground
        val accessibility = root.importantForAccessibility
        root.foreground = ColorDrawable(color)
        root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        return@map {
            root.foreground = foreground
            root.importantForAccessibility = accessibility
        }
    }
    return { restore.forEach { it() } }
}

/** Wait for the public composition on return, including after a dialog or an installer trip. */
@RequiresApi(33)
@Composable
internal fun MainActivity.RestoreRecentsPicture(pictures: RecentsPictures<Activity>) {
    val background by rememberUpdatedState(MaterialTheme.colorScheme.background.toArgb())
    var uncover by remember { mutableStateOf<(() -> Unit)?>(null) }
    val hiddenShown = rememberHiddenShown()
    DisposableEffect(pictures) {
        fun coverIfNeeded() {
            val screenOff = !getSystemService(PowerManager::class.java).isInteractive
            if (uncover == null && (screenOff && hiddenShown() || pictures.session.value.unlocked && pictures.frame.value == null)) {
                uncover = coverWindows(background)
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) coverIfNeeded()
            if (event == Lifecycle.Event.ON_RESUME && pictures.session.value.unlocked) {
                uncover?.invoke()
                uncover = null
            }
        }
        lifecycle.addObserver(observer)
        // After recreation behind another activity the pause can precede setContent.
        if (lifecycle.currentState != Lifecycle.State.RESUMED) coverIfNeeded()
        onDispose {
            lifecycle.removeObserver(observer)
            // Android can keep the same decor view for the replacement activity.
            uncover?.invoke()
        }
    }

    val pending by pictures.frame.collectAsState()
    val request = pending ?: return
    val state by lifecycle.currentStateAsState()
    if (state != Lifecycle.State.RESUMED) return
    // A background lock can leave the old page attached until Compose gets its first
    // frame. Keep it covered through recomposition, even if a dialog has focus.
    if (uncover != null) {
        LaunchedEffect(request) {
            withFrameNanos { }
            if (lifecycle.currentState == Lifecycle.State.RESUMED) {
                uncover?.invoke()
                uncover = null
            }
        }
        return
    }
    if (!LocalWindowInfo.current.isWindowFocused) return
    val view = LocalView.current
    LaunchedEffect(request) {
        // Let resumed screen collectors recompose, then require an actual submitted frame.
        // A pre-draw alone may be cancelled or still leave the old surface in Recents.
        withFrameNanos { }
        if (!view.isHardwareAccelerated) return@LaunchedEffect
        pictures.restore(this@RestoreRecentsPicture, request) { committed ->
            val observer = view.viewTreeObserver
            val callback = Runnable {
                if (view.isAttachedToWindow && view.hasWindowFocus() && lifecycle.currentState == Lifecycle.State.RESUMED) {
                    committed()
                }
            }
            observer.registerFrameCommitCallback(callback)
            view.invalidate()
            return@restore { if (observer.isAlive) observer.unregisterFrameCommitCallback(callback) }
        }
    }
}
