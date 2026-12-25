package io.grimoire.app.ui.cloud

import android.content.Intent
import com.operationleyline.cardea.android.CardeaBrowserContract
import io.grimoire.app.MainActivity
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.data.sync.NetworkState

/** Inputs deciding whether the one-time Grimoire Cloud intro sheet may appear right now. */
internal data class CloudIntroEligibility(
    val onboardingDone: Boolean,
    val alreadySeen: Boolean,
    val accountState: AccountState,
    val restoreFailed: Boolean,
    val networkState: NetworkState,
    val isOnFirstScreen: Boolean,
    val launchedQuietly: Boolean,
    val tourRunningOrDue: Boolean,
    val otherDialogVisible: Boolean,
    val readAloudActive: Boolean,
)

/**
 * Pure gating rule for the one-time Grimoire Cloud bottom sheet.
 * Every exclusion waits for the next quiet start without consuming the one-time mark.
 */
internal fun shouldShowCloudIntro(input: CloudIntroEligibility): Boolean =
    input.onboardingDone &&
        !input.alreadySeen &&
        input.accountState == AccountState.SignedOut &&
        !input.restoreFailed &&
        input.networkState == NetworkState.USABLE &&
        input.isOnFirstScreen &&
        input.launchedQuietly &&
        !input.tourRunningOrDue &&
        !input.otherDialogVisible &&
        !input.readAloudActive

/**
 * False when the app was opened by a link, a share, a notification, a file open-with,
 * or a browser sign-in redirect.
 */
internal fun isQuietLaunchIntent(intent: Intent?): Boolean {
    if (intent == null) return true
    return isQuietLaunch(
        action = intent.action,
        hasNavTarget = intent.getStringExtra(MainActivity.EXTRA_NAV_TARGET) != null,
        hasData = intent.data != null,
        hasRedirect = CardeaBrowserContract.redirectFrom(intent) != null,
    )
}

internal fun isQuietLaunch(
    action: String?,
    hasNavTarget: Boolean,
    hasData: Boolean,
    hasRedirect: Boolean,
): Boolean {
    if (hasNavTarget || hasRedirect) return false
    if (action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE) return false
    if (action == Intent.ACTION_VIEW && hasData) return false
    return true
}
