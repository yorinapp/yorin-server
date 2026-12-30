@file:Suppress("PropertyName")

package eu.kanade.tachiyomi.source.model

import kotlinx.serialization.json.JsonObject
import java.io.Serializable

interface SManga : Serializable {

    var url: String

    var title: String

    var thumbnail_url: String?

    var artist: String?

    var author: String?

    var status: Int

    var description: String?

    var genre: String?

    var update_strategy: UpdateStrategy

    var initialized: Boolean

    /**
     * Extra metadata associated with the manga.
     *
     * The JSON object is not visible to users and intended for internal or source-specific
     * purposes. Apps may define their own namespaced keys (e.g., `"mihon.*"`) for sources to populate.
     *
     * This allows apps to attach and ask for custom information without affecting the visible
     * manga data.
     *
     * @since tachiyomix 1.6
     */
    var memo: JsonObject

    // tachiyomix 1.7 (mihonapp/extensions-lib, Apache-2.0). Extensions built for 1.7 set these; the host keeps them.

    /** The genres as a list; without one set, [genre] split at commas. @since tachiyomix 1.7 */
    var genres: List<String>

    /** @since tachiyomix 1.7 */
    var altTitles: List<String>

    /** @since tachiyomix 1.7 */
    var banner: String?

    /** The BCP 47 tag of the content, or null for the source's. @since tachiyomix 1.7 */
    var language: String?

    /** @since tachiyomix 1.7 */
    var originalLanguage: String?

    /** @since tachiyomix 1.7 */
    var contentRating: ContentRating?

    /** @since tachiyomix 1.7 */
    var rating: Rating?

    /** @since tachiyomix 1.7 */
    var externalLinks: List<ExternalLink>

    /** @since tachiyomix 1.7 */
    var extraInfo: List<ExtraInfo>

    /** The manga's id on each tracker. @since tachiyomix 1.7 */
    var trackers: Map<Tracker, String>

    /** @since tachiyomix 1.7 */
    var stats: Stats

    /** @since tachiyomix 1.7 */
    var readingMode: ReadingMode?

    fun copy() = create().also {
        it.url = url
        it.title = title
        it.artist = artist
        it.author = author
        it.description = description
        it.genre = genre
        it.status = status
        it.thumbnail_url = thumbnail_url
        it.update_strategy = update_strategy
        it.initialized = initialized
        it.memo = memo
        it.genres = genres
        it.altTitles = altTitles
        it.banner = banner
        it.language = language
        it.originalLanguage = originalLanguage
        it.contentRating = contentRating
        it.rating = rating
        it.externalLinks = externalLinks
        it.extraInfo = extraInfo
        it.trackers = trackers
        it.stats = stats
        it.readingMode = readingMode
    }

    /**
     * Types tachiyomix 1.6 extensions name (they only use them after checking the app supports them, but HotSpot
     * resolves them when it loads the extension's class, ART does it lazily) and 1.7 ones set. The enums hold both
     * versions' names: 1.6's first, then 1.7's (`Everyone`... and `RightToLeft`...), as extensions look them up by name.
     */
    enum class ContentRating { SAFE, SUGGESTIVE, EROTICA, PORNOGRAPHIC, Everyone, Teen, Mature, Adults }

    enum class ReadingMode {
        DEFAULT, LEFT_TO_RIGHT, RIGHT_TO_LEFT, VERTICAL, WEBTOON, CONTINUOUS_VERTICAL, RightToLeft, LeftToRight, LongStrip,
    }

    /** A score out of 10 (`score` in tenths, 0..100), with the number of votes. @since tachiyomix 1.7 */
    class Rating(val score: Int, val votes: Int? = null)

    /** @since tachiyomix 1.7 */
    class ExternalLink(val label: String, val url: String, val language: String? = null)

    /** @since tachiyomix 1.7 */
    class ExtraInfo(val label: String, val value: String)

    /** @since tachiyomix 1.7 */
    data class Stats(val views: Long? = null, val likes: Long? = null, val followers: Long? = null)

    enum class Tracker {
        AniList, AnimePlanet, Bangumi, Comick, Hikka, Kitsu, MangaBaka, MangaUpdates, MyAnimeList, NovelUpdates,
        Shikimori,
    }

    companion object {
        const val UNKNOWN = 0
        const val ONGOING = 1
        const val COMPLETED = 2
        const val LICENSED = 3
        const val PUBLISHING_FINISHED = 4
        const val CANCELLED = 5
        const val ON_HIATUS = 6
        const val DROPPED = 7
        const val UPCOMING = 8

        fun create(): SManga {
            return SMangaImpl()
        }
    }
}
