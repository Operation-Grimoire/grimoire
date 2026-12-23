package io.grimoire.app.ui.screen.settings.connections

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.grimoire.app.ui.screen.settings.github.GitHubAuthScreen

/**
 * GitHub is the only connection, so this route shows it directly. The separate GitHub route
 * ([onNavigateToGitHub]) stays only for the navigation graph.
 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun ConnectionsSettingsScreen(
    onNavigateBack: () -> Unit,
    onNavigateToGitHub: () -> Unit,
    modifier: Modifier = Modifier,
) {
    GitHubAuthScreen(onNavigateBack = onNavigateBack, modifier = modifier)
}
