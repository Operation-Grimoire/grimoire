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
    val isResumed: Boolean = true,
    val updateCheckFinished: Boolean = true,
)

/**
 * Pure gating rule for the one-time Grimoire Cloud bottom sheet.
 * Every exclusion waits for the next quiet start without consuming the one-time mark.
 */
internal fun shouldShowCloudIntro(input: CloudIntroEligibility): Boolean =
    input.accountState == AccountState.SignedOut && quietStart(input)

internal fun shouldAskExtensionSync(input: CloudIntroEligibility): Boolean =
    input.accountState is AccountState.SignedIn && quietStart(input)

private fun quietStart(input: CloudIntroEligibility) =
    input.onboardingDone &&
        !input.alreadySeen &&
        !input.restoreFailed &&
        input.networkState == NetworkState.USABLE &&
        input.isOnFirstScreen &&
        input.launchedQuietly &&
        input.isResumed &&
        input.updateCheckFinished &&
        !input.tourRunningOrDue &&
        !input.otherDialogVisible &&
        !input.readAloudActive

/**
 * True only when the app was started quietly from the launcher ([Intent.ACTION_MAIN] with
 * [Intent.CATEGORY_LAUNCHER] and no nav target, URI data, or browser sign-in redirect).
 * Notifications, links, shares, file open-with, and auth redirects all return false.
 */
internal fun isQuietLaunchIntent(intent: Intent?): Boolean {
    if (intent == null) return false
    return isQuietLaunch(
        action = intent.action,
        hasLauncherCategory = intent.hasCategory(Intent.CATEGORY_LAUNCHER),
        hasNavTarget = intent.getStringExtra(MainActivity.EXTRA_NAV_TARGET) != null,
        hasData = intent.data != null,
        hasRedirect = CardeaBrowserContract.redirectFrom(intent) != null,
    )
}

internal fun isQuietLaunch(
    action: String?,
    hasLauncherCategory: Boolean,
    hasNavTarget: Boolean,
    hasData: Boolean,
    hasRedirect: Boolean,
): Boolean =
    action == Intent.ACTION_MAIN &&
        hasLauncherCategory &&
        !hasNavTarget &&
        !hasData &&
        !hasRedirect
