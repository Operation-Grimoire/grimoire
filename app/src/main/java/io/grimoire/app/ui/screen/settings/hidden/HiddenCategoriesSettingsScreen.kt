package io.grimoire.app.ui.screen.settings.hidden

import androidx.compose.ui.focus.onFocusChanged
import io.grimoire.app.ui.component.shownName
import io.grimoire.app.ui.screen.settings.common.SettingsSwitchRow
import io.grimoire.app.ui.screen.settings.common.SettingsPageScaffold
import io.grimoire.app.ui.screen.settings.common.SettingsSectionHeader
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.SettingsNavRow
import io.grimoire.app.ui.settings.SettingsSwitchRow
import io.grimoire.app.ui.settings.settingAnchor
import io.grimoire.app.ui.settings.titleText
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.ui.screen.library.HiddenCategoriesUnlockDialog
import io.grimoire.app.ui.screen.library.HiddenPinChangedNote
import io.grimoire.app.ui.screen.library.PIN_LENGTHS
import io.grimoire.app.ui.screen.library.pinDigits
import io.grimoire.app.ui.screen.library.canAuthenticateBiometric
import io.grimoire.app.R

@Composable
fun HiddenCategoriesSettingsScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: HiddenCategoriesSettingsViewModel = hiltViewModel(),
) {
    val hasPin by viewModel.hasPin.collectAsState()
    val isUnlocked by viewModel.isUnlocked.collectAsState()
    val biometricEnabled by viewModel.biometricEnabled.collectAsState()
    val categories by viewModel.categories.collectAsState()
    val includeHiddenInAll by viewModel.includeHiddenInAll.collectAsState()
    val context = LocalContext.current

    var showSetPin by remember { mutableStateOf(false) }
    var showChangePin by remember { mutableStateOf(false) }
    var showUnlock by remember { mutableStateOf(false) }
    var showRemoveConfirm by remember { mutableStateOf(false) }

    SettingsPageScaffold(stringResource(R.string.hidden_title), onNavigateBack, modifier) {
        when {
            hasPin == null -> Unit

            hasPin == false -> {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.hidden_setup_benefit)) },
                    supportingContent = { Text(stringResource(R.string.hidden_setup_pin_summary)) },
                )
                HiddenPinChangedNote(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp))
                Button(
                    onClick = { showSetPin = true },
                    modifier = Modifier.padding(horizontal = 16.dp).settingAnchor(SettingEntry.SetUpPin),
                ) { Text(SettingEntry.SetUpPin.titleText) }
            }

            !isUnlocked -> {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.hidden_locked)) },
                    supportingContent = { Text(stringResource(R.string.hidden_locked_summary)) },
                )
                Button(
                    onClick = { showUnlock = true },
                    modifier = Modifier.padding(horizontal = 16.dp),
                ) { Text(stringResource(R.string.library_unlock)) }
            }

            else -> {
                val biometricAvailable = context.canAuthenticateBiometric()
                SettingsNavRow(SettingEntry.ChangePin, onClick = { showChangePin = true })
                SettingsSwitchRow(
                    SettingEntry.BiometricUnlock,
                    subtitle = if (biometricAvailable) null else stringResource(R.string.hidden_biometric_unavailable),
                    checked = biometricEnabled && biometricAvailable,
                    enabled = biometricAvailable,
                    onCheckedChange = { viewModel.setBiometricEnabled(it) },
                )
                SettingsSwitchRow(
                    SettingEntry.HiddenInAllTab,
                    subtitle = stringResource(R.string.hidden_show_in_all_summary),
                    checked = includeHiddenInAll,
                    onCheckedChange = { viewModel.setIncludeHiddenInAll(it) },
                )
                SettingsSectionHeader(stringResource(R.string.hidden_categories_section))
                categories.forEach { category ->
                    SettingsSwitchRow(
                        title = category.shownName(),
                        subtitle = if (category.isDefault) stringResource(R.string.hidden_default_category) else null,
                        checked = category.isHidden,
                        enabled = !category.isDefault,
                        onCheckedChange = { viewModel.setCategoryHidden(category, it) },
                    )
                }
                OutlinedButton(
                    onClick = { showRemoveConfirm = true },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier
                        .padding(start = 16.dp, end = 16.dp, top = 24.dp)
                        .settingAnchor(SettingEntry.RemovePin)
                        .fillMaxWidth(),
                ) { Text(SettingEntry.RemovePin.titleText) }
            }
        }
    }

    if (showSetPin) {
        PinEntryDialog(
            title = SettingEntry.SetUpPin.titleText,
            onConfirm = { pin ->
                viewModel.setPin(pin)
                showSetPin = false
            },
            onDismiss = { showSetPin = false },
        )
    }

    if (showChangePin) {
        PinEntryDialog(
            title = SettingEntry.ChangePin.titleText,
            onConfirm = { pin ->
                viewModel.setPin(pin)
                showChangePin = false
            },
            onDismiss = { showChangePin = false },
        )
    }

    if (showUnlock && hasPin == true && !isUnlocked) {
        HiddenCategoriesUnlockDialog(
            biometricEnabled = biometricEnabled,
            onVerifyPin = { pin -> viewModel.verifyAndUnlock(pin) },
            onUnlockedByBiometric = { viewModel.unlockFromBiometric() },
            onDismiss = { showUnlock = false },
        )
    }

    if (showRemoveConfirm) {
        AlertDialog(
            onDismissRequest = { showRemoveConfirm = false },
            title = { Text(stringResource(R.string.hidden_remove_pin_title)) },
            text = { Text(stringResource(R.string.hidden_remove_pin_message)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.clearPin()
                    showRemoveConfirm = false
                }) { Text(SettingEntry.RemovePin.titleText, color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showRemoveConfirm = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

internal enum class HiddenBookPrompt { SET_UP, UNLOCK }

internal fun hiddenBookPrompt(hidden: Boolean?, unlocked: Boolean, hasPin: Boolean?): HiddenBookPrompt? = when {
    hidden != true || unlocked || hasPin == null -> null
    hasPin -> HiddenBookPrompt.UNLOCK
    else -> HiddenBookPrompt.SET_UP
}

/** A book opened from a catalog, a quick view or a notification uses the same prompt. */
@Composable
internal fun HiddenBookDialog(
    hidden: Boolean?,
    onDismiss: () -> Unit,
    viewModel: HiddenCategoriesSettingsViewModel = hiltViewModel(),
) {
    val hasPin by viewModel.hasPin.collectAsState()
    val biometric by viewModel.biometricEnabled.collectAsState()
    var settingUp by remember { mutableStateOf(false) }
    val unlocked by viewModel.isUnlocked.collectAsState()
    when (hiddenBookPrompt(hidden, unlocked, hasPin)) {
        null -> Unit
        HiddenBookPrompt.UNLOCK -> HiddenCategoriesUnlockDialog(
            biometric, viewModel::verifyAndUnlock, viewModel::unlockFromBiometric, onDismiss,
        )
        HiddenBookPrompt.SET_UP -> if (settingUp) {
            PinEntryDialog(
                title = SettingEntry.SetUpPin.titleText,
                onConfirm = { pin -> if (viewModel.hasPin.value == false) viewModel.setPin(pin) },
                onDismiss = onDismiss,
            )
        } else {
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(stringResource(R.string.hidden_title)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        HiddenPinChangedNote()
                        Text(stringResource(R.string.hidden_book_needs_pin))
                    }
                },
                confirmButton = {
                    TextButton(onClick = { settingUp = true }) { Text(SettingEntry.SetUpPin.titleText) }
                },
                dismissButton = {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
                },
            )
        }
    }
}

@Composable
private fun PinEntryDialog(
    title: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var pin by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var confirmTouched by remember { mutableStateOf(false) }
    var confirmFocused by remember { mutableStateOf(false) }
    // Not while typing: the second entry is always shorter than the first at first.
    val mismatch = confirmTouched && confirm.isNotEmpty() && confirm != pin &&
        (!confirmFocused || confirm.length >= pin.length)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = pinDigits(it) },
                    label = { Text(stringResource(R.string.hidden_pin_label)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                )
                OutlinedTextField(
                    value = confirm,
                    onValueChange = {
                        confirm = pinDigits(it)
                        confirmTouched = true
                    },
                    label = { Text(stringResource(R.string.hidden_confirm_pin)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    isError = mismatch,
                    // Always present, so the dialog keeps its height when the message appears.
                    supportingText = { Text(if (mismatch) stringResource(R.string.hidden_pin_mismatch) else "") },
                    modifier = Modifier.onFocusChanged { confirmFocused = it.isFocused },
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = pin.length in PIN_LENGTHS && confirm == pin,
                onClick = { onConfirm(pin) },
            ) { Text(title) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
