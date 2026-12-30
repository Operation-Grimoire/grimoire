package io.grimoire.app.ui.screen.extensions

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.ui.component.ExtensionIcon
import io.grimoire.app.util.languageLabel
import io.grimoire.ui.component.sheet.SheetTitle
import io.grimoire.ui.component.sheet.sheetListItemColors
import io.grimoire.ui.icon.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import androidx.lifecycle.viewmodel.compose.viewModel

@Composable
internal fun ExtensionCatalog(
    sync: ExtensionSync?,
    accountAccess: StateFlow<OfferAccess?>,
    content: LazyListScope.() -> Unit,
) {
    var reviewing by rememberSaveable { mutableStateOf<String?>(null) }
    val state = sync?.state?.collectAsState()?.value
    val access = if (sync != null) accountAccess.collectAsState().value else null
    val requests = remember(sync, state, accountAccess, access) {
        if (sync == null || state == null || access == null) emptyList()
        else state.visibleOffers(access).map { OfferRequest(sync, accountAccess, access, state.account, it) }
    }
    val actions = if (sync != null) viewModel<OfferActions>() else null
    val review: (OfferRequest) -> Unit = {
        actions?.forget(it.token)
        reviewing = it.token
    }
    val close: () -> Unit = {
        actions?.forget(reviewing)
        reviewing = null
    }
    val request = requests.singleOrNull { it.token == reviewing }
    if (request != null) {
        key(request.token) {
            ExtensionReview(request, state?.systemInstaller == true, checkNotNull(actions), close)
        }
    } else if (reviewing != null && access != null && state != null) {
        LaunchedEffect(reviewing) { close() }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp
        Row(Modifier.fillMaxSize()) {
            if (wide && requests.isNotEmpty()) {
                ExtensionOfferCard(
                    requests, review,
                    Modifier.width(340.dp).verticalScroll(rememberScrollState()).padding(bottom = 96.dp),
                )
            }
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 96.dp)) {
                // Keep the first slot stable while the account is loading. Otherwise the lazy
                // list anchors on the next section and inserts the card above the viewport.
                if (!wide && sync != null) {
                    item(key = "__extension_offers__") {
                        // A zero-height item is skipped as a scroll anchor.
                        if (requests.isEmpty()) Spacer(Modifier.height(1.dp))
                        else ExtensionOfferCard(requests, review)
                    }
                }
                content()
            }
        }
    }
}

@Composable
internal fun ExtensionOfferCard(
    requests: List<OfferRequest>,
    onReview: (OfferRequest) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.large,
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(top = 12.dp, bottom = 4.dp)) {
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(AppIcons.Sync, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                Text(
                    stringResource(R.string.extsync_card_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            requests.forEachIndexed { index, request ->
                val repo = request.offer
                key(request.token) {
                    if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                    if (repo.direct) {
                        DirectOffer(request)
                    } else {
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            headlineContent = { Text(repo.name) },
                            supportingContent = {
                                val count = repo.extensions.size
                                val label = when {
                                    repo.newRepo && count == 0 -> stringResource(R.string.extsync_new)
                                    repo.newRepo -> pluralStringResource(R.plurals.extsync_new_count, count, count)
                                    else -> pluralStringResource(R.plurals.extsync_count, count, count)
                                }
                                Text(label)
                            },
                            trailingContent = { Icon(AppIcons.KeyboardArrowRight, null) },
                            modifier = Modifier.clickable(
                                role = Role.Button, onClickLabel = stringResource(R.string.extsync_review),
                            ) { onReview(request) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DirectOffer(request: OfferRequest) {
    val repo = request.offer
    val item = repo.extensions.single()
    val actions = viewModel<OfferActions>()
    val submission = actions.pending(request.token)
    val busy = submission != null
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(submission) {
        if (submission != null) {
            try {
                submission.await()
                failed = false
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed = true
            }
            actions.consumed(request.token, submission)
        }
    }
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        leadingContent = { OfferIcon(item, repo.iconUrl(item)) },
        headlineContent = { Text(item.name) },
        supportingContent = { Text(repo.name) },
    )
    if (failed) Text(stringResource(R.string.error_download_failed), Modifier.padding(horizontal = 16.dp))
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = { request.dismiss() }, enabled = !busy) { Text(stringResource(R.string.extsync_no)) }
        FilledTonalButton(enabled = !busy, onClick = {
            actions.submit(request, listOf(item))
        }) { Text(stringResource(if (failed) R.string.action_retry else R.string.action_install)) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExtensionReview(request: OfferRequest, systemInstaller: Boolean, actions: OfferActions, close: () -> Unit) {
    val offer = request.offer
    var lastReview by rememberSaveable { mutableStateOf<String?>(null) }
    var unchecked by rememberSaveable(offer.id) { mutableStateOf<List<String>>(emptyList()) }
    var result by remember { mutableStateOf<ReviewedOffer?>(null) }
    var failure by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    val submission = actions.pending(request.token)
    val sending = submission != null
    LaunchedEffect(submission) {
        if (submission != null) {
            try {
                submission.await()
                close()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: ChangedOffer) {
                close()
            } catch (_: Exception) {
                failure = true
            }
            actions.consumed(request.token, submission)
        }
    }
    // Entered only after a tap. A restored sheet keeps deselections, never replays an install.
    LaunchedEffect(request.token, attempt) {
        if (!offer.usable) return@LaunchedEffect
        failure = false
        result = null
        try {
            val reviewed = actions.load(request)
            val token = bindingToken(listOf(request.token), reviewed.available)
            if (lastReview != null && lastReview != token) {
                close()
                return@LaunchedEffect
            }
            lastReview = token
            result = reviewed
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: ChangedOffer) {
            close()
        } catch (_: Exception) {
            failure = true
        }
    }
    val review = result
    val selected = review?.available.orEmpty().filterNot { it.pkg in unchecked }
    ModalBottomSheet(
        onDismissRequest = close,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.navigationBarsPadding().padding(bottom = 16.dp)) {
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                SheetTitle(offer.name)
                val custom = offer.endpoint as? OfferEndpoint.Custom
                if (custom == null) {
                    Text(stringResource(R.string.extsync_other), Modifier.padding(horizontal = 16.dp))
                } else {
                    Text(
                        custom.url, Modifier.padding(horizontal = 16.dp),
                        style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                    )
                    if (offer.newRepo && offer.usable) Surface(
                        Modifier.padding(16.dp), shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    ) {
                        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Icon(AppIcons.WarningAmber, null, Modifier.size(20.dp))
                            Text(stringResource(R.string.extsync_warning, custom.host), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                when {
                    !offer.usable -> Text(stringResource(R.string.extsync_bad_address), Modifier.padding(16.dp))
                    failure -> Text(stringResource(R.string.error_download_failed), Modifier.padding(16.dp))
                    review == null -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp))
                    else -> {
                        review.available.forEach { item ->
                            OfferItem(item, offer.iconUrl(item), item in selected) { checked ->
                                unchecked = ArrayList(if (checked) unchecked - item.pkg else unchecked + item.pkg)
                            }
                        }
                        if (review.missing.isNotEmpty()) {
                            HorizontalDivider(Modifier.padding(16.dp))
                            Text(
                                stringResource(R.string.extsync_unavailable),
                                Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.labelLarge,
                            )
                            review.missing.forEach { OfferItem(it, offer.iconUrl(it), false, null) }
                        }
                    }
                }
                if (systemInstaller && selected.isNotEmpty()) {
                    ExtensionInfoNote(R.string.extsync_system, Modifier.padding(16.dp))
                }
            }
            val button = Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(min = 48.dp)
            if (failure) {
                Button({ actions.forget(request.token); attempt++ }, button) { Text(stringResource(R.string.action_retry)) }
            } else if (review != null && (offer.newRepo || review.available.isNotEmpty())) {
                val label = when {
                    offer.newRepo && selected.isEmpty() -> stringResource(R.string.extensions_add_repository)
                    selected.isEmpty() -> stringResource(R.string.action_install)
                    offer.newRepo -> stringResource(R.string.extsync_add_install, selected.size)
                    else -> pluralStringResource(R.plurals.extsync_install, selected.size, selected.size)
                }
                Button(
                    modifier = button, enabled = !sending && (offer.newRepo || selected.isNotEmpty()),
                    onClick = { actions.submit(request, selected, review) },
                ) { Text(label) }
            }
            if (offer.usable) {
                TextButton({ request.dismiss(); close() }, button, enabled = !sending) {
                    Text(stringResource(R.string.extsync_no))
                }
            } else {
                TextButton(close, button) { Text(stringResource(R.string.action_close)) }
            }
        }
    }
}

@Composable
private fun OfferItem(item: OfferedExtension, iconUrl: String?, checked: Boolean, toggle: ((Boolean) -> Unit)?) {
    ListItem(
        colors = sheetListItemColors(),
        leadingContent = { OfferIcon(item, iconUrl) },
        headlineContent = { Text(item.name) },
        supportingContent = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(languageLabel(item.lang))
                if (item.versionName.isNotEmpty()) Text(item.versionName)
            }
        },
        trailingContent = if (toggle != null) ({ Checkbox(checked, onCheckedChange = null) }) else null,
        modifier = if (toggle == null) Modifier.alpha(0.6f).semantics { disabled() } else Modifier.toggleable(
            value = checked, role = Role.Checkbox, onValueChange = toggle,
        ),
    )
}

/** Loads one picture at most, the same file the list of available extensions shows, and only for an offer on screen. */
@Composable
private fun OfferIcon(item: OfferedExtension, iconUrl: String?) =
    ExtensionIcon(item.pkg, item.lang, iconUrl, badgeWhileLoading = true)

@Composable
internal fun ExtensionInfoNote(label: Int, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(AppIcons.Info, null, Modifier.size(18.dp))
        Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
    }
}
