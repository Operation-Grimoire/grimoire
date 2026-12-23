package io.grimoire.app.ui.screen.settings.hidden

import androidx.compose.ui.focus.onFocusChanged
import io.grimoire.app.ui.screen.settings.common.SettingsSwitchRow
import io.grimoire.app.ui.screen.settings.common.SettingsNavRow
import io.grimoire.app.ui.screen.settings.common.SettingsSectionHeader
import io.grimoire.ui.icon.*
import io.grimoire.ui.component.PlainTooltipIconButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import io.grimoire.app.ui.screen.library.canAuthenticateBiometric
import io.grimoire.app.R

@OptIn(ExperimentalMaterial3Api::class)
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

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                        Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                title = { Text(stringResource(R.string.hidden_title)) },
            )
        },
    ) { padding ->
        LazyColumn(Modifier.padding(padding)) {
            when {
                hasPin == null -> Unit

                hasPin == false -> item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.hidden_setup_benefit)) },
                        supportingContent = {
                            Text(stringResource(R.string.hidden_setup_pin_summary))
                        },
                    )
                    Button(
                        onClick = { showSetPin = true },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    ) { Text(stringResource(R.string.hidden_setup_pin_action)) }
                }

                !isUnlocked -> item {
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
                    item {
                        SettingsNavRow(
                            title = stringResource(R.string.hidden_change_pin),
                            onClick = { showChangePin = true },
                        )
                    }
                    item {
                        val biometricAvailable = context.canAuthenticateBiometric()
                        SettingsSwitchRow(
                            title = stringResource(R.string.hidden_biometric),
                            subtitle = if (biometricAvailable) {
                                null
                            } else {
                                stringResource(R.string.hidden_biometric_unavailable)
                            },
                            checked = biometricEnabled && biometricAvailable,
                            enabled = biometricAvailable,
                            onCheckedChange = { viewModel.setBiometricEnabled(it) },
                        )
                    }
                    item {
                        SettingsSwitchRow(
                            title = stringResource(R.string.hidden_show_in_all),
                            subtitle = stringResource(R.string.hidden_show_in_all_summary),
                            checked = includeHiddenInAll,
                            onCheckedChange = { viewModel.setIncludeHiddenInAll(it) },
                        )
                    }
                    item { SettingsSectionHeader(stringResource(R.string.hidden_categories_section)) }
                    items(categories) { cat ->
                        SettingsSwitchRow(
                            title = cat.name,
                            subtitle = if (cat.isDefault) stringResource(R.string.hidden_default_category) else null,
                            checked = cat.isHidden,
                            enabled = !cat.isDefault,
                            onCheckedChange = { viewModel.setCategoryHidden(cat, it) },
                        )
                    }
                    item {
                        Spacer(Modifier.height(24.dp))
                        OutlinedButton(
                            onClick = { showRemoveConfirm = true },
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp),
                        ) { Text(stringResource(R.string.hidden_remove_pin_action)) }
                        Spacer(Modifier.height(16.dp))
                    }
                }
            }
        }
    }

    if (showSetPin) {
        PinEntryDialog(
            title = stringResource(R.string.hidden_setup_pin_action),
            onConfirm = { pin ->
                viewModel.setPin(pin)
                showSetPin = false
            },
            onDismiss = { showSetPin = false },
        )
    }

    if (showChangePin) {
        PinEntryDialog(
            title = stringResource(R.string.hidden_change_pin),
            onConfirm = { pin ->
                viewModel.setPin(pin)
                showChangePin = false
            },
            onDismiss = { showChangePin = false },
        )
    }

    if (showUnlock) {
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
                }) { Text(stringResource(R.string.hidden_remove_pin_action), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showRemoveConfirm = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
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
    val digits: (String) -> String = { text -> text.filter { c -> c in '0'..'9' }.take(MAX_PIN_LENGTH) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = digits(it) },
                    label = { Text(stringResource(R.string.hidden_pin_label)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                )
                OutlinedTextField(
                    value = confirm,
                    onValueChange = {
                        confirm = digits(it)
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
                enabled = pin.length in MIN_PIN_LENGTH..MAX_PIN_LENGTH && confirm == pin,
                onClick = { onConfirm(pin) },
            ) { Text(title) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

private const val MIN_PIN_LENGTH = 4
private const val MAX_PIN_LENGTH = 8
