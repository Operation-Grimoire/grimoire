package io.grimoire.app.ui.screen.settings.tts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.data.tts.TtsEngineType
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.settingAnchor
import io.grimoire.app.ui.settings.titleText
import io.grimoire.ui.component.sheet.SheetSectionLabel
import io.grimoire.ui.component.sheet.SheetSwitchRow
import io.grimoire.ui.component.sheet.SingleChoiceSegmented
import kotlin.math.roundToInt

/** Speeds the engine can speak at, in percent. */
internal val TtsEngineType.speeds: IntRange
    get() = when (this) {
        TtsEngineType.DEVICE -> 50..300
        TtsEngineType.ELEVENLABS -> 70..120
    }

private val PITCHES = 50..200

/**
 * The read-aloud settings, the same in the reader's sheet and on the settings page. Only what
 * has an effect is shown: nothing below the switch while it is off, no pitch for ElevenLabs.
 * [engineDetails] follows the choice of engine.
 */
@Composable
internal fun ReadAloudSettings(
    enabled: Boolean,
    engine: TtsEngineType,
    speechRate: Int,
    pitch: Int,
    autoAdvance: Boolean,
    onEnabled: (Boolean) -> Unit,
    onEngine: (TtsEngineType) -> Unit,
    onSpeechRate: (Int) -> Unit,
    onPitch: (Int) -> Unit,
    onAutoAdvance: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    engineDetails: @Composable () -> Unit = {},
) {
    Column(modifier) {
        SheetSwitchRow(SettingEntry.ReadAloudSwitch.titleText, enabled, onEnabled, Modifier.settingAnchor(SettingEntry.ReadAloudSwitch))
        if (!enabled) return@Column

        Column(Modifier.settingAnchor(SettingEntry.SpeechEngine)) {
            SheetSectionLabel(SettingEntry.SpeechEngine.titleText)
            SingleChoiceSegmented(
                options = TtsEngineType.entries,
                selected = engine,
                onSelect = onEngine,
                showSelectedIcon = false,
                label = { value ->
                    stringResource(
                        when (value) {
                            TtsEngineType.DEVICE -> R.string.tts_on_device
                            TtsEngineType.ELEVENLABS -> R.string.tts_elevenlabs
                        },
                    )
                },
            )
        }
        engineDetails()

        PercentSlider(SettingEntry.SpeechSpeed, speechRate, engine.speeds, onSpeechRate)
        if (engine == TtsEngineType.DEVICE) PercentSlider(SettingEntry.SpeechPitch, pitch, PITCHES, onPitch)

        SheetSwitchRow(SettingEntry.AutoAdvance.titleText, autoAdvance, onAutoAdvance, Modifier.settingAnchor(SettingEntry.AutoAdvance))
    }
}

/** A multiplier in steps of 0.1, stored as [percent]. The choice is saved when the thumb is let go. */
@Composable
private fun PercentSlider(entry: SettingEntry, percent: Int, range: IntRange, onChange: (Int) -> Unit) {
    val label = entry.titleText
    val saved = percent.coerceIn(range) / 10f
    var position by remember(saved, range) { mutableFloatStateOf(saved) }
    val value = "%.1f×".format(position.roundToInt() / 10f)
    Column(Modifier.settingAnchor(entry).padding(start = 16.dp, end = 16.dp, top = 12.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(value, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Slider(
            value = position,
            onValueChange = { position = it },
            onValueChangeFinished = { onChange(position.roundToInt() * 10) },
            valueRange = range.first / 10f..range.last / 10f,
            steps = (range.last - range.first) / 10 - 1,
            // Up to 24 steps, whose marks would only be noise.
            colors = SliderDefaults.colors(activeTickColor = Color.Transparent, inactiveTickColor = Color.Transparent),
            modifier = Modifier.semantics {
                contentDescription = label
                stateDescription = value
            },
        )
    }
}
