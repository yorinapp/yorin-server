// Derived from recloudstream/cloudstream (GPL-3.0), commit 2c2029a1a7, app/src/main/java/com/lagradost/cloudstream3/syncproviders/providers/AniListApi.kt
// Yorin has no accounts: this AniList api is always logged out and does no network calls. Only the data classes
// extensions parse AniList JSON into are kept, with upstream's fields, defaults and Jackson names.
package com.lagradost.cloudstream3.syncproviders.providers

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.syncproviders.AuthData
import com.lagradost.cloudstream3.syncproviders.AuthToken
import com.lagradost.cloudstream3.syncproviders.AuthUser
import com.lagradost.cloudstream3.syncproviders.SyncAPI
import com.lagradost.cloudstream3.syncproviders.SyncIdName

class AniListApi : SyncAPI() {
    override var name = "AniList"
    override val idPrefix = "anilist"

    override val hasOAuth2 = true
    override var mainUrl = "https://anilist.co"
    override val createAccountUrl = "$mainUrl/signup"
    override val syncIdName = SyncIdName.Anilist
    override var requireLibraryRefresh = true

    // Logged out: there is never a user, a status, a library or anything to write.
    override suspend fun user(token: AuthToken?): AuthUser? = null

    override suspend fun updateStatus(auth: AuthData?, id: String, newStatus: AbstractSyncStatus): Boolean = false

    override suspend fun status(auth: AuthData?, id: String): AbstractSyncStatus? = null

    override suspend fun load(auth: AuthData?, id: String): SyncResult? = null

    override suspend fun search(auth: AuthData?, query: String): List<SyncSearchResult>? = null

    override suspend fun library(auth: AuthData?): LibraryMetadata? = null

    data class Title(
        @JsonProperty("english") val english: String?,
        @JsonProperty("romaji") val romaji: String?,
    ) {
        companion object {
            /** Compose's stability marker, which extensions built with Compose read. */
            const val `$stable`: Int = 0
        }
    }

    data class CoverImage(
        @JsonProperty("medium") val medium: String?,
        @JsonProperty("large") val large: String?,
        @JsonProperty("extraLarge") val extraLarge: String?,
    ) {
        companion object {
            /** Compose's stability marker, which extensions built with Compose read. */
            const val `$stable`: Int = 0
        }
    }

    data class SeasonNextAiringEpisode(
        @JsonProperty("episode") val episode: Int?,
        @JsonProperty("timeUntilAiring") val timeUntilAiring: Int?,
    ) {
        companion object {
            /** Compose's stability marker, which extensions built with Compose read. */
            const val `$stable`: Int = 0
        }
    }

    data class RecommendationConnection(
        @JsonProperty("edges") val edges: List<RecommendationEdge> = emptyList(),
        @JsonProperty("nodes") val nodes: List<Recommendation> = emptyList(),
    ) {
        companion object {
            /** Compose's stability marker, which extensions built with Compose read. */
            const val `$stable`: Int = 8
        }
    }

    data class RecommendationEdge(
        @JsonProperty("node") val node: Recommendation,
    ) {
        companion object {
            /** Compose's stability marker, which extensions built with Compose read. */
            const val `$stable`: Int = 0
        }
    }

    data class Recommendation(
        @JsonProperty("mediaRecommendation") val mediaRecommendation: RecommendedMedia?,
    ) {
        companion object {
            /** Compose's stability marker, which extensions built with Compose read. */
            const val `$stable`: Int = 0
        }
    }

    data class RecommendedMedia(
        @JsonProperty("id") val id: Int?,
        @JsonProperty("title") val title: MediaTitle?,
        @JsonProperty("coverImage") val coverImage: MediaCoverImage?,
    ) {
        companion object {
            /** Compose's stability marker, which extensions built with Compose read. */
            const val `$stable`: Int = 0
        }
    }

    data class MediaTitle(
        @JsonProperty("romaji") val romaji: String?,
        @JsonProperty("english") val english: String?,
        @JsonProperty("native") val native: String?,
        @JsonProperty("userPreferred") val userPreferred: String?,
    ) {
        companion object {
            /** Compose's stability marker, which extensions built with Compose read. */
            const val `$stable`: Int = 0
        }
    }

    data class MediaCoverImage(
        @JsonProperty("extraLarge") val extraLarge: String?,
        @JsonProperty("large") val large: String?,
        @JsonProperty("medium") val medium: String?,
        @JsonProperty("color") val color: String?,
    ) {
        companion object {
            /** Compose's stability marker, which extensions built with Compose read. */
            const val `$stable`: Int = 0
        }
    }

    data class LikePageInfo(
        @JsonProperty("total") val total: Int?,
        @JsonProperty("currentPage") val currentPage: Int?,
        @JsonProperty("lastPage") val lastPage: Int?,
        @JsonProperty("perPage") val perPage: Int?,
        @JsonProperty("hasNextPage") val hasNextPage: Boolean?,
    ) {
        companion object {
            /** Compose's stability marker, which extensions built with Compose read. */
            const val `$stable`: Int = 0
        }
    }
}
