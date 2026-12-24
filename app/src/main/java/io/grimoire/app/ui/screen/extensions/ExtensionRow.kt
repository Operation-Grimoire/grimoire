package io.grimoire.app.ui.screen.extensions

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.grimoire.api.source.feature.ConfigurableSource
import io.grimoire.api.source.feature.MultiHostSource
import io.grimoire.api.source.feature.MultiLanguageSource
import io.grimoire.api.source.feature.WebViewLoginSource
import io.grimoire.app.R
import io.grimoire.app.extension.ExtensionLoadFailure
import io.grimoire.app.extension.InstallState
import io.grimoire.app.extension.repo.ExtensionItem
import io.grimoire.app.ui.component.SourceListItem
import io.grimoire.app.util.ContentLanguages
import io.grimoire.app.util.languageLabel
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.component.sheet.SheetTitle
import io.grimoire.ui.component.sheet.sheetListItemColors
import io.grimoire.ui.icon.*

/**
 * One extension: tapping it always opens its details, and the single trailing
 * control is the one thing to do next (install, update, retry).
 */
@Composable
internal fun ExtensionRow(
    item: ExtensionItem,
    state: InstallState?,
    onOpen: () -> Unit,
    onInstallOrUpdate: () -> Unit,
    onInstallAsAndroidApp: () -> Unit,
    onDismissError: () -> Unit,
) {
    SourceListItem(
        name = item.name,
        lang = item.lang,
        packageName = item.packageName,
        iconUrl = item.iconUrl,
        installedVersionCode = item.installedVersionCode,
        adult = item.isAdult,
        onClick = onOpen,
        supporting = {
            Column {
                LanguageAndVersion(item)
                val problem = (state as? InstallState.Error)?.message ?: item.problem()
                if (problem != null) {
                    Text(problem, color = MaterialTheme.colorScheme.error)
                }
                if (state is InstallState.Error && state.canFallbackToSystem && item !is ExtensionItem.InstalledOnly) {
                    TextButton(onClick = onInstallAsAndroidApp) {
                        Text(stringResource(R.string.extensions_install_with_system_fallback))
                    }
                }
            }
        },
        trailing = when {
            state is InstallState.Error && item is ExtensionItem.InstalledOnly -> {
                {
                    // In no repository, so there is nothing to try again.
                    val label = stringResource(R.string.action_close)
                    PlainTooltipIconButton(onClick = onDismissError, tooltip = label) {
                        Icon(AppIcons.Close, contentDescription = label)
                    }
                }
            }
            state is InstallState.Error -> {
                { OutlinedButton(onClick = onInstallOrUpdate) { Text(stringResource(R.string.action_retry)) } }
            }
            state != null -> {
                { InstallProgress(state) }
            }
            item.hasUpdate -> {
                { OutlinedButton(onClick = onInstallOrUpdate) { Text(stringResource(R.string.extensions_update)) } }
            }
            item is ExtensionItem.Available -> {
                { OutlinedButton(onClick = onInstallOrUpdate) { Text(stringResource(R.string.action_install)) } }
            }
            else -> null
        },
    )
}

/**
 * One line of one height in every script. A language's own name can be in a taller script than the
 * version next to it, and a list row takes two texts on different baselines for two lines.
 */
@Composable
private fun LanguageAndVersion(item: ExtensionItem) {
    val lineHeight = with(LocalDensity.current) { LINE_HEIGHT.toDp() }
    Row(Modifier.height(lineHeight), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            languageLabel(item.lang),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false).alignByBaseline(),
        )
        Text(
            if (item is ExtensionItem.Installed && item.hasUpdate) {
                stringResource(R.string.extensions_update_available, item.versionName, item.remoteVersionName)
            } else {
                item.versionName
            },
            maxLines = 1,
            modifier = Modifier.alignByBaseline(),
        )
    }
}

/** The line height of a list row's second line. */
private val LINE_HEIGHT = 20.sp

@Composable
private fun InstallProgress(state: InstallState) {
    val modifier = Modifier.padding(12.dp).size(24.dp)
    if (state is InstallState.Downloading && state.totalBytes > 0) {
        CircularProgressIndicator(
            progress = { (state.bytesRead.toFloat() / state.totalBytes).coerceIn(0f, 1f) },
            modifier = modifier,
            strokeWidth = 2.dp,
        )
    } else {
        CircularProgressIndicator(modifier = modifier, strokeWidth = 2.dp)
    }
}

/** What keeps an installed extension from working, or null when it works. */
@Composable
private fun ExtensionItem.problem(): String? {
    val failure = loadFailure ?: privateCopyFailure
    return when {
        failure == ExtensionLoadFailure.CONFLICT -> stringResource(R.string.extensions_remove_conflict_description)
        failure == ExtensionLoadFailure.UNTRUSTED -> stringResource(R.string.extension_problem_tampered)
        failure == ExtensionLoadFailure.INVALID_FILE -> stringResource(R.string.extension_problem_not_loaded)
        isCompatible -> null
        requiredApiVersion != null -> stringResource(R.string.extension_problem_update_app)
        else -> stringResource(R.string.extension_problem_not_loaded)
    }
}

/** Details of one extension, with everything that can be done to it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExtensionDetailSheet(
    item: ExtensionItem,
    busy: Boolean,
    onInstall: () -> Unit,
    onSettings: () -> Unit,
    onUninstall: () -> Unit,
    onDismiss: () -> Unit,
) {
    // availableLanguages() is suspend (a source may scrape its language menu).
    val languages by produceState<List<String>?>(null, item) { value = item.multiLanguageOptions() }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
        ) {
            SheetTitle(item.name)
            Column(
                Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                LanguageAndVersion(item)
                languages?.takeIf { it.isNotEmpty() }?.let {
                    Text(
                        it.joinToString(", "),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                item.problem()?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
            }
            if (item is ExtensionItem.Available) {
                Button(
                    onClick = onInstall,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                ) { Text(stringResource(R.string.action_install)) }
            } else {
                if (item.hasSettings()) {
                    SheetAction(AppIcons.Settings, stringResource(R.string.action_settings), onSettings)
                }
                SheetAction(AppIcons.Delete, stringResource(R.string.browse_uninstall), onUninstall)
            }
        }
    }
}

@Composable
private fun SheetAction(icon: ImageVector, label: String, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(label) },
        leadingContent = { Icon(icon, contentDescription = null) },
        colors = sheetListItemColors(),
        modifier = Modifier.clickable(onClick = onClick),
    )
}

private suspend fun ExtensionItem.multiLanguageOptions(): List<String>? =
    (loadedSource() as? MultiLanguageSource)?.availableLanguages()?.let { ContentLanguages.displayNames(it) }

/**
 * Whether opening source settings would show anything: a configurable source, a
 * multi-language picker, or a WebView login. Mirrors the source-settings screen
 * so the sheet never leads to an empty page.
 */
private fun ExtensionItem.hasSettings(): Boolean {
    val source = loadedSource()
    return source is ConfigurableSource ||
        source is MultiLanguageSource ||
        source is WebViewLoginSource ||
        source is MultiHostSource
}

private fun ExtensionItem.loadedSource() = when {
    !isCompatible -> null
    this is ExtensionItem.Installed -> loaded.source
    this is ExtensionItem.InstalledOnly -> loaded.source
    else -> null
}
