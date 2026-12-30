package io.grimoire.app.ui.screen.onboarding

import android.widget.Toast
import io.grimoire.app.ui.component.launchPicker
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import io.grimoire.app.R
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.KeyboardArrowRight
import io.grimoire.ui.icon.Translate
import io.grimoire.app.util.AppLocale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OnboardingWelcomeStep(
    viewModel: OnboardingViewModel,
    modifier: Modifier = Modifier,
) {
    val restoreState by viewModel.restoreState.collectAsState()
    val signInState by viewModel.signInState.collectAsState()

    LaunchedEffect(Unit) {
        viewModel.markCloudIntroSeen()
    }

    OnboardingWelcomeContent(
        signInState = signInState,
        restoreState = restoreState,
        onSignIn = viewModel::signIn,
        onDismissSignInFailure = viewModel::dismissSignInFailure,
        onRetryRestoreSession = viewModel::retryRestoreSession,
        onForgetSavedSignIn = viewModel::forgetSavedSignIn,
        onTakeLibrary = viewModel::takeLibrary,
        onSyncNow = viewModel::syncNow,
        onSignOut = viewModel::signOut,
        onRestoreFrom = viewModel::restoreFrom,
        onEnterAfterRestore = viewModel::enterAfterRestore,
        onDismissRestoreError = viewModel::dismissRestoreMessage,
        onRetrySettings = viewModel::retrySettings,
        modifier = modifier,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OnboardingWelcomeContent(
    signInState: OnboardingSignInState,
    restoreState: OnboardingRestoreState,
    onSignIn: () -> Unit,
    onDismissSignInFailure: () -> Unit,
    onRetryRestoreSession: () -> Unit,
    onForgetSavedSignIn: () -> Unit,
    onTakeLibrary: (String) -> Unit,
    onSyncNow: () -> Unit,
    onSignOut: () -> Unit,
    onRestoreFrom: (Uri) -> Unit,
    onEnterAfterRestore: () -> Unit,
    onDismissRestoreError: () -> Unit,
    onRetrySettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var currentTag by remember { mutableStateOf(AppLocale.storedTag(context)) }
    var showLanguageSheet by remember { mutableStateOf(false) }
    var pendingRestoreUri by remember { mutableStateOf<Uri?>(null) }

    val backupPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            pendingRestoreUri = uri
        }
    }

    Column(
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 12.dp),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val iconPx = with(LocalDensity.current) { 64.dp.roundToPx() }
                val launcherBitmap = remember(context, iconPx) {
                    ContextCompat.getDrawable(context, R.mipmap.ic_launcher)
                        ?.toBitmap(width = iconPx, height = iconPx)
                        ?.asImageBitmap()
                }
                if (launcherBitmap != null) {
                    Image(
                        bitmap = launcherBitmap,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.size(64.dp),
                    )
                }
                Text(
                    text = stringResource(R.string.onboarding_welcome_title),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.onboarding_hero_tagline),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Streamlined App UI Language selector card
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .clickable { showLanguageSheet = true },
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(
                        imageVector = AppIcons.Translate,
                        contentDescription = null,
                        modifier = Modifier.padding(8.dp),
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.languages_app_language_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = appLanguageLabel(currentTag),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Icon(
                    imageVector = AppIcons.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Returning user: Grimoire Cloud sign-in and Restore from backup at equal weight
        ReturningUserCard(
            signInState = signInState,
            restoreState = restoreState,
            onSignIn = onSignIn,
            onDismissSignInFailure = onDismissSignInFailure,
            onRetryRestoreSession = onRetryRestoreSession,
            onForgetSavedSignIn = onForgetSavedSignIn,
            onTakeLibrary = onTakeLibrary,
            onSyncNow = onSyncNow,
            onSignOut = onSignOut,
            onPickBackup = {
                backupPicker.launchPicker(
                    arrayOf("application/gzip", "application/json", "application/octet-stream", "*/*"),
                ) {
                    Toast.makeText(context, R.string.file_picker_missing, Toast.LENGTH_SHORT).show()
                }
            },
            onEnterAfterRestore = onEnterAfterRestore,
            onDismissRestoreError = onDismissRestoreError,
            onRetrySettings = onRetrySettings,
        )

        Spacer(Modifier.height(4.dp))
    }

    if (showLanguageSheet) {
        AppLanguageBottomSheet(
            currentTag = currentTag,
            onDismiss = { showLanguageSheet = false },
            onSelect = { tag ->
                showLanguageSheet = false
                if (tag != currentTag) {
                    currentTag = tag
                    if (AppLocale.setTag(context, tag)) {
                        context.findActivity()?.recreate()
                    }
                }
            },
        )
    }

    pendingRestoreUri?.let { uri ->
        val fileName = remember(uri) { resolveDisplayName(context, uri) }
        AlertDialog(
            onDismissRequest = { pendingRestoreUri = null },
            title = { Text(stringResource(R.string.backup_restore_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (fileName != null) {
                        Text(
                            text = fileName,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Text(stringResource(R.string.backup_restore_message))
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingRestoreUri = null
                        onRestoreFrom(uri)
                    },
                ) { Text(stringResource(R.string.onboarding_restore_action)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingRestoreUri = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppLanguageBottomSheet(
    currentTag: String,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
        ) {
            Text(
                text = stringResource(R.string.languages_app_language_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(420.dp),
            ) {
                items(AppLocale.supported, key = { it }) { tag ->
                    val selected = tag == currentTag
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(tag) }
                            .padding(horizontal = 24.dp, vertical = 14.dp),
                    ) {
                        RadioButton(selected = selected, onClick = null)
                        Text(
                            text = appLanguageLabel(tag),
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (selected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                }
            }
        }
    }
}

/** Label for a stored app-language tag ([AppLocale.SYSTEM] = follow system). */
@Composable
private fun appLanguageLabel(tag: String): String = when (tag) {
    AppLocale.SYSTEM -> stringResource(R.string.language_option_system)
    else -> AppLocale.nativeName(tag) ?: tag
}

private fun resolveDisplayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }
}.getOrNull()

/** Walks the ContextWrapper chain to the hosting Activity so we can recreate it. */
internal fun Context.findActivity(): Activity? {
    var ctx = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}
