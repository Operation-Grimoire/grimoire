package io.grimoire.app.ui.screen.settings

import io.grimoire.ui.component.sheet.StepperRow
import androidx.compose.material3.ListItem
import androidx.compose.foundation.clickable
import android.text.format.DateUtils
import androidx.annotation.PluralsRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.grimoire.app.data.schedule.SCHEDULE_MAX_COUNT
import io.grimoire.app.data.schedule.SCHEDULE_MIN_COUNT
import io.grimoire.app.data.schedule.ScheduleUnit
import java.text.DateFormat
import java.util.Calendar
import io.grimoire.app.R

/**
 * Count stepper + Hours/Days/Weeks unit selector. Shared by the library refresh
 * and backup schedule screens so both pick an interval the same way.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun IntervalSelector(
    count: Int,
    unit: ScheduleUnit,
    onCountChange: (Int) -> Unit,
    onUnitChange: (ScheduleUnit) -> Unit,
) {
    Column(Modifier.padding(vertical = 8.dp)) {
        StepperRow(
            label = stringResource(R.string.schedule_every),
            value = count.toString(),
            onDecrement = { onCountChange(count - 1) },
            onIncrement = { onCountChange(count + 1) },
            decrementEnabled = count > SCHEDULE_MIN_COUNT,
            incrementEnabled = count < SCHEDULE_MAX_COUNT,
            modifier = Modifier.padding(start = 16.dp, end = 4.dp),
        )
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            ScheduleUnit.entries.forEachIndexed { index, entry ->
                SegmentedButton(
                    selected = unit == entry,
                    onClick = { onUnitChange(entry) },
                    shape = SegmentedButtonDefaults.itemShape(index, ScheduleUnit.entries.size),
                ) {
                    Text(entry.label())
                }
            }
        }
    }
}

/** "3 hours" / "1 hour". */
@Composable
internal fun intervalSummary(count: Int, unit: ScheduleUnit): String = pluralStringResource(unit.plural, count, count)

@get:PluralsRes
internal val ScheduleUnit.plural: Int
    get() = when (this) {
        ScheduleUnit.HOURS -> R.plurals.schedule_hours
        ScheduleUnit.DAYS -> R.plurals.schedule_days
        ScheduleUnit.WEEKS -> R.plurals.schedule_weeks
    }

/** Segmented-button label: the unit in its plural form. */
@Composable
private fun ScheduleUnit.label(): String = stringResource(
    when (this) {
        ScheduleUnit.HOURS -> R.string.schedule_unit_hour
        ScheduleUnit.DAYS -> R.string.schedule_unit_day
        ScheduleUnit.WEEKS -> R.string.schedule_unit_week
    },
)

/** The time a schedule runs at. Tapping it opens [TimeOfDayPickerDialog]. */
@Composable
internal fun TimeOfDayRow(minutes: Int, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(stringResource(R.string.schedule_time_of_day)) },
        trailingContent = { Text(formatTimeOfDay(minutes), style = MaterialTheme.typography.bodyLarge) },
        modifier = Modifier.clickable(onClick = onClick),
    )
}

/** When a scheduled job last ran, with the reason only when it failed. */
@Composable
internal fun LastRunRow(title: String, at: Long, failure: String?) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = failure?.let { { Text(it, color = MaterialTheme.colorScheme.error) } },
        trailingContent = {
            Text(
                DateUtils.getRelativeTimeSpanString(at, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString(),
                style = MaterialTheme.typography.bodyMedium,
            )
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TimeOfDayPickerDialog(
    initialHour: Int,
    initialMinute: Int,
    onConfirm: (Int, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val state = rememberTimePickerState(
        initialHour = initialHour,
        initialMinute = initialMinute,
        is24Hour = android.text.format.DateFormat.is24HourFormat(context),
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.schedule_time_of_day)) },
        text = { TimePicker(state = state) },
        confirmButton = {
            TextButton(onClick = { onConfirm(state.hour, state.minute) }) { Text(stringResource(R.string.action_set)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

internal fun formatTimeOfDay(minutesSinceMidnight: Int): String {
    val safe = minutesSinceMidnight.coerceIn(0, 24 * 60 - 1)
    val cal = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, safe / 60)
        set(Calendar.MINUTE, safe % 60)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    return DateFormat.getTimeInstance(DateFormat.SHORT).format(cal.time)
}
