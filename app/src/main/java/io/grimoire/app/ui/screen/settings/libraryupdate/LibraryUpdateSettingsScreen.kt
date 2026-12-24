package io.grimoire.app.ui.screen.settings.libraryupdate

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import io.grimoire.ui.component.sheet.StepperRow
import io.grimoire.app.ui.screen.settings.TimeOfDayRow
import io.grimoire.app.ui.screen.settings.LastRunRow
import io.grimoire.app.ui.screen.settings.common.SettingsPageScaffold
import io.grimoire.app.ui.screen.settings.common.SettingsSectionHeader
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.SettingsSwitchRow
import io.grimoire.app.ui.settings.settingAnchor
import io.grimoire.app.ui.settings.titleText
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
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
    val updateMessage = stringResource(R.string.library_update_running)
    var showTimePicker by remember { mutableStateOf(false) }

    SettingsPageScaffold(
        title = stringResource(R.string.settings_library_updates_title),
        onNavigateBack = onNavigateBack,
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) {
        SettingsSwitchRow(
            SettingEntry.AutomaticUpdates,
            subtitle = if (enabled) {
                stringResource(R.string.schedule_runs_every, intervalSummary(intervalCount, intervalUnit))
            } else {
                null
            },
            checked = enabled,
            onCheckedChange = { viewModel.setEnabled(it) },
        )

        if (enabled) {
            IntervalSelector(
                count = intervalCount,
                unit = intervalUnit,
                onCountChange = viewModel::setIntervalCount,
                onUnitChange = viewModel::setIntervalUnit,
            )
            TimeOfDayRow(minutes = preferredMinutes, onClick = { showTimePicker = true })
            SettingsSwitchRow(SettingEntry.UpdateOnWifi, onlyOnWifi, { viewModel.setOnlyOnWifi(it) })
            SettingsSwitchRow(SettingEntry.UpdateWhileCharging, requiresCharging, { viewModel.setRequiresCharging(it) })
        }

        SettingsSectionHeader(stringResource(R.string.library_update_sync_scope))
        SettingsSwitchRow(
            SettingEntry.UpdateEpubs,
            subtitle = stringResource(R.string.library_update_include_epubs_summary),
            checked = includeEpubsInSync,
            onCheckedChange = { viewModel.setIncludeEpubsInSync(it) },
        )
        StepperRow(
            label = SettingEntry.UpdateConcurrency.titleText,
            value = concurrency.toString(),
            hint = stringResource(R.string.library_update_concurrency_summary),
            onDecrement = { viewModel.setConcurrency(concurrency - 1) },
            onIncrement = { viewModel.setConcurrency(concurrency + 1) },
            decrementEnabled = concurrency > 1,
            incrementEnabled = concurrency < 8,
            modifier = Modifier.settingAnchor(SettingEntry.UpdateConcurrency).padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        )
        OutlinedButton(
            onClick = {
                viewModel.updateLibraryNow()
                scope.launch { snackbarHostState.showSnackbar(updateMessage) }
            },
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .settingAnchor(SettingEntry.UpdateNow)
                .fillMaxWidth(),
        ) { Text(SettingEntry.UpdateNow.titleText) }

        if (lastRunAt != 0L) {
            LastRunRow(
                title = stringResource(R.string.library_update_last),
                at = lastRunAt,
                failure = if (lastRunSuccess) null else localizedLibraryUpdateSummary(lastRunMessage, success = false),
            )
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
