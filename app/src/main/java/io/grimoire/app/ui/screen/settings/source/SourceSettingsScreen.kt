package io.grimoire.app.ui.screen.settings.source

import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.focus.onFocusChanged
import io.grimoire.app.ui.screen.settings.common.SettingsSwitchRow
import io.grimoire.app.ui.screen.settings.common.SettingsNavRow
import io.grimoire.app.ui.screen.settings.common.SettingsSectionHeader
import io.grimoire.ui.icon.*
import io.grimoire.ui.component.PlainTooltipIconButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.api.model.pref.SourcePreference
import io.grimoire.app.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SourceSettingsScreen(
    onNavigateBack: () -> Unit,
    onNavigateToContentLanguages: () -> Unit,
    onNavigateToLogin: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SourceSettingsViewModel = hiltViewModel(),
) {
    val values by viewModel.values.collectAsState()
    val validation by viewModel.validation.collectAsState()
    val languageSummary by viewModel.languageSummary.collectAsState()

    // Leaving the screen, or the app, saves a text field that still has focus.
    LifecycleResumeEffect(viewModel) {
        onPauseOrDispose { viewModel.saveText() }
    }

    // Re-check sign-in every time the screen resumes. Navigating to the login
    // WebView recreates this entry/observer, so a "wasPaused" gate would reset
    // and miss the return; an unconditional resume check is what reliably picks
    // up a freshly-completed login. checkLoginState polls + de-dupes itself.
    if (viewModel.supportsWebViewLogin) {
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) viewModel.checkLoginState(retry = true)
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                        Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                title = { Text(viewModel.sourceName) },
            )
        },
    ) { padding ->
        if (viewModel.preferences.isEmpty() && !viewModel.isMultiLanguage &&
            !viewModel.supportsWebViewLogin && !viewModel.isMultiHost
        ) {
            Column(
                Modifier.fillMaxSize().padding(padding),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    stringResource(R.string.source_settings_empty),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@Scaffold
        }

        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Spacer(Modifier.height(4.dp))

            if (viewModel.isMultiLanguage) {
                SettingsNavRow(
                    title = stringResource(R.string.content_languages_title),
                    icon = AppIcons.Translate,
                    subtitle = when {
                        !languageSummary.override -> stringResource(R.string.language_override_off_helper)
                        languageSummary.languageCount == 0 -> stringResource(R.string.onboarding_languages_all)
                        else -> pluralStringResource(
                            R.plurals.source_settings_language_count,
                            languageSummary.languageCount,
                            languageSummary.languageCount,
                        )
                    },
                    onClick = onNavigateToContentLanguages,
                )
            }

            if (viewModel.isMultiHost) {
                val activeHost by viewModel.activeHost.collectAsState()
                var expanded by remember { mutableStateOf(false) }
                ExposedDropdownMenuBox(
                    expanded = expanded,
                    onExpandedChange = { expanded = !expanded },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    OutlinedTextField(
                        value = activeHost.substringAfter("://").ifEmpty { activeHost },
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(stringResource(R.string.source_settings_mirror)) },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor(MenuAnchorType.PrimaryNotEditable),
                    )
                    ExposedDropdownMenu(
                        expanded = expanded,
                        onDismissRequest = { expanded = false },
                    ) {
                        viewModel.hosts.forEach { host ->
                            DropdownMenuItem(
                                text = { Text(host.substringAfter("://").ifEmpty { host }) },
                                onClick = {
                                    viewModel.setActiveHost(host)
                                    expanded = false
                                },
                            )
                        }
                    }
                }
            }

            if (viewModel.supportsWebViewLogin) {
                val loginState by viewModel.loginState.collectAsState()
                val signedIn = loginState == SourceSettingsViewModel.LoginUiState.SIGNED_IN
                SettingsSectionHeader(stringResource(R.string.source_settings_account))
                ListItem(
                    headlineContent = {
                        Text(
                            stringResource(
                                when (loginState) {
                                    SourceSettingsViewModel.LoginUiState.SIGNED_IN -> R.string.source_settings_signed_in
                                    SourceSettingsViewModel.LoginUiState.SIGNED_OUT -> R.string.source_settings_not_signed_in
                                    SourceSettingsViewModel.LoginUiState.UNKNOWN -> R.string.source_settings_checking
                                },
                            ),
                        )
                    },
                    leadingContent = { Icon(AppIcons.AccountCircle, contentDescription = null) },
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (signedIn) {
                        OutlinedButton(onClick = onNavigateToLogin, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.account_sign_in_again))
                        }
                        OutlinedButton(onClick = viewModel::logout, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.account_sign_out))
                        }
                    } else {
                        Button(
                            onClick = onNavigateToLogin,
                            enabled = loginState != SourceSettingsViewModel.LoginUiState.UNKNOWN,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.account_sign_in))
                        }
                    }
                }
            }

            if (viewModel.preferences.isNotEmpty() || viewModel.canValidate) {
                SettingsSectionHeader(stringResource(R.string.source_settings_configuration))
            }

            viewModel.preferences.forEach { pref ->
                when (pref) {
                    is SourcePreference.EditText -> {
                        OutlinedTextField(
                            value = values[pref.key].orEmpty(),
                            onValueChange = { viewModel.update(pref, it) },
                            enabled = pref.key in values,
                            label = { Text(pref.title) },
                            supportingText = pref.summary?.let { summary -> { Text(summary) } },
                            singleLine = true,
                            visualTransformation = if (pref.isPassword) {
                                PasswordVisualTransformation()
                            } else {
                                androidx.compose.ui.text.input.VisualTransformation.None
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp)
                                .onFocusChanged { if (!it.isFocused) viewModel.saveText() },
                        )
                    }

                    is SourcePreference.Switch -> SettingsSwitchRow(
                        title = pref.title,
                        subtitle = pref.summary,
                        checked = values[pref.key].toBoolean(),
                        enabled = pref.key in values,
                        onCheckedChange = { viewModel.update(pref, it.toString()) },
                    )
                }
            }

            if (viewModel.canValidate) {
                val running = validation is SourceSettingsViewModel.ValidationState.Running
                OutlinedButton(
                    onClick = viewModel::validate,
                    enabled = !running,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    if (running) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.source_settings_checking))
                    } else {
                        Text(stringResource(R.string.source_settings_test_configuration))
                    }
                }
                (validation as? SourceSettingsViewModel.ValidationState.Done)?.let { result ->
                    Text(
                        text = result.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (result.success) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}
