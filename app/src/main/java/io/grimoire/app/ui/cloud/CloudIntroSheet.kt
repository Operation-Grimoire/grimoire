package io.grimoire.app.ui.cloud

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.CloudUpload
import io.grimoire.ui.icon.LocalLibrary
import io.grimoire.ui.icon.MenuBook

internal enum class CloudIntroVariant {
    /** Original continuity-arc sheet ("Grimoire Cloud"). */
    Classic,
    /** Benefit-first title ("Pick up where you left off") with the Grimoire ghost illustration. */
    Ghost,
}

/** Selected variant while the owner compares both options; keep only the chosen one at the end. */
internal val ActiveCloudIntroVariant: CloudIntroVariant = CloudIntroVariant.Ghost

/**
 * One-time Grimoire Cloud introduction bottom sheet.
 * Swiping down or pressing Back dismisses as "Not now". Adapts cleanly to portrait,
 * landscape, small phones, 200% font scale, and RTL locales.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CloudIntroBottomSheet(
    onSignIn: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    variant: CloudIntroVariant = ActiveCloudIntroVariant,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = modifier,
    ) {
        CloudIntroSheetContent(
            onSignIn = onSignIn,
            onDismiss = onDismiss,
            variant = variant,
        )
    }
}

@Composable
internal fun CloudIntroSheetContent(
    onSignIn: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    variant: CloudIntroVariant = ActiveCloudIntroVariant,
) {
    val config = LocalConfiguration.current
    val density = LocalDensity.current
    val containerSize = LocalWindowInfo.current.containerSize
    val widthDp = with(density) { containerSize.width.toDp() }
    val heightDp = with(density) { containerSize.height.toDp() }
    val isLandscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE && widthDp >= 560.dp
    val isCompactHeight = heightDp < 640.dp
    val titleRes = when (variant) {
        CloudIntroVariant.Classic -> R.string.onboarding_cloud_title
        CloudIntroVariant.Ghost -> R.string.cloud_intro_ghost_title
    }
    val subtitleRes = when (variant) {
        CloudIntroVariant.Classic -> R.string.cloud_intro_subtitle
        CloudIntroVariant.Ghost -> R.string.cloud_intro_ghost_subtitle
    }
    val findLaterPath = stringResource(
        R.string.cloud_intro_find_later,
        stringResource(R.string.more_title),
        stringResource(R.string.settings_title),
        stringResource(R.string.settings_account_title),
    )

    if (isLandscape) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(start = 24.dp, end = 24.dp, bottom = 20.dp),
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(0.95f),
            ) {
                when (variant) {
                    CloudIntroVariant.Classic -> CloudIntroIllustration(height = 128.dp)
                    CloudIntroVariant.Ghost -> CloudIntroGhostIllustration(height = 132.dp)
                }
                Text(
                    text = stringResource(titleRes),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = findLaterPath,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.weight(1.05f),
            ) {
                CloudIntroBenefits()
                Spacer(Modifier.height(2.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.cloud_intro_not_now))
                    }
                    Button(
                        onClick = onSignIn,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.account_sign_in))
                    }
                }
            }
        }
    } else {
        Column(
            verticalArrangement = Arrangement.spacedBy(if (isCompactHeight) 14.dp else 18.dp),
            modifier = modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(start = 24.dp, end = 24.dp, bottom = 20.dp),
        ) {
            when (variant) {
                CloudIntroVariant.Classic -> CloudIntroIllustration(height = if (isCompactHeight) 118.dp else 148.dp)
                CloudIntroVariant.Ghost -> CloudIntroGhostIllustration(height = if (isCompactHeight) 124.dp else 156.dp)
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(titleRes),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(subtitleRes),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            CloudIntroBenefits()

            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Button(
                    onClick = onSignIn,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.account_sign_in))
                }
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.cloud_intro_not_now))
                }
            }

            Text(
                text = findLaterPath,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun CloudIntroBenefits() {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CloudBenefitRow(
            icon = AppIcons.MenuBook,
            text = stringResource(R.string.cloud_intro_benefit_place),
        )
        CloudBenefitRow(
            icon = AppIcons.LocalLibrary,
            text = stringResource(R.string.cloud_intro_benefit_library),
        )
        CloudBenefitRow(
            icon = AppIcons.CloudUpload,
            text = stringResource(R.string.cloud_intro_benefit_locker),
        )
    }
}

@Composable
private fun CloudBenefitRow(
    icon: ImageVector,
    text: String,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.size(36.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
    }
}
