package io.grimoire.app.ui.screen.settings.tts

import io.grimoire.ui.icon.*
import android.content.Intent
import io.grimoire.ui.component.PlainTooltipIconButton
import android.speech.tts.TextToSpeech
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.data.tts.TtsEngineType
import io.grimoire.app.data.tts.TtsFailure
import io.grimoire.app.data.tts.TtsPreviewManager
import io.grimoire.app.data.tts.TtsRemedy
import io.grimoire.app.data.tts.TtsVoice
import io.grimoire.app.R
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TtsVoicePickerScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: TtsSettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.voiceState.collectAsState()
    val selectedId by viewModel.selectedVoiceId.collectAsState()
    val engine by viewModel.engine.collectAsState()
    val preview by viewModel.previewState.collectAsState()
    val context = LocalContext.current
    val installFailed = stringResource(R.string.tts_install_voices_failed)

    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    preview.error?.let { failure ->
        val message = stringResource(if (failure == TtsFailure.FAILED) R.string.tts_preview_failed else failure.message)
        // The key and the plan are on the page before this one.
        val action = when (failure.remedy) {
            TtsRemedy.OPEN_SETTINGS -> stringResource(R.string.tts_open_settings).takeIf { failure != TtsFailure.VOICE_UNAVAILABLE }
            TtsRemedy.TRY_AGAIN -> stringResource(R.string.action_retry)
            TtsRemedy.NONE -> null
        }
        LaunchedEffect(preview) {
            val result = snackbar.showSnackbar(message, action, withDismissAction = true, duration = SnackbarDuration.Long)
            viewModel.clearPreviewError()
            if (result == SnackbarResult.ActionPerformed) {
                if (failure.remedy == TtsRemedy.TRY_AGAIN) viewModel.retryPreview() else onNavigateBack()
            }
        }
    }

    // Stop any audition when the picker leaves the composition.
    DisposableEffect(Unit) {
        onDispose { viewModel.stopPreview() }
    }

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBarWithTitle(
                title = viewModel.language ?: stringResource(R.string.tts_voice_title),
                onNavigateBack = onNavigateBack,
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (val s = state) {
                is VoiceListState.Loading -> CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center),
                )

                is VoiceListState.NeedsApiKey -> CenteredMessage(
                    text = stringResource(R.string.tts_voice_needs_key),
                    action = stringResource(R.string.tts_add_api_key),
                    onAction = onNavigateBack,
                )

                is VoiceListState.Error -> CenteredMessage(
                    text = stringResource(if (s.failure == TtsFailure.FAILED) R.string.tts_load_voices_failed else s.failure.message),
                    action = stringResource(R.string.action_retry),
                    onAction = viewModel::loadVoices,
                    error = true,
                )

                is VoiceListState.Loaded -> LazyColumn(Modifier.fillMaxSize()) {
                    item {
                        VoiceRow(
                            title = stringResource(R.string.tts_default_voice),
                            subtitle = null,
                            selected = selectedId == null,
                            previewState = previewStateFor(preview, viewModel.previewKey(null)),
                            onClick = { viewModel.selectVoice(null) },
                            onPreview = { viewModel.previewVoice(null) },
                        )
                        HorizontalDivider()
                    }
                    items(s.voices, key = { it.id }) { voice ->
                        VoiceRow(
                            title = voice.displayName,
                            subtitle = voiceDetail(voice),
                            selected = selectedId == voice.id,
                            previewState = previewStateFor(preview, viewModel.previewKey(voice.id)),
                            onClick = { viewModel.selectVoice(voice.id) },
                            onPreview = { viewModel.previewVoice(voice.id) },
                        )
                    }
                    if (engine == TtsEngineType.DEVICE) {
                        item {
                            HorizontalDivider()
                            ListItem(
                                headlineContent = { Text(stringResource(R.string.tts_install_voices)) },
                                trailingContent = { Icon(AppIcons.OpenInNew, contentDescription = null) },
                                modifier = Modifier.clickable {
                                    runCatching {
                                        context.startActivity(
                                            Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                        )
                                    }.onFailure { scope.launch { snackbar.showSnackbar(installFailed) } }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TopAppBarWithTitle(title: String, onNavigateBack: () -> Unit) {
    androidx.compose.material3.TopAppBar(
        navigationIcon = {
            PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
            }
        },
        title = { Text(title) },
    )
}

/** Lifecycle of the per-row preview button. */
private enum class PreviewButtonState { IDLE, LOADING, PLAYING }

/** Maps the shared [TtsPreviewManager.State] onto a single row identified by [key]. */
private fun previewStateFor(state: TtsPreviewManager.State, key: String): PreviewButtonState =
    if (state.key != key) {
        PreviewButtonState.IDLE
    } else when (state.phase) {
        TtsPreviewManager.Phase.LOADING -> PreviewButtonState.LOADING
        TtsPreviewManager.Phase.PLAYING -> PreviewButtonState.PLAYING
    }

@Composable
private fun VoiceRow(
    title: String,
    subtitle: String?,
    selected: Boolean,
    previewState: PreviewButtonState,
    onClick: () -> Unit,
    onPreview: () -> Unit,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = if (subtitle != null) {
            { Text(subtitle) }
        } else {
            null
        },
        leadingContent = { RadioButton(selected = selected, onClick = null) },
        trailingContent = { PreviewButton(previewState, onPreview) },
        modifier = Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
    )
}

@Composable
private fun PreviewButton(state: PreviewButtonState, onClick: () -> Unit) {
    val idle = state == PreviewButtonState.IDLE
    val description = stringResource(if (idle) R.string.tts_preview_voice else R.string.tts_stop_preview)
    TextButton(
        onClick = onClick,
        contentPadding = ButtonDefaults.TextButtonWithIconContentPadding,
        // Wide enough for either word, so the row stays still when it changes.
        modifier = Modifier.widthIn(min = 104.dp).semantics { contentDescription = description },
    ) {
        if (state == PreviewButtonState.LOADING) {
            CircularProgressIndicator(Modifier.size(ButtonDefaults.IconSize), strokeWidth = 2.dp)
        } else {
            Icon(
                if (idle) AppIcons.PlayArrow else AppIcons.Stop,
                contentDescription = null,
                modifier = Modifier.size(ButtonDefaults.IconSize),
            )
        }
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(
            stringResource(if (idle) R.string.action_play else R.string.action_stop),
            maxLines = 1,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

@Composable
private fun BoxScope.CenteredMessage(text: String, action: String, onAction: () -> Unit, error: Boolean = false) {
    Column(
        modifier = Modifier.align(Alignment.Center).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        TextButton(onClick = onAction) { Text(action) }
    }
}

/** What stands in the way of using a voice, if anything does. */
@Composable
private fun voiceDetail(voice: TtsVoice): String? = when {
    voice.needsPaidPlan -> stringResource(R.string.tts_voice_paid)
    voice.engine != TtsEngineType.DEVICE -> null
    voice.notInstalled -> stringResource(R.string.tts_voice_not_installed)
    voice.needsNetwork -> stringResource(R.string.tts_voice_online)
    else -> null
}
