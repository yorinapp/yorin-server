@file:Suppress("PropertyName")

package eu.kanade.tachiyomi.source.model

import kotlinx.serialization.json.JsonObject
import java.io.Serializable
import kotlin.time.Instant

interface SChapter : Serializable {

    var url: String

    var name: String

    var chapter_number: Float

    var scanlator: String?

    var date_upload: Long

    /**
     * Extra metadata associated with the chapter.
     *
     * The JSON object is not visible to users and intended for internal or source-specific
     * purposes. Apps may define their own namespaced keys (e.g., `"mihon.*"`) for sources to populate.
     *
     * This allows apps to attach and ask for custom information without affecting the visible
     * chapter data.
     *
     * @since tachiyomix 1.6
     */
    var memo: JsonObject

    // tachiyomix 1.7 (mihonapp/extensions-lib, Apache-2.0): what a chapter can say besides its name and number.
    // Extensions built for 1.7 set these on every chapter, so the host keeps them; it reads number and scanlators.

    /** @since tachiyomix 1.7 */
    var thumbnail: Thumbnail?

    /** The volume as text (`"1"`, `"1.5"`, `"1a"`, `"nan"`), or null. @since tachiyomix 1.7 */
    var volume: String?

    /** The chapter number as text, like [volume]; [chapter_number] is the older float. @since tachiyomix 1.7 */
    var number: String?

    /** @since tachiyomix 1.7 */
    var scanlators: List<String>

    /** A BCP 47 tag, or null for the manga's language. @since tachiyomix 1.7 */
    var language: String?

    /** Whether the chapter can be read now. @since tachiyomix 1.7 */
    var contentAccess: ContentAccess

    /** A free-form note shown with the chapter. @since tachiyomix 1.7 */
    var note: String?

    /** @since tachiyomix 1.7 */
    var stats: Stats

    /** @since tachiyomix 1.7 */
    var hasMusic: Boolean

    fun copyFrom(other: SChapter) {
        name = other.name
        url = other.url
        date_upload = other.date_upload
        chapter_number = other.chapter_number
        scanlator = other.scanlator
        memo = other.memo
        thumbnail = other.thumbnail
        volume = other.volume
        number = other.number
        scanlators = other.scanlators
        language = other.language
        contentAccess = other.contentAccess
        note = other.note
        stats = other.stats
        hasMusic = other.hasMusic
    }

    /** A chapter thumbnail (tachiyomix 1.6 extensions name it, 1.7 ones set it). */
    data class Thumbnail(val url: String, val aspectRatio: Double = 1.0)

    /** @since tachiyomix 1.7 */
    data class Stats(val views: Long? = null, val likes: Long? = null)

    /** Open, unlocked by the user, locked, or unlocking on its own at [Scheduled.unlockAt]. @since tachiyomix 1.7 */
    sealed interface ContentAccess {
        data object Open : ContentAccess

        data object Unlocked : ContentAccess

        data object Locked : ContentAccess

        data class Scheduled(val unlockAt: Instant) : ContentAccess
    }

    companion object {
        fun create(): SChapter {
            return SChapterImpl()
        }
    }
}
