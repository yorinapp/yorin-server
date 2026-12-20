// Derived from recloudstream/cloudstream (GPL-3.0), commit 2c2029a1a7, app/src/main/java/com/lagradost/cloudstream3/syncproviders/AuthRepo.kt
// Yorin has no accounts: nobody is ever logged in, so authData/authUser are always null and nothing is stored.
package com.lagradost.cloudstream3.syncproviders

/** Safe abstraction for AuthAPI that provides both a catching interface, and automatic token management. */
abstract class AuthRepo(open val api: AuthAPI) {
    fun isValidRedirectUrl(url: String) = runCatching { api.isValidRedirectUrl(url) }.getOrDefault(false)
    val idPrefix get() = api.idPrefix
    val name get() = api.name
    val icon get() = api.icon
    val requiresLogin get() = api.requiresLogin
    val createAccountUrl get() = api.createAccountUrl
    val hasOAuth2 get() = api.hasOAuth2
    val hasPin get() = api.hasPin
    val hasInApp get() = api.hasInApp
    val isAvailable get() = !api.requiresLogin || authUser() != null

    @Throws
    protected suspend fun freshAuth(): AuthData? = authData()

    fun authData(): AuthData? = null

    fun authToken(): AuthToken? = authData()?.token

    fun authUser(): AuthUser? = authData()?.user

    val accounts: Array<AuthData> get() = emptyArray()
    var accountId: Int
        get() = AccountManager.NONE_ID
        set(@Suppress("UNUSED_PARAMETER") value) {}
}
