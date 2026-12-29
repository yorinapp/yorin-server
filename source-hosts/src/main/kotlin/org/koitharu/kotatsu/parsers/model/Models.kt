package org.koitharu.kotatsu.parsers.model

// Fresh declaration of the Kotatsu parser API surface (see ../MangaLoaderContext.kt).

import java.util.Locale

interface MangaSource {
    val name: String
}

enum class ContentType {
    MANGA,
    MANHWA,
    MANHUA,
    HENTAI,
    COMICS,
    NOVEL,
    ONE_SHOT,
    DOUJINSHI,
    IMAGE_SET,
    ARTIST_CG,
    GAME_CG,
    OTHER,
}

enum class ContentRating { SAFE, SUGGESTIVE, ADULT }

enum class MangaState { ONGOING, FINISHED, ABANDONED, PAUSED, UPCOMING, RESTRICTED }

enum class SortOrder {
    UPDATED,
    UPDATED_ASC,
    POPULARITY,
    POPULARITY_ASC,
    RATING,
    RATING_ASC,
    NEWEST,
    NEWEST_ASC,
    ALPHABETICAL,
    ALPHABETICAL_DESC,
    RELEVANCE,
}

data class MangaTag(val title: String, val key: String, val source: MangaSource)

data class MangaChapter(
    val id: Long,
    val title: String?,
    val number: Float,
    val volume: Int,
    val url: String,
    val scanlator: String?,
    val uploadDate: Long,
    val branch: String?,
    val source: MangaSource,
)

data class MangaPage(val id: Long, val url: String, val preview: String?, val source: MangaSource)

data class Manga(
    val id: Long,
    val title: String,
    val altTitles: Set<String>,
    val url: String,
    val publicUrl: String,
    val rating: Float,
    val contentRating: ContentRating?,
    val coverUrl: String?,
    val tags: Set<MangaTag>,
    val state: MangaState?,
    val authors: Set<String>,
    val largeCoverUrl: String? = null,
    val description: String? = null,
    val chapters: List<MangaChapter>? = null,
    val source: MangaSource,
) {
    companion object {
        const val NO_RATING = -1f
    }
}

data class MangaListFilter(
    val query: String? = null,
    val tags: Set<MangaTag> = emptySet(),
    val tagsExclude: Set<MangaTag> = emptySet(),
    val locale: Locale? = null,
    val states: Set<MangaState> = emptySet(),
    val contentRating: Set<ContentRating> = emptySet(),
) {
    companion object {
        val EMPTY = MangaListFilter()
    }
}

data class MangaListFilterCapabilities(
    val isMultipleTagsSupported: Boolean = false,
    val isTagsExclusionSupported: Boolean = false,
    val isSearchSupported: Boolean = false,
    val isSearchWithFiltersSupported: Boolean = false,
)

data class MangaListFilterOptions(
    val availableTags: Set<MangaTag> = emptySet(),
    val availableStates: Set<MangaState> = emptySet(),
    val availableContentRating: Set<ContentRating> = emptySet(),
)
