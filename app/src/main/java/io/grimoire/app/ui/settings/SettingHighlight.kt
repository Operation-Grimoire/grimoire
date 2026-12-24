package io.grimoire.app.ui.settings

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import io.grimoire.app.ui.TopLevelDestination
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/** The row search asked its page to point at. Pages get theirs from [SettingHighlightHost]. */
internal class SettingHighlight {
    /** What search asked for, for a page that must open something before the row is there. */
    var requested by mutableStateOf<SettingEntry?>(null)

    /** The row that is tinted now: [requested], or the row it is hidden under. */
    var shown by mutableStateOf<SettingEntry?>(null)

    /** How strongly [shown] is tinted. */
    val tint = Animatable(0f)

    private val rows = MutableStateFlow(emptyMap<SettingEntry, BringIntoViewRequester>())

    fun add(entry: SettingEntry, scroll: BringIntoViewRequester = BringIntoViewRequester()) = rows.update { it + (entry to scroll) }
    fun remove(entry: SettingEntry) = rows.update { it - entry }

    /** Waits for the row of [entry] to be on the page, and settles for the one it is hidden under. */
    suspend fun find(entry: SettingEntry): SettingEntry? = generateSequence(entry) { it.shownUnder }
        .firstOrNull { row -> withTimeoutOrNull(ROW_WAIT_MS) { rows.first { row in it } } != null }

    /** Scrolls to the row of [entry] first, so the tint holds just as long on a row that was off the screen. */
    suspend fun show(entry: SettingEntry) {
        shown = entry
        tint.snapTo(TINT_ALPHA)
        rows.value[entry]?.bringIntoView()
        delay(HOLD_MS)
        tint.animateTo(0f, tween(FADE_MS))
    }
}

/** Null where nothing can be highlighted, such as the reader's sheet, which shares rows with Settings. */
internal val LocalSettingHighlight = staticCompositionLocalOf<SettingHighlight?> { null }

/** Lets the rows of the page at [backStackEntry] be highlighted by [openSetting]. */
@Composable
internal fun SettingHighlightHost(backStackEntry: NavBackStackEntry, content: @Composable () -> Unit) {
    val saved = backStackEntry.savedStateHandle
    val name by remember(saved) { saved.getStateFlow<String?>(HIGHLIGHT_KEY, null) }.collectAsState()
    val highlight = remember(saved) { SettingHighlight() }
    LaunchedEffect(name) {
        val entry = name?.let(SettingEntry::named) ?: return@LaunchedEffect
        try {
            highlight.requested = entry
            highlight.find(entry)?.let { highlight.show(it) }
        } finally {
            highlight.requested = null
            highlight.shown = null
        }
        // Once: turning the device or coming back to the page does not repeat it.
        saved[HIGHLIGHT_KEY] = null
    }
    CompositionLocalProvider(LocalSettingHighlight provides highlight, content = content)
}

/** Marks the row of [entry]: a page opened for it scrolls here and tints the row for a moment. */
internal fun Modifier.settingAnchor(entry: SettingEntry): Modifier = composed {
    val highlight = LocalSettingHighlight.current ?: return@composed this
    val scroll = remember { BringIntoViewRequester() }
    val color = MaterialTheme.colorScheme.primary
    DisposableEffect(entry, highlight) {
        highlight.add(entry, scroll)
        onDispose { highlight.remove(entry) }
    }
    // Over the content, because a list row paints its own background.
    bringIntoViewRequester(scroll).drawWithContent {
        drawContent()
        if (highlight.shown == entry) drawRect(color, alpha = highlight.tint.value)
    }
}

/** Opens the page [entry] names, or the page that has it with its row highlighted. */
internal fun NavHostController.openSetting(entry: SettingEntry) {
    if (entry.opens != null) {
        navigate(entry.opens) { launchSingleTop = true }
        return
    }
    // More is a tab, so go back to it instead of opening it a second time.
    val back = entry.page == SettingsPage.More && popBackStack(TopLevelDestination.More.route, inclusive = false)
    if (!back) navigate(entry.page.route) { launchSingleTop = true }
    currentBackStackEntry?.savedStateHandle?.set(HIGHLIGHT_KEY, entry.name)
}

private const val HIGHLIGHT_KEY = "highlight_setting"

/** Long enough for a page to read its settings, which decide which rows it shows. */
private const val ROW_WAIT_MS = 500L
private const val HOLD_MS = 700L
private const val FADE_MS = 400
private const val TINT_ALPHA = 0.16f
