package io.grimoire.app.ui.component

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.grimoire.ui.component.FittingText
import kotlinx.coroutines.launch

/**
 * Pages to swipe between, with a switch in the pill at the bottom, for the few pages whose tabs
 * are short enough. [showSwitch] is off while a selection bar is at the bottom. With one of [tabs]
 * there is nothing to switch. [page] gets the room its list needs below the last row.
 */
@Composable
internal fun SwitchPager(
    tabs: List<String>,
    pagerState: PagerState,
    showSwitch: Boolean,
    modifier: Modifier = Modifier,
    page: @Composable (index: Int, bottomSpace: Dp) -> Unit,
) {
    val hasSwitch = tabs.size > 1
    var switchHeight by remember { mutableIntStateOf(0) }
    val measured = with(LocalDensity.current) { switchHeight.toDp() }
    // The same with and without the switch, so that beginning to select does not move the list.
    val bottomSpace = if (hasSwitch) measured + SwitchMargin * 2 else 0.dp
    Box(modifier.fillMaxSize()) {
        HorizontalPager(state = pagerState, verticalAlignment = Alignment.Top) { page(it, bottomSpace) }
        AnimatedVisibility(
            visible = hasSwitch && showSwitch,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter).padding(SwitchMargin),
        ) {
            BottomSwitch(tabs, pagerState, Modifier.onSizeChanged { switchHeight = it.height })
        }
    }
}

private val SwitchMargin = 16.dp

/** Round ends on one line, and corners that clear the words on two. */
private val TabShape = RoundedCornerShape(24.dp)

@Composable
private fun BottomSwitch(tabs: List<String>, pagerState: PagerState, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val longest = tabs.indices.maxBy { tabs[it].length }
    FloatingToolbar(modifier) {
        Row(Modifier.selectableGroup(), verticalAlignment = Alignment.CenterVertically) {
            tabs.forEachIndexed { index, label ->
                val selected = pagerState.currentPage == index
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        // The other labels take what they need, and the longest gets the rest.
                        .then(if (index == longest) Modifier.weight(1f, fill = false) else Modifier)
                        .clip(TabShape)
                        .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                        .selectable(
                            selected = selected,
                            role = Role.Tab,
                            onClick = { scope.launch { pagerState.animateScrollToPage(index) } },
                        )
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 20.dp, vertical = 8.dp),
                ) {
                    FittingText(
                        text = label,
                        maxLines = 2,
                        style = MaterialTheme.typography.labelLarge.copy(textAlign = TextAlign.Center),
                        color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
