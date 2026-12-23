package io.grimoire.app.ui.screen.reader

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.data.tts.TtsEngineType
import io.grimoire.app.ui.screen.settings.tts.ReadAloudSettings
import io.grimoire.ui.component.sheet.sheetListItemColors
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.KeyboardArrowRight

/** The read-aloud tab of the reader's sheet: the shared settings, and the way to the voices. */
@Composable
internal fun ReaderTtsSettings(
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
    onOpenVoices: () -> Unit,
) {
    Column(
        modifier = Modifier
            .verticalScroll(rememberScrollState())
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(top = 4.dp, bottom = 16.dp),
    ) {
        ReadAloudSettings(
            enabled = enabled,
            engine = engine,
            speechRate = speechRate,
            pitch = pitch,
            autoAdvance = autoAdvance,
            onEnabled = onEnabled,
            onEngine = onEngine,
            onSpeechRate = onSpeechRate,
            onPitch = onPitch,
            onAutoAdvance = onAutoAdvance,
        )
        if (enabled) ListItem(
            headlineContent = { Text(stringResource(R.string.tts_voices)) },
            trailingContent = { Icon(AppIcons.KeyboardArrowRight, contentDescription = null) },
            colors = sheetListItemColors(),
            modifier = Modifier.clickable(onClick = onOpenVoices),
        )
    }
}
