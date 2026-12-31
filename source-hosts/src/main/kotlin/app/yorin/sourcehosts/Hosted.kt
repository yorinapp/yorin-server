package app.yorin.sourcehosts

import kotlinx.serialization.Serializable
import java.security.MessageDigest

/*
 * What every hosted format becomes. The manga side mirrors Mihon's SManga/SChapter/Page field for field, so the
 * Android app wraps a [HostedMangaSource] as a CatalogueSource and lists it under Manga like any extension source.
 * The novel side mirrors the Novels runtime's LNReader-shaped models (NovelItem, SourceNovel, PluginChapter), so a
 * [HostedNovelSource] joins Novels like an LNReader plugin or a Tsundoku source. The shared Kotlin extension host
 * serialises the same classes for `call(method, json)`; the fixtures in contracts/fixtures/sources pin their JSON.
 */

@Serializable
data class HostedManga(
    val url: String,
    val title: String,
    val artist: String? = null,
    val author: String? = null,
    val description: String? = null,
    val genres: List<String> = emptyList(),
    /** Mihon's SManga status constants ([MangaStatus]). */
    val status: Int = MangaStatus.UNKNOWN,
    val thumbnailUrl: String? = null,
    val initialized: Boolean = false,
)

@Serializable
data class HostedChapter(
    val url: String,
    val name: String,
    val dateUpload: Long = 0,
    val chapterNumber: Float = -1f,
    val scanlator: String? = null,
)

@Serializable
data class HostedPage(val index: Int, val url: String, val imageUrl: String? = null)

@Serializable
data class HostedMangaPage(val mangas: List<HostedManga>, val hasNextPage: Boolean)

/** Mihon's SManga status values. */
object MangaStatus {
    const val UNKNOWN = 0
    const val ONGOING = 1
    const val COMPLETED = 2
    const val LICENSED = 3
    const val PUBLISHING_FINISHED = 4
    const val CANCELLED = 5
    const val ON_HIATUS = 6
}

@Serializable
data class HostedSourceInfo(
    val id: Long,
    val name: String,
    val lang: String,
    /** `kotatsu`, `shosetsu` or `ireader` (format-links.json ids). */
    val format: String,
    /** `manga` or `novels`: where the source is listed. */
    val section: String,
    val supportsLatest: Boolean = false,
    val supportsSearch: Boolean = true,
    val baseUrl: String? = null,
)

interface HostedMangaSource {
    val info: HostedSourceInfo

    suspend fun popular(page: Int): HostedMangaPage
    suspend fun latest(page: Int): HostedMangaPage
    suspend fun search(query: String, page: Int): HostedMangaPage
    suspend fun details(manga: HostedManga): HostedManga

    /** Newest first, as Mihon lists chapters. */
    suspend fun chapters(manga: HostedManga): List<HostedChapter>
    suspend fun pages(chapter: HostedChapter): List<HostedPage>

    /** The image address of a page whose [HostedPage.imageUrl] is null (Mihon's getImageUrl). */
    suspend fun imageUrl(page: HostedPage): String
}

@Serializable
data class HostedNovelItem(val name: String, val path: String, val cover: String? = null)

@Serializable
data class HostedNovelChapter(
    val name: String,
    val path: String,
    val releaseTime: String? = null,
    val chapterNumber: Double? = null,
)

@Serializable
data class HostedNovel(
    val path: String,
    val name: String,
    val cover: String? = null,
    /** Comma-separated, like LNReader's `genres`. */
    val genres: String? = null,
    val summary: String? = null,
    val author: String? = null,
    val artist: String? = null,
    /** LNReader's words: Ongoing, Completed, Licensed, Publishing Finished, Cancelled, On Hiatus, Unknown. */
    val status: String? = null,
    val chapters: List<HostedNovelChapter> = emptyList(),
)

interface HostedNovelSource {
    val info: HostedSourceInfo

    /**
     * Ids this source was listed under before (Yorin server 0.1.12 and 0.1.13 listed an IReader source under its own
     * `id`), so saved novels that name one still find it. Not part of [info].
     */
    val legacyIds: List<Long> get() = emptyList()

    suspend fun popular(page: Int): List<HostedNovelItem>
    suspend fun search(query: String, page: Int): List<HostedNovelItem>

    /** The novel with its chapters, oldest first (the Novels reader's order). */
    suspend fun details(path: String): HostedNovel

    /** One chapter as HTML; the reader turns it into blocks (contracts/fixtures/novels/blocks). */
    suspend fun chapterText(path: String): String
}

/** A source that is in the extension but cannot run, with the reason in words (plan, Behaviour 4). */
@Serializable
data class NotLoaded(val name: String, val reason: String)

/** Thrown when a format's source cannot do something; the message is shown as is. */
class HostedSourceException(message: String, cause: Throwable? = null) : Exception(message, cause)

object SourceIds {
    /**
     * The source id of a hosted format: Mihon's rule (the first 8 bytes of an MD5, big-endian, sign bit cleared)
     * over `"<format>/<key>"`. Kotatsu's key is the parser's source name, Shosetsu's the extension's `id`, IReader's
     * the source's own `id` (IReader derives it from `"name/lang/versionId"` exactly as Mihon does, so an IReader and a
     * Tsundoku extension for one site would otherwise share an id). Mihon and Tsundoku sources keep their own ids;
     * a Mihon key (`"name/lang/versionId"`) has two slashes and these keys one (none of the keys holds a slash), so the
     * two never hash the same string. The extension host also refuses a second source with a taken id.
     */
    fun of(format: String, key: String): Long {
        val bytes = MessageDigest.getInstance("MD5").digest("$format/$key".toByteArray())
        return (0..7).map { bytes[it].toLong() and 0xff shl 8 * (7 - it) }.reduce(Long::or) and Long.MAX_VALUE
    }
}

object NovelText {
    /** LNReader's status words for Mihon's status numbers (IReader uses the same numbers). */
    fun statusWord(status: Int): String = when (status) {
        MangaStatus.ONGOING -> "Ongoing"
        MangaStatus.COMPLETED -> "Completed"
        MangaStatus.LICENSED -> "Licensed"
        MangaStatus.PUBLISHING_FINISHED -> "Publishing Finished"
        MangaStatus.CANCELLED -> "Cancelled"
        MangaStatus.ON_HIATUS -> "On Hiatus"
        else -> "Unknown"
    }

    fun escape(text: String): String = buildString {
        text.forEach {
            when (it) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                else -> append(it)
            }
        }
    }

    /** Plain text as HTML: one `<p>` per blank-line block, lines inside a block joined by a space. */
    fun plainToHtml(text: String): String = text.replace("\r\n", "\n")
        .split(Regex("\n\\s*\n"))
        .map { block -> block.lines().map(String::trim).filter(String::isNotEmpty).joinToString(" ") }
        .filter(String::isNotEmpty)
        .joinToString("") { "<p>${escape(it)}</p>" }

    /** Paragraphs (IReader text pages) as HTML. */
    fun paragraphsToHtml(paragraphs: List<String>): String =
        paragraphs.map(String::trim).filter(String::isNotEmpty).joinToString("") { "<p>${escape(it)}</p>" }
}
