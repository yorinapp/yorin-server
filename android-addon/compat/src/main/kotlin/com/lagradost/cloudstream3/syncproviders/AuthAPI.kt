// Derived from recloudstream/cloudstream (GPL-3.0), commit 2c2029a1a7, app/src/main/java/com/lagradost/cloudstream3/syncproviders/AuthAPI.kt
// Only what the sync classes and extensions link against; Yorin has no accounts, so there is no login, token store or refresh.
package com.lagradost.cloudstream3.syncproviders

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.APIHolder

data class AuthToken(
    @JsonProperty("accessToken") val accessToken: String? = null,
    @JsonProperty("refreshToken") val refreshToken: String? = null,
    /** In UnixTime (sec) when it expires */
    @JsonProperty("accessTokenLifetime") val accessTokenLifetime: Long? = null,
    /** In UnixTime (sec) when it expires */
    @JsonProperty("refreshTokenLifetime") val refreshTokenLifetime: Long? = null,
    @JsonProperty("payload") val payload: String? = null,
) {
    fun isAccessTokenExpired(marginSec: Long = 10L) =
        accessTokenLifetime != null && APIHolder.unixTime + marginSec >= accessTokenLifetime

    fun isRefreshTokenExpired(marginSec: Long = 10L) =
        refreshTokenLifetime != null && APIHolder.unixTime + marginSec >= refreshTokenLifetime
}

data class AuthUser(
    /** Account display-name, can also be email if name does not exist */
    @JsonProperty("name") val name: String?,
    /** Unique account identifier. */
    @JsonProperty("id") val id: Int,
    /** Profile picture URL */
    @JsonProperty("profilePicture") val profilePicture: String? = null,
    /** Profile picture Headers of the URL */
    @JsonProperty("profilePictureHeaders") @JsonAlias("profilePictureHeader")
    val profilePictureHeaders: Map<String, String>? = null,
)

data class AuthData(
    @JsonProperty("user") val user: AuthUser,
    @JsonProperty("token") val token: AuthToken,
)

/** Stateless Authentication class used for all personalized content */
abstract class AuthAPI {
    open val name: String = "NONE"
    open val idPrefix: String = "NONE"

    /** Drawable icon of the service */
    open val icon: Int? = null

    /** If this service requires an account to use */
    open val requiresLogin: Boolean = true

    /** Link to a website for creating a new account */
    open val createAccountUrl: String? = null

    /** The sensitive redirect URL from OAuth should contain "/redirectUrlIdentifier" to trigger the login */
    open val redirectUrlIdentifier: String? = null

    /** Has OAuth2 login support, including login, loginRequest and refreshToken */
    open val hasOAuth2: Boolean = false

    /** Has on device pin support, aka login with a QR code */
    open val hasPin: Boolean = false

    /** Has in app login support, aka login with a dialog */
    open val hasInApp: Boolean = false

    /** Is this url a valid redirect url for this service? */
    @Throws
    open fun isValidRedirectUrl(url: String): Boolean =
        redirectUrlIdentifier != null && url.contains("/$redirectUrlIdentifier")

    /** Get the visible user account */
    @Throws
    open suspend fun user(token: AuthToken?): AuthUser? = throw NotImplementedError()
}
