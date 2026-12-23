package io.grimoire.app.ui.screen.settings.tts

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.R
import io.grimoire.app.data.tts.TtsEngineType
import io.grimoire.app.ui.screen.settings.common.SettingsSectionHeader
import io.grimoire.app.util.ContentLanguages
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.ArrowBack
import io.grimoire.ui.icon.KeyboardArrowRight
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TtsSettingsScreen(
    onNavigateBack: () -> Unit,
    onNavigateToVoice: (language: String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: TtsSettingsViewModel = hiltViewModel(),
) {
    val enabled by viewModel.enabled.collectAsState()
    val engine by viewModel.engine.collectAsState()
    val speechRate by viewModel.speechRate.collectAsState()
    val pitch by viewModel.pitch.collectAsState()
    val autoAdvance by viewModel.autoAdvance.collectAsState()
    val apiKey by viewModel.apiKey.collectAsState()
    val languages by viewModel.languages.collectAsState()
    val chosenVoices by viewModel.chosenVoices.collectAsState()
    val voiceNames by viewModel.voiceNames.collectAsState()
    val usageState by viewModel.usageState.collectAsState()
    var allLanguages by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(engine) {
        if (engine == TtsEngineType.ELEVENLABS) viewModel.loadUsage()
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
                title = { Text(stringResource(R.string.settings_tts_title)) },
            )
        },
    ) { padding ->
        LazyColumn(Modifier.padding(padding)) {
            item(key = "settings") {
                ReadAloudSettings(
                    enabled = enabled,
                    engine = engine,
                    speechRate = speechRate,
                    pitch = pitch,
                    autoAdvance = autoAdvance,
                    onEnabled = viewModel::setEnabled,
                    onEngine = viewModel::setEngine,
                    onSpeechRate = viewModel::setSpeechRate,
                    onPitch = viewModel::setPitch,
                    onAutoAdvance = viewModel::setAutoAdvance,
                ) {
                    if (engine == TtsEngineType.ELEVENLABS) {
                        ApiKeyField(apiKey, viewModel::setApiKey, onEntered = viewModel::loadUsage)
                        ElevenLabsUsageLine(usageState, onRetry = viewModel::loadUsage)
                    }
                }
            }
            if (!enabled) return@LazyColumn

            item(key = "voices") { SettingsSectionHeader(stringResource(R.string.tts_voices)) }
            items(if (allLanguages) allVoiceLanguages(languages) else languages, key = { "language:$it" }) { language ->
                val voice = chosenVoices[ContentLanguages.voiceKey(language)]
                ListItem(
                    headlineContent = { Text(language) },
                    // Only a choice that was made is worth a line.
                    supportingContent = voice?.let { id ->
                        { Text(voiceNames[id] ?: stringResource(R.string.tts_custom_voice)) }
                    },
                    trailingContent = { Icon(AppIcons.KeyboardArrowRight, contentDescription = null) },
                    modifier = Modifier.clickable { onNavigateToVoice(language) },
                )
            }
            if (!allLanguages) item(key = "all") {
                TextButton(onClick = { allLanguages = true }, modifier = Modifier.padding(horizontal = 4.dp)) {
                    Text(stringResource(R.string.tts_show_all_languages))
                }
            }
        }
    }
}

/** Saves as it is typed; [onEntered] follows when the reader is done with it. */
@Composable
private fun ApiKeyField(apiKey: String, onChange: (String) -> Unit, onEntered: () -> Unit) {
    val focus = LocalFocusManager.current
    var draft by remember { mutableStateOf(apiKey) }
    var focused by remember { mutableStateOf(false) }
    // The saved key arrives a moment late, and must not replace what is being typed.
    LaunchedEffect(apiKey, focused) { if (!focused && apiKey != draft.trim()) draft = apiKey }
    OutlinedTextField(
        value = draft,
        onValueChange = { draft = it; onChange(it) },
        label = { Text(stringResource(R.string.tts_api_key)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Password,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 12.dp)
            .onFocusChanged {
                if (focused && !it.isFocused) onEntered()
                focused = it.isFocused
            },
    )
}

/** One line under the key: what is used of the plan. Its room stays while it loads. */
@Composable
private fun ElevenLabsUsageLine(state: UsageState, onRetry: () -> Unit) {
    if (state is UsageState.Hidden) return
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(min = 48.dp),
    ) {
        val failed = state as? UsageState.Error
        Text(
            text = when (state) {
                is UsageState.Hidden -> ""
                is UsageState.Loading -> stringResource(R.string.tts_loading)
                is UsageState.Error -> stringResource(state.failure.message)
                is UsageState.Loaded -> {
                    val usage = state.usage
                    val reset = usage.nextResetUnixMs?.let { DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it)) }
                    if (reset == null) stringResource(R.string.tts_usage_summary, usage.characterCount, usage.characterLimit)
                    else stringResource(R.string.tts_usage_summary_reset, usage.characterCount, usage.characterLimit, reset)
                }
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (failed != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (failed != null) TextButton(onClick = onRetry) { Text(stringResource(R.string.action_try_again)) }
    }
}
