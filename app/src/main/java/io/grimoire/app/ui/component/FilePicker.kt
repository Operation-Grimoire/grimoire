package io.grimoire.app.ui.component

import android.content.ActivityNotFoundException
import androidx.activity.result.ActivityResultLauncher

/** Opens the system picker, or calls [onMissing] when the device has no app for it. */
internal fun <I> ActivityResultLauncher<I>.launchPicker(input: I, onMissing: () -> Unit) {
    try {
        launch(input)
    } catch (_: ActivityNotFoundException) {
        onMissing()
    }
}
