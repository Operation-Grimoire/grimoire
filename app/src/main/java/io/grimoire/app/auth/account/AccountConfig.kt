package io.grimoire.app.auth.account

import com.operationleyline.cardea.CardeaConfig
import io.grimoire.app.BuildConfig

/**
 * Where a Grimoire account signs in and syncs. The build sets the service values
 * (production unless a local or staging build overrides them, see
 * `app/build.gradle.kts`). The redirect addresses are the app's own scheme, which
 * the manifest declares for `CardeaRedirectActivity` and the app client registers.
 */
data class AccountConfig(
    /** The sync service's base URL. */
    val apiUrl: String,
    /** The HTTPS origin of the pool's hosted sign-in pages. */
    val loginDomain: String,
    val userPoolId: String,
    /** The native app client: no secret, code grant with PKCE. */
    val clientId: String,
    val redirectUri: String = REDIRECT_URI,
    val logoutUri: String = LOGOUT_URI,
) {
    /** Cardea's configuration. Throws `CardeaException(NotConfigured)` for values that cannot work. */
    fun cardea(): CardeaConfig = CardeaConfig(
        userPoolId = userPoolId,
        clientId = clientId,
        loginDomain = loginDomain,
        redirectUri = redirectUri,
        logoutUri = logoutUri,
        scopes = SCOPES,
    )

    companion object {
        const val REDIRECT_URI = "org.grimoireapp.app://auth/callback"
        const val LOGOUT_URI = "org.grimoireapp.app://auth/signed-out"
        val SCOPES = listOf("openid", "email", "profile")

        /** The values this build was made with. */
        fun fromBuildConfig() = AccountConfig(
            apiUrl = BuildConfig.GRIMOIRE_API_URL,
            loginDomain = BuildConfig.GRIMOIRE_AUTH_DOMAIN,
            userPoolId = BuildConfig.GRIMOIRE_USER_POOL_ID,
            clientId = BuildConfig.GRIMOIRE_AUTH_CLIENT_ID,
        )
    }
}
