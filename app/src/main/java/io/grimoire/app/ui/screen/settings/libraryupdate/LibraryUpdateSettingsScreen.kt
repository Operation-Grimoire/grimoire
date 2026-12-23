package io.grimoire.app.ui.screen.settings.libraryupdate

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import io.grimoire.ui.component.sheet.StepperRow
import io.grimoire.app.ui.screen.settings.TimeOfDayRow
import io.grimoire.app.ui.screen.settings.LastRunRow
import io.grimoire.app.ui.screen.settings.common.SettingsSwitchRow
import io.grimoire.app.ui.screen.settings.common.SettingsSectionHeader
import io.grimoire.ui.icon.*
import io.grimoire.ui.component.PlainTooltipIconButton
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.ui.screen.settings.IntervalSelector
import io.grimoire.app.ui.screen.settings.TimeOfDayPickerDialog
import io.grimoire.app.ui.screen.settings.intervalSummary
import kotlinx.coroutines.launch
import io.grimoire.app.R
import io.grimoire.app.ui.screen.tasks.localizedTaskSummary

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryUpdateSettingsScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: LibraryUpdateSettingsViewModel = hiltViewModel(),
) {
    val enabled by viewModel.enabled.collectAsState()
    val intervalCount by viewModel.intervalCount.collectAsState()
    val intervalUnit by viewModel.intervalUnit.collectAsState()
    val onlyOnWifi by viewModel.onlyOnWifi.collectAsState()
    val requiresCharging by viewModel.requiresCharging.collectAsState()
    val concurrency by viewModel.concurrency.collectAsState()
    val includeEpubsInSync by viewModel.includeEpubsInSync.collectAsState()
    val preferredMinutes by viewModel.preferredTimeOfDayMinutes.collectAsState()
    val lastRunAt by viewModel.lastRunAt.collectAsState()
    val lastRunSuccess by viewModel.lastRunSuccess.collectAsState()
    val lastRunMessage by viewModel.lastRunMessage.collectAsState()

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val updateMessage = stringResource(R.string.tasks_updating_library)
    var showTimePicker by remember { mutableStateOf(false) }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                        Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                title = { Text(stringResource(R.string.settings_library_updates_title)) },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        LazyColumn(Modifier.padding(padding)) {
            item {
                SettingsSwitchRow(
                    title = stringResource(R.string.library_update_automatic),
                    subtitle = if (enabled) {
                        stringResource(R.string.schedule_runs_every, intervalSummary(intervalCount, intervalUnit))
                    } else {
                        null
                    },
                    checked = enabled,
                    onCheckedChange = { viewModel.setEnabled(it) },
                )
            }

            if (enabled) {
                item {
                    IntervalSelector(
                        count = intervalCount,
                        unit = intervalUnit,
                        onCountChange = viewModel::setIntervalCount,
                        onUnitChange = viewModel::setIntervalUnit,
                    )
                }
                item {
                    TimeOfDayRow(minutes = preferredMinutes, onClick = { showTimePicker = true })
                }
                item {
                    SettingsSwitchRow(
                        title = stringResource(R.string.library_update_wifi_only),
                        checked = onlyOnWifi,
                        onCheckedChange = { viewModel.setOnlyOnWifi(it) },
                    )
                }
                item {
                    SettingsSwitchRow(
                        title = stringResource(R.string.library_update_charging_only),
                        checked = requiresCharging,
                        onCheckedChange = { viewModel.setRequiresCharging(it) },
                    )
                }
            }

            item { SettingsSectionHeader(stringResource(R.string.library_update_sync_scope)) }

            item {
                SettingsSwitchRow(
                    title = stringResource(R.string.library_update_include_epubs),
                    subtitle = stringResource(R.string.library_update_include_epubs_summary),
                    checked = includeEpubsInSync,
                    onCheckedChange = { viewModel.setIncludeEpubsInSync(it) },
                )
            }

            item {
                StepperRow(
                    label = stringResource(R.string.library_update_concurrency),
                    value = concurrency.toString(),
                    hint = stringResource(R.string.library_update_concurrency_summary),
                    onDecrement = { viewModel.setConcurrency(concurrency - 1) },
                    onIncrement = { viewModel.setConcurrency(concurrency + 1) },
                    decrementEnabled = concurrency > 1,
                    incrementEnabled = concurrency < 8,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }

            item {
                OutlinedButton(
                    onClick = {
                        viewModel.updateLibraryNow()
                        scope.launch { snackbarHostState.showSnackbar(updateMessage) }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) { Text(stringResource(R.string.library_update_now)) }
            }

            if (lastRunAt != 0L) {
                item {
                    LastRunRow(
                        title = stringResource(R.string.library_update_last),
                        at = lastRunAt,
                        failure = if (lastRunSuccess) null else localizedTaskSummary(lastRunMessage, success = false),
                    )
                }
            }

            item { Column(Modifier.padding(PaddingValues(bottom = 24.dp))) {} }
        }
    }

    if (showTimePicker) {
        TimeOfDayPickerDialog(
            initialHour = preferredMinutes / 60,
            initialMinute = preferredMinutes % 60,
            onConfirm = { hour, minute ->
                viewModel.setPreferredTimeOfDay(hour, minute)
                showTimePicker = false
            },
            onDismiss = { showTimePicker = false },
        )
    }
}
