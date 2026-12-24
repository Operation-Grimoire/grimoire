package io.grimoire.app.ui.component

import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The switch at the bottom of Updates and History. */
@RunWith(AndroidJUnit4::class)
class SwitchPagerTest {
    @get:Rule val compose = createComposeRule()

    @Test fun germanIsWholeAt200PercentOnANarrowPhone() =
        worksWith(listOf("Benachrichtigungen an", "Alle"), 320.dp, 640.dp, LayoutDirection.Ltr)

    @Test fun germanIsWholeAt200PercentInLandscape() =
        worksWith(listOf("Benachrichtigungen an", "Alle"), 640.dp, 320.dp, LayoutDirection.Ltr)

    @Test fun arabicIsWholeAt200Percent() = worksWith(listOf("الإشعارات مفعّلة", "الكل"), 320.dp, 640.dp, LayoutDirection.Rtl)

    private fun worksWith(tabs: List<String>, width: Dp, height: Dp, direction: LayoutDirection) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val density = Density(
            context.createConfigurationContext(Configuration(context.resources.configuration).apply { fontScale = 2f }),
        )
        var showSwitch by mutableStateOf(true)
        val spaces = mutableSetOf<Dp>()
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides density, LocalLayoutDirection provides direction) {
                MaterialTheme {
                    Box(Modifier.requiredSize(width, height)) {
                        SwitchPager(tabs, rememberPagerState { tabs.size }, showSwitch) { page, bottomSpace ->
                            spaces += bottomSpace
                            Text("Page $page", Modifier.fillMaxSize())
                        }
                    }
                }
            }
        }
        fun tab(label: String) =
            compose.onNode(hasText(label) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
        for (label in tabs) {
            val result = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(label, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(result) }
            val layout = result.single()
            assertFalse("'$label' is cut", layout.isLineEllipsized(layout.lineCount - 1))
            repeat(layout.lineCount - 1) { line ->
                assertEquals("'$label' breaks inside a word", ' ', label[layout.getLineEnd(line) - 1])
            }
        }
        tab(tabs[0]).assertIsSelected()
        tab(tabs[1]).assertIsNotSelected().performClick()
        compose.waitForIdle()
        tab(tabs[1]).assertIsSelected()

        // The list keeps its room while a selection bar has the place of the switch.
        val settled = spaces.last()
        assertTrue("The list has room below for the switch", settled > 48.dp)
        spaces.clear()
        showSwitch = false
        compose.waitForIdle()
        tab(tabs[0]).assertDoesNotExist()
        assertTrue(spaces.all { it == settled })
    }
}
