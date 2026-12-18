package io.grimoire.app.ui.screen.extensions

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.extension.ExtensionLoadFailure
import io.grimoire.app.extension.TofuConfirmationRequest
import io.grimoire.app.extension.repo.ExtensionItem

/**
 * Non-blocking banner surfaced on the Extensions screen when one or more
 * extensions have been updated privately while their older Android app copies
 * are still installed.
 */
@Composable
internal fun ShadowedSharedCopiesBanner(
    count: Int,
    onRemoveOldCopies: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                pluralStringResource(R.plurals.extensions_old_app_copies_banner, count, count),
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedButton(onClick = onRemoveOldCopies) {
                Text(stringResource(R.string.extensions_remove_old_copies))
            }
        }
    }
}

/**
 * One-time TOFU (trust-on-first-use) confirmation dialog shown before the first
 * private install of a package from a custom (non-official) repository.
 */
@Composable
internal fun TofuTrustDialog(
    request: TofuConfirmationRequest,
    onApprove: () -> Unit,
    onDecline: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDecline,
        title = { Text(stringResource(R.string.extensions_tofu_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(
                        R.string.extensions_tofu_message,
                        request.entry.name,
                        request.repo.name,
                    ),
                )
                Text(
                    stringResource(R.string.extensions_tofu_package, request.entry.pkg),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(R.string.extensions_tofu_fingerprint, request.signerFingerprint),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onApprove) {
                Text(stringResource(R.string.extensions_tofu_trust_install))
            }
        },
        dismissButton = {
            TextButton(onClick = onDecline) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

/**
 * Context-aware remove dialog:
 * - Conflict (different signers): offers removing the private copy or the Android app separately.
 * - Both present (same signer): explains both Grimoire's copy and the Android app will be removed.
 * - Single copy (private or shared): standard removal confirmation.
 */
@Composable
internal fun RemoveExtensionDialog(
    item: ExtensionItem,
    onRemoveAll: () -> Unit,
    onRemovePrivateOnly: () -> Unit,
    onRemoveSystemAppOnly: () -> Unit,
    onDismiss: () -> Unit,
) {
    item.privateCopyFailure?.let { failure ->
        val description = when (failure) {
            ExtensionLoadFailure.CONFLICT ->
                stringResource(R.string.extensions_remove_conflict_description, item.name)
            ExtensionLoadFailure.UNTRUSTED,
            ExtensionLoadFailure.INVALID_FILE ->
                stringResource(R.string.extensions_remove_unloaded_private_description, item.name)
        }
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.extensions_remove_title)) },
            text = { Text(description) },
            confirmButton = {
                TextButton(onClick = onRemovePrivateOnly) {
                    Text(stringResource(R.string.extensions_remove_private_copy))
                }
            },
            dismissButton = {
                TextButton(onClick = onRemoveSystemAppOnly) {
                    Text(stringResource(R.string.extensions_remove_android_app))
                }
            },
        )
        return
    }

    val bothPresent = item.hasSharedCopy && item.hasPrivateCopy
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.extensions_remove_title)) },
        text = {
            Text(
                if (bothPresent) {
                    stringResource(R.string.extensions_remove_both_description, item.name)
                } else {
                    stringResource(R.string.extensions_remove_description, item.name)
                },
            )
        },
        confirmButton = {
            TextButton(onClick = onRemoveAll) {
                Text(stringResource(R.string.action_remove))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}
