package io.grimoire.app.ui.component

import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.grimoire.ui.component.SelectionAction
import io.grimoire.ui.component.SelectionActionBar
import io.grimoire.ui.component.SelectionTopBar
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.Search
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The words of the selection bars on a narrow phone, at the system's large text sizes. */
@RunWith(AndroidJUnit4::class)
class SelectionBarsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun wordsAreWholeAt130Percent() = wordsAreWhole(1.3f)

    @Test fun wordsAreWholeAt200Percent() = wordsAreWhole(2f)

    private fun wordsAreWhole(fontScale: Float) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // The density of a context scales text as the system does, which is not by one factor.
        val density = Density(
            context.createConfigurationContext(Configuration(context.resources.configuration).apply { this.fontScale = fontScale }),
        )
        val labels = listOf("Als gelesen markieren", "Herunterladen", "In Kategorie verschieben")
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides density) {
                MaterialTheme {
                    Column(Modifier.width(360.dp)) {
                        SelectionTopBar(count = 128, onClear = {}, onSelectAll = {})
                        SelectionActionBar(
                            visible = true,
                            actions = labels.map { SelectionAction(it, onClick = {}, icon = AppIcons.Search) },
                            overflow = listOf(SelectionAction("Teilen", onClick = {})),
                        )
                    }
                }
            }
        }
        val texts = compose.onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult),
            useUnmergedTree = true,
        )
        val seen = List(texts.fetchSemanticsNodes().size) { index ->
            val result = mutableListOf<TextLayoutResult>()
            texts[index].performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(result) }
            val layout = result.single()
            val text = layout.layoutInput.text.text
            // This layout calls any single line wider than its place, so look for the ellipsis.
            assertFalse("'$text' is cut", layout.isLineEllipsized(layout.lineCount - 1))
            repeat(layout.lineCount - 1) { line ->
                assertEquals("'$text' breaks inside a word", ' ', text[layout.getLineEnd(line) - 1])
            }
            text
        }
        assertEquals(labels, seen.filter { it in labels })
        assertEquals(1, seen.count { "128" in it })
    }
}
