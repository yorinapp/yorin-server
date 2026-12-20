// Derived from recloudstream/cloudstream (GPL-3.0), commit 2c2029a1a7, app/src/main/java/com/lagradost/cloudstream3/syncproviders/AccountManager.kt
// Only the AniList api, as a logged-out instance; no account storage.
package com.lagradost.cloudstream3.syncproviders

import com.lagradost.cloudstream3.syncproviders.providers.AniListApi

abstract class AccountManager {
    companion object {
        const val NONE_ID: Int = -1
        val aniListApi = AniListApi()

        val syncApis = arrayOf(
            SyncRepo(aniListApi)
        )
    }
}
