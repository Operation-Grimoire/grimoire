package io.grimoire.app.auth.account

import io.grimoire.app.BuildConfig

data class AccountConfig(val apiUrl: String, val userPoolId: String, val clientId: String) {
    val cognito = "https://cognito-idp.${userPoolId.substringBefore('_')}.amazonaws.com"
    val issuer = "$cognito/$userPoolId"

    companion object {
        const val PORTAL = "https://cloud.grimoireapp.org"
        const val REDIRECT_URI = "org.grimoireapp.app://auth/callback"

        fun fromBuildConfig() = AccountConfig(
            BuildConfig.GRIMOIRE_API_URL,
            BuildConfig.GRIMOIRE_USER_POOL_ID,
            BuildConfig.GRIMOIRE_AUTH_CLIENT_ID,
        )
    }
}
