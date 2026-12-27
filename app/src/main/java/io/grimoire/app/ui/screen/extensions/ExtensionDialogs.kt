package io.grimoire.app.ui.screen.extensions

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.extension.TofuConfirmationRequest
import io.grimoire.app.extension.repo.ExtensionItem
import io.grimoire.ui.icon.*

private const val GITHUB_APPLICATIONS_URL = "https://github.com/settings/applications"

/** A short notice above the extension list with the one action that settles it. */
@Composable
private fun NoticeCard(message: String, title: String? = null, actionLabel: String, onAction: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (title != null) Text(title, style = MaterialTheme.typography.titleSmall)
            Text(message, style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = onAction) { Text(actionLabel) }
        }
    }
}

/** Shown while Android app copies remain of extensions that now run inside Grimoire. */
@Composable
internal fun ShadowedSharedCopiesBanner(onRemoveOldCopies: () -> Unit) {
    NoticeCard(
        message = stringResource(R.string.extensions_old_app_copies),
        actionLabel = stringResource(R.string.extensions_remove_old_copies),
        onAction = onRemoveOldCopies,
    )
}

/** Shown when a repository needs a GitHub account, or one with more access. */
@Composable
internal fun AuthRequiredBanner(repoNames: List<String>, signedIn: Boolean, onConnect: () -> Unit) {
    val names = repoNames.joinToString(", ")
    if (signedIn) {
        val uriHandler = LocalUriHandler.current
        NoticeCard(
            title = stringResource(R.string.extensions_no_access, names),
            message = stringResource(R.string.extensions_org_access),
            actionLabel = stringResource(R.string.extensions_open_github),
            onAction = { uriHandler.openUri(GITHUB_APPLICATIONS_URL) },
        )
    } else {
        NoticeCard(
            title = stringResource(R.string.extensions_sign_in_required, names),
            message = stringResource(R.string.extensions_private_repositories),
            actionLabel = stringResource(R.string.extensions_connect_github),
            onAction = onConnect,
        )
    }
}

/** One line above the cached list when a repository could not be reached. */
@Composable
internal fun RepoLoadFailedRow(repoNames: List<String>, onRetry: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.extensions_repo_load_failed, repoNames.joinToString(", ")),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
    }
}

/**
 * One decision covers the displayed files and this repository’s future files with the same key.
 */
@Composable
internal fun TofuTrustDialog(
    request: TofuConfirmationRequest,
    onApprove: (TofuConfirmationRequest) -> Unit,
    onDecline: (TofuConfirmationRequest) -> Unit,
) {
    var showDetails by rememberSaveable(request.signerFingerprint) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { onDecline(request) },
        title = { Text(stringResource(if (request.entries.size == 1) R.string.extensions_tofu_title else R.string.trust_repository)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val host = request.repo.indexUrl.toHttpUrlOrNull()?.host ?: request.repo.indexUrl
                Text(request.repo.name, style = MaterialTheme.typography.titleMedium)
                request.entries.forEach { Text(it.name) }
                Text(
                    stringResource(R.string.extension_trust_host, host),
                    Modifier.padding(top = 8.dp),
                )
                Text(
                    stringResource(R.string.extension_trust_scope),
                    Modifier.padding(top = 8.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton(onClick = { showDetails = !showDetails }) {
                    Text(stringResource(R.string.extensions_tofu_details))
                    Icon(
                        if (showDetails) AppIcons.ExpandLess else AppIcons.ExpandMore,
                        contentDescription = null,
                    )
                }
                if (showDetails) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val packages = request.entries.map { stringResource(R.string.extensions_tofu_package, it.pkg) }
                        val fingerprint = stringResource(R.string.extensions_tofu_fingerprint, request.signerFingerprint)
                        (listOf(request.repo.indexUrl) + packages + fingerprint).forEach {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onApprove(request) }) { Text(stringResource(R.string.extensions_tofu_trust_install)) }
        },
        dismissButton = {
            TextButton(onClick = { onDecline(request) }) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

/**
 * Uninstall confirmation. When Grimoire's copy and the Android app disagree, the
 * body offers the two and recommends the one that is safe to drop.
 */
@Composable
internal fun RemoveExtensionDialog(
    item: ExtensionItem,
    onRemoveAll: () -> Unit,
    onRemovePrivateOnly: () -> Unit,
    onRemoveSystemAppOnly: () -> Unit,
    onDismiss: () -> Unit,
) {
    val conflict = item.privateCopyFailure != null
    var androidApp by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.extensions_remove_title, item.name)) },
        text = when {
            conflict -> {
                {
                    Column(Modifier.selectableGroup()) {
                        Text(
                            stringResource(R.string.extensions_remove_conflict_description),
                            Modifier.padding(bottom = 8.dp),
                        )
                        CopyOption(R.string.extensions_remove_private_copy, !androidApp) { androidApp = false }
                        CopyOption(R.string.extensions_remove_android_app, androidApp) { androidApp = true }
                    }
                }
            }
            item.hasSharedCopy && item.hasPrivateCopy -> {
                { Text(stringResource(R.string.extensions_remove_both_description)) }
            }
            else -> null
        },
        confirmButton = {
            TextButton(
                onClick = when {
                    !conflict -> onRemoveAll
                    androidApp -> onRemoveSystemAppOnly
                    else -> onRemovePrivateOnly
                },
            ) { Text(stringResource(R.string.browse_uninstall)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
private fun CopyOption(label: Int, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(stringResource(label))
    }
}
