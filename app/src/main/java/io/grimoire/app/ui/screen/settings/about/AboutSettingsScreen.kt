package io.grimoire.app.ui.screen.settings.about

import io.grimoire.app.ui.screen.settings.common.SettingsPageScaffold
import io.grimoire.app.ui.screen.settings.common.SettingsSectionHeader
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.SettingsNavRow
import io.grimoire.app.ui.settings.SettingsSwitchRow
import io.grimoire.app.ui.settings.settingAnchor
import io.grimoire.app.ui.settings.titleText
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import io.grimoire.ui.icon.*
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import coil.compose.AsyncImage
import io.grimoire.app.BuildConfig
import io.grimoire.app.R
import io.grimoire.app.data.preferences.UpdateChannel
import io.grimoire.app.data.update.releaseChangelogUrl
import io.grimoire.app.ui.update.AppUpdateViewModel
import io.grimoire.app.ui.update.CheckState
import io.grimoire.app.ui.update.openGitHubReleasePage

@Composable
fun AboutSettingsScreen(
    onNavigateBack: () -> Unit,
    onNavigateToTours: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: AboutSettingsViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val activity = remember(context) {
        context.findActivity() as? ComponentActivity
            ?: error("AboutSettingsScreen must be hosted in a ComponentActivity")
    }
    val updateViewModel: AppUpdateViewModel = hiltViewModel(viewModelStoreOwner = activity)

    val version = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }
    val versionCode = remember {
        runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionCode
        }.getOrDefault(0)
    }
    val gitSha = remember { BuildConfig.GIT_SHA.take(7).ifBlank { "–" } }
    // For bug reports, so it is not translated.
    val versionDetails = "Grimoire ${version ?: "–"} (build $versionCode)\n" +
        "Commit $gitSha\nExtensions API ${BuildConfig.EXTENSIONS_API_VERSION}"
    val buildCopiedMessage = stringResource(R.string.about_build_copied)
    val clipboard = LocalClipboardManager.current
    val uriHandler = LocalUriHandler.current
    val checkState by updateViewModel.checkState.collectAsState()
    val channel by viewModel.channel.collectAsState()
    val autoPopupEnabled by viewModel.autoPopupEnabled.collectAsState()

    SettingsPageScaffold(stringResource(R.string.about_title), onNavigateBack, modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AsyncImage(
                model = R.mipmap.ic_launcher,
                contentDescription = null,
                modifier = Modifier
                    .size(72.dp)
                    .clip(RoundedCornerShape(16.dp)),
            )
            Spacer(Modifier.size(12.dp))
            Text("Grimoire", style = MaterialTheme.typography.headlineSmall)
        }
        ListItem(
            headlineContent = { Text(stringResource(R.string.about_version)) },
            supportingContent = { Text(version ?: "–") },
        )
        UpdateCheckRow(checkState, onClick = updateViewModel::checkForUpdates)
        ListItem(
            headlineContent = { Text(SettingEntry.Changelog.titleText) },
            trailingContent = {
                Icon(
                    AppIcons.OpenInNew,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            modifier = Modifier.settingAnchor(SettingEntry.Changelog).clickable {
                openGitHubReleasePage(context, uriHandler, releaseChangelogUrl(version))
            },
        )

        Column(Modifier.settingAnchor(SettingEntry.UpdateChannel).selectableGroup()) {
            SettingsSectionHeader(SettingEntry.UpdateChannel.titleText)
            UpdateChannel.entries.forEach { entry ->
                val selected = channel == entry
                ListItem(
                    leadingContent = { RadioButton(selected = selected, onClick = null) },
                    headlineContent = { Text(entry.localizedDisplayName()) },
                    supportingContent = { Text(entry.localizedDescription()) },
                    modifier = Modifier.selectable(selected = selected, role = Role.RadioButton) {
                        viewModel.setChannel(entry)
                        updateViewModel.resetCheckState()
                    },
                )
            }
        }
        SettingsSwitchRow(SettingEntry.UpdatePopups, autoPopupEnabled, { viewModel.setAutoPopupEnabled(it) })

        ListItem(
            headlineContent = { Text(SettingEntry.BuildDetails.titleText) },
            trailingContent = { Icon(AppIcons.ContentCopy, contentDescription = null) },
            modifier = Modifier.settingAnchor(SettingEntry.BuildDetails).clickable {
                clipboard.setText(AnnotatedString(versionDetails))
                Toast.makeText(context, buildCopiedMessage, Toast.LENGTH_SHORT).show()
            },
        )
        SettingsNavRow(SettingEntry.Tours, onNavigateToTours)
    }
}

/** Asks for a new version, and says below its name how that went. */
@Composable
private fun UpdateCheckRow(state: CheckState, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(SettingEntry.UpdateCheck.titleText) },
        supportingContent = when (state) {
            CheckState.Idle -> null
            CheckState.Checking -> R.string.about_checking
            CheckState.UpToDate -> R.string.about_latest_version
            CheckState.Error -> R.string.about_check_failed
        }?.let { status ->
            {
                Text(
                    stringResource(status),
                    color = if (state is CheckState.Error) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        trailingContent = {
            when (state) {
                CheckState.Checking -> CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                )
                CheckState.UpToDate -> Icon(
                    AppIcons.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                CheckState.Error, CheckState.Idle -> Icon(
                    AppIcons.Refresh,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        modifier = Modifier.settingAnchor(SettingEntry.UpdateCheck).clickable(enabled = state !is CheckState.Checking, onClick = onClick),
    )
}

private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

@Composable
private fun UpdateChannel.localizedDisplayName(): String = stringResource(
    when (this) {
        UpdateChannel.STABLE -> R.string.about_channel_stable
        UpdateChannel.BETA -> R.string.about_channel_beta
    },
)

@Composable
private fun UpdateChannel.localizedDescription(): String = stringResource(
    when (this) {
        UpdateChannel.STABLE -> R.string.about_channel_stable_summary
        UpdateChannel.BETA -> R.string.about_channel_beta_summary
    },
)
