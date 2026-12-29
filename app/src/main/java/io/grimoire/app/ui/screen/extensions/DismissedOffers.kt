package io.grimoire.app.ui.screen.extensions

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.ui.component.LangBadge
import io.grimoire.app.util.languageLabel
import io.grimoire.ui.component.sheet.SheetTitle
import io.grimoire.ui.component.sheet.sheetListItemColors
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.Restore
import io.grimoire.ui.icon.Storage

/** The row that opens the offers the reader turned down. Nothing at all when there are none to show. */
@Composable
internal fun DismissedOffersRow(offers: List<DismissedOffer>, onShowAgain: (DismissedOffer) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    if (offers.isEmpty()) {
        // The last one was brought back, or hidden categories were locked. Never open again by itself.
        LaunchedEffect(Unit) { open = false }
        return
    }
    ListItem(
        leadingContent = { Icon(AppIcons.Restore, contentDescription = null) },
        headlineContent = { Text(stringResource(R.string.extsync_dismissed)) },
        modifier = Modifier.clickable { open = true },
    )
    if (open) DismissedOffersSheet(offers, onShowAgain, onDismiss = { open = false })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DismissedOffersSheet(
    offers: List<DismissedOffer>,
    onShowAgain: (DismissedOffer) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.navigationBarsPadding().padding(bottom = 16.dp)) {
            SheetTitle(stringResource(R.string.extsync_dismissed))
            LazyColumn {
                items(offers, key = { it.token }) { offer ->
                    val label = stringResource(R.string.extsync_show_again)
                    val kind = stringResource(if (offer.lang == null) R.string.extsync_repository else R.string.extsync_extension)
                    val spoken = listOfNotNull(kind, offer.name, offer.from, offer.lang?.let(::languageLabel))
                        .filter { it.isNotBlank() }.distinct().joinToString(", ")
                    ListItem(
                        modifier = Modifier.clearAndSetSemantics {
                            contentDescription = spoken
                            role = Role.Button
                            onClick(label) { onShowAgain(offer); true }
                        },
                        colors = sheetListItemColors(),
                        leadingContent = {
                            if (offer.lang != null) LangBadge(offer.lang)
                            else Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                                Icon(AppIcons.Storage, contentDescription = null)
                            }
                        },
                        headlineContent = { Text(offer.name) },
                        supportingContent = { Text(offer.from) },
                        trailingContent = {
                            TextButton(onClick = { onShowAgain(offer) }) { Text(label) }
                        },
                    )
                }
            }
        }
    }
}
