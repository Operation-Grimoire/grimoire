package io.grimoire.app.ui.screen.extensions

import android.app.Activity
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.grimoire.app.R
import io.grimoire.app.extension.ExtensionInstallCoordinator
import io.grimoire.app.extension.TofuConfirmationRequest

internal val LocalInstallDialogOpen = compositionLocalOf { false }

internal data class InstallDialogs(val request: TofuConfirmationRequest?, val nextName: String?) {
    val visible get() = request != null || nextName != null
    fun allowUpdate(cloudIntroOpen: Boolean) = !visible && !cloudIntroOpen
    fun blockCloudIntro(cloudIntroOpen: Boolean, updateReady: Boolean) =
        visible || (!cloudIntroOpen && updateReady)
}

@Composable
internal fun installDialogs(coordinator: ExtensionInstallCoordinator): InstallDialogs {
    val nextName by coordinator.nextName.collectAsState()
    val request by coordinator.pendingTofu.collectAsState()
    return InstallDialogs(request, nextName)
}

/** Owned by the activity, outside the navigation graph. Destination changes cannot drop the result. */
@Composable
internal fun SystemInstallPrompt(
    activity: ComponentActivity,
    coordinator: ExtensionInstallCoordinator,
    dialogs: InstallDialogs = installDialogs(coordinator),
) {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        coordinator.onSystemInstallResult(installed = it.resultCode == Activity.RESULT_OK)
    }
    DisposableEffect(activity, coordinator) {
        onDispose {
            if (activity.isFinishing) coordinator.onSystemInstallResult(installed = false)
        }
    }
    LaunchedEffect(activity, coordinator) {
        activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            coordinator.pendingSystemInstall.collect { pending ->
                if (pending != null) coordinator.handOff(pending) { file ->
                    val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.provider", file)
                    launcher.launch(Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        putExtra(Intent.EXTRA_RETURN_RESULT, true)
                    })
                }
            }
        }
    }

    val (request, nextName) = dialogs
    if (request != null) {
        TofuTrustDialog(request, { coordinator.answer(it, true) }, { coordinator.answer(it, false) })
    } else {
        nextName?.let { name ->
            AlertDialog(
                onDismissRequest = coordinator::cancelRemaining,
                title = { Text(name) },
                confirmButton = {
                    TextButton(onClick = coordinator::proceed) { Text(stringResource(R.string.action_install)) }
                },
                dismissButton = {
                    TextButton(onClick = coordinator::cancelRemaining) { Text(stringResource(R.string.cancel_remaining)) }
                },
            )
        }
    }
}
