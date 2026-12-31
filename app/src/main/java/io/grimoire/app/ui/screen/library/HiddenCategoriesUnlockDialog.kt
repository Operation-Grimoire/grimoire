package io.grimoire.app.ui.screen.library

import androidx.lifecycle.withResumed
import androidx.lifecycle.compose.LocalLifecycleOwner
import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import io.grimoire.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** A PIN is 4 to 8 digits. */
internal val PIN_LENGTHS = 4..8

/** [text] as far as it can be a new PIN. */
internal fun pinDigits(text: String): String = text.filter { it in '0'..'9' }.take(PIN_LENGTHS.last)

/** What a surface needs to unlock hidden categories: the PIN check and the biometric shortcut. */
class HiddenCategoriesUnlock(
    val biometricEnabled: Boolean,
    val onVerifyPin: suspend (String) -> Boolean,
    val onUnlockedByBiometric: () -> Unit,
)

/** The PIN being typed, shared by the unlock dialog and by dialogs that unlock in place. */
@Stable
internal class HiddenCategoriesUnlockState(
    private val scope: CoroutineScope,
    private val incorrectPinMessage: String,
    private val unlock: () -> HiddenCategoriesUnlock,
    private val onUnlocked: () -> Unit,
) {
    var pin by mutableStateOf("")
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private var checking by mutableStateOf(false)
    /** How often this place has refused a PIN. */
    var refusals by mutableStateOf(0)
        private set

    val canSubmit: Boolean get() = pin.isNotBlank() && !checking

    fun onPinChange(value: String) {
        // PINs set by older versions can hold digits of other scripts, so accept any digit here.
        pin = value.filter(Char::isDigit).take(PIN_LENGTHS.last)
        error = null
    }

    fun submit() {
        if (!canSubmit) return
        checking = true
        scope.launch {
            val ok = unlock().onVerifyPin(pin)
            checking = false
            if (ok) {
                onUnlocked()
            } else {
                refusals++
                error = incorrectPinMessage
                pin = ""
            }
        }
    }

    fun promptBiometric(activity: FragmentActivity, title: String, showError: Boolean) {
        promptBiometric(
            activity = activity,
            title = title,
            onSuccess = {
                unlock().onUnlockedByBiometric()
                onUnlocked()
            },
            onError = { message -> if (showError && message != null) error = message },
        )
    }
}

@Composable
internal fun rememberHiddenCategoriesUnlockState(
    unlock: HiddenCategoriesUnlock,
    onUnlocked: () -> Unit,
): HiddenCategoriesUnlockState {
    val scope = rememberCoroutineScope()
    val currentUnlock by rememberUpdatedState(unlock)
    val currentOnUnlocked by rememberUpdatedState(onUnlocked)
    val incorrectPinMessage = stringResource(R.string.library_incorrect_pin)
    return remember(scope, incorrectPinMessage) {
        HiddenCategoriesUnlockState(scope, incorrectPinMessage, { currentUnlock }, { currentOnUnlocked() })
    }
}

/**
 * Whether another device or the website changed or removed the PIN since it was last used here.
 * Provided at the app root, so that every place that asks for the PIN says so.
 */
val LocalHiddenPinChanged = staticCompositionLocalOf { false }

/** Whether that left this device without a PIN: it was removed. */
val LocalHiddenPinRemoved = staticCompositionLocalOf { false }

/** Says only that the PIN changed or is gone, never anything about the PIN itself. */
@Composable
internal fun HiddenPinChangedNote(modifier: Modifier = Modifier) {
    if (LocalHiddenPinChanged.current) {
        Text(
            stringResource(
                if (LocalHiddenPinRemoved.current) R.string.hidden_pin_removed else R.string.hidden_pin_changed,
            ),
            modifier = modifier,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/** PIN field, with fingerprint or face offered first when the user turned that on. */
@Composable
internal fun HiddenCategoriesUnlockForm(state: HiddenCategoriesUnlockState, biometricEnabled: Boolean) {
    val context = LocalContext.current
    val canUseBiometric = biometricEnabled && remember(context) { context.canAuthenticateBiometric() }
    val title = stringResource(R.string.unlock_hidden_categories)
    var biometricAttempted by rememberSaveable { mutableStateOf(false) }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(canUseBiometric) {
        if (canUseBiometric && !biometricAttempted) {
            // The screen turning off locks, and can bring this up while nothing is on the screen.
            lifecycle.withResumed { }
            biometricAttempted = true
            // A dismissed prompt falls through to the PIN field.
            context.findFragmentActivity()?.let { state.promptBiometric(it, title, showError = false) }
        }
    }

    Column {
        // After a change from elsewhere the note says why the PIN no longer opens, and the first refusal
        // is not called incorrect as well. Who is refused again has read it: from then on, that the PIN is wrong.
        val saysChanged = LocalHiddenPinChanged.current && state.refusals < 2
        if (saysChanged) HiddenPinChangedNote(Modifier.padding(bottom = 8.dp))
        val error = state.error
        val message = error?.takeUnless { saysChanged && it == stringResource(R.string.library_incorrect_pin) }
        OutlinedTextField(
            value = state.pin,
            onValueChange = state::onPinChange,
            label = { Text(stringResource(R.string.library_pin)) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { state.submit() }),
            isError = error != null,
            supportingText = message?.let { { Text(it) } },
        )
        if (canUseBiometric) {
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = {
                context.findFragmentActivity()?.let { state.promptBiometric(it, title, showError = true) }
            }) { Text(stringResource(R.string.library_use_biometric)) }
        }
    }
}

@Composable
internal fun HiddenCategoriesUnlockButton(state: HiddenCategoriesUnlockState) {
    TextButton(enabled = state.canSubmit, onClick = state::submit) {
        Text(stringResource(R.string.library_unlock))
    }
}

@Composable
fun HiddenCategoriesUnlockDialog(
    biometricEnabled: Boolean,
    onVerifyPin: suspend (String) -> Boolean,
    onUnlockedByBiometric: () -> Unit,
    onDismiss: () -> Unit,
) {
    val state = rememberHiddenCategoriesUnlockState(
        unlock = HiddenCategoriesUnlock(biometricEnabled, onVerifyPin, onUnlockedByBiometric),
        onUnlocked = onDismiss,
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.unlock_hidden_categories)) },
        text = { HiddenCategoriesUnlockForm(state, biometricEnabled) },
        confirmButton = { HiddenCategoriesUnlockButton(state) },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

fun Context.canAuthenticateBiometric(): Boolean {
    val mgr = BiometricManager.from(this)
    val allowed = BiometricManager.Authenticators.BIOMETRIC_WEAK or
        BiometricManager.Authenticators.DEVICE_CREDENTIAL
    return mgr.canAuthenticate(allowed) == BiometricManager.BIOMETRIC_SUCCESS
}

private fun Context.findFragmentActivity(): FragmentActivity? {
    var ctx: Context? = this
    while (ctx != null) {
        if (ctx is FragmentActivity) return ctx
        ctx = (ctx as? android.content.ContextWrapper)?.baseContext
    }
    return null
}

private fun promptBiometric(
    activity: FragmentActivity,
    title: String,
    onSuccess: () -> Unit,
    onError: (String?) -> Unit,
) {
    val executor = ContextCompat.getMainExecutor(activity)
    val prompt = BiometricPrompt(activity, executor, object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
            onSuccess()
        }

        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
            onError(errString.toString())
        }

        override fun onAuthenticationFailed() {
            // user can retry; do nothing
        }
    })
    val info = BiometricPrompt.PromptInfo.Builder()
        .setTitle(title)
        .setAllowedAuthenticators(
            BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        )
        .build()
    prompt.authenticate(info)
}
