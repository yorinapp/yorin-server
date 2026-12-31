package app.yorin.extensionhost.hosted

import app.yorin.sourcehosts.HostedChapter
import app.yorin.sourcehosts.HostedManga
import app.yorin.sourcehosts.HostedMangaPage
import app.yorin.sourcehosts.HostedMangaSource
import app.yorin.sourcehosts.HostedNovel
import app.yorin.sourcehosts.HostedNovelItem
import app.yorin.sourcehosts.HostedNovelSource
import app.yorin.sourcehosts.HostedPage
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.model.FilterList
import app.yorin.extensionhost.ExtensionHost.HostException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.Headers
import okhttp3.OkHttpClient
import java.time.Instant

/**
 * What the extension host needs of a hosted source to fetch its images the way it does for an `HttpSource`
 * (`image` and `cover`): the app's client, the source's headers and, for a page without an image address, the
 * source's own answer.
 */
interface HostedImages {
    /** `kotatsu`, `shosetsu` or `ireader` (format-links.json ids). */
    val format: String
    val client: OkHttpClient
    val headers: Headers
    val baseUrl: String?

    suspend fun imageUrl(page: Page): String
}

/**
 * A Kotatsu parser as a Mihon `CatalogueSource` (contracts/source-shims/README.md "The step 4 host library"): the host
 * lists it under Manga and answers its calls like an extension source's, so the app needs no new call sites.
 */
class HostedCatalogue(
    private val hosted: HostedMangaSource,
    override val client: OkHttpClient,
    override val headers: Headers,
    private val settings: HostedSettingsStore? = null,
) : CatalogueSource, HostedImages, HostedSettingsSource {

    override fun preferences(set: JsonObject?): JsonElement {
        val store = settings ?: throw HostException("unsupported", "the source has no settings")
        return store.preferences(id, hosted.info.baseUrl?.removePrefix("https://")?.removePrefix("http://")?.trimEnd('/'), set)
    }

    override val id: Long get() = hosted.info.id
    override val name: String get() = hosted.info.name
    override val lang: String get() = hosted.info.lang
    override val supportsLatest: Boolean get() = hosted.info.supportsLatest
    override val baseUrl: String? get() = hosted.info.baseUrl
    override val format: String get() = hosted.info.format

    override suspend fun getPopularManga(page: Int): MangasPage = hosted.popular(page).toMihon()

    override suspend fun getLatestUpdates(page: Int): MangasPage = hosted.latest(page).toMihon()

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage =
        hosted.search(query, page).toMihon()

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val seed = manga.toHosted()
        val details = if (fetchDetails) hosted.details(seed).toMihon(manga) else manga
        val list = if (fetchChapters) hosted.chapters(seed).map { it.toMihon() } else chapters
        return SMangaUpdate(details, list)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> =
        hosted.pages(HostedChapter(url = chapter.url, name = runCatching { chapter.name }.getOrDefault(""))).map { Page(it.index, it.url, it.imageUrl) }

    override suspend fun imageUrl(page: Page): String =
        hosted.imageUrl(HostedPage(page.index, page.url, page.imageUrl))

    private fun HostedMangaPage.toMihon() = MangasPage(mangas.map { it.toMihon(null) }, hasNextPage)
}

/**
 * A Shosetsu or IReader source as a Tsundoku-shaped Mihon source: `isNovelSource` with `fetchPageText`
 * ([app.yorin.extensionhost.NovelSources]). A novel's `url` is the source's path, a chapter's `url` its path,
 * a chapter has one page whose `url` is that path, and `fetchPageText` answers the chapter's HTML. The Dart side
 * (`MihonNovelPlugin`) reads them exactly like Tsundoku's, so Novels needs nothing new.
 */
class HostedNovelCatalogue(
    private val hosted: HostedNovelSource,
    override val client: OkHttpClient,
    override val headers: Headers,
) : CatalogueSource, HostedImages {

    override val id: Long get() = hosted.info.id
    override val name: String get() = hosted.info.name
    override val lang: String get() = hosted.info.lang
    override val supportsLatest: Boolean get() = false
    override val baseUrl: String? get() = hosted.info.baseUrl
    override val format: String get() = hosted.info.format

    @Suppress("unused")
    val isNovelSource: Boolean get() = true

    /** Ids the source was listed under before ([HostedNovelSource.legacyIds]): saved novels that name one still find it. */
    val legacyIds: List<Long> get() = hosted.legacyIds

    override suspend fun getPopularManga(page: Int): MangasPage = items(hosted.popular(page))

    override suspend fun getLatestUpdates(page: Int): MangasPage = MangasPage(emptyList(), false)

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage =
        items(hosted.search(query, page))

    private fun items(list: List<HostedNovelItem>) = MangasPage(
        list.map { item ->
            SManga.create().apply {
                url = item.path
                title = item.name
                thumbnail_url = item.cover
            }
        },
        list.isNotEmpty(),
    )

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        if (!fetchDetails && !fetchChapters) return SMangaUpdate(manga, chapters)
        val novel = hosted.details(manga.url)
        val details = if (fetchDetails) novel.toManga(manga) else manga
        // Novels list oldest first, Mihon newest first (the Dart side turns them round again).
        val list = if (fetchChapters) novel.chapters.reversed().map { chapter ->
            SChapter.create().apply {
                url = chapter.path
                name = chapter.name
                chapter_number = chapter.chapterNumber?.toFloat() ?: -1f
                date_upload = chapter.releaseTime?.let(::epochMillis) ?: 0L
            }
        } else chapters
        return SMangaUpdate(details, list)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))

    /** The chapter as HTML (the Tsundoku reader contract). */
    @Suppress("unused")
    suspend fun fetchPageText(page: Page): String = hosted.chapterText(page.url)

    override suspend fun imageUrl(page: Page): String = page.imageUrl ?: page.url

    private fun HostedNovel.toManga(seed: SManga) = SManga.create().apply {
        url = path
        title = name.ifEmpty { seed.title }
        thumbnail_url = cover ?: seed.thumbnail_url
        description = summary
        author = this@toManga.author
        artist = this@toManga.artist
        genre = this@toManga.genres
        status = when (this@toManga.status) {
            "Ongoing" -> SManga.ONGOING
            "Completed" -> SManga.COMPLETED
            "Licensed" -> SManga.LICENSED
            "Publishing Finished" -> SManga.PUBLISHING_FINISHED
            "Cancelled" -> SManga.CANCELLED
            "On Hiatus" -> SManga.ON_HIATUS
            else -> SManga.UNKNOWN
        }
        initialized = true
    }

    private fun epochMillis(text: String): Long? =
        text.toLongOrNull() ?: runCatching { Instant.parse(text).toEpochMilli() }.getOrNull()
}

private fun HostedManga.toMihon(seed: SManga?): SManga = SManga.create().apply {
    url = this@toMihon.url
    title = this@toMihon.title.ifEmpty { seed?.title.orEmpty() }
    artist = this@toMihon.artist
    author = this@toMihon.author
    description = this@toMihon.description
    genre = genres.joinToString(", ").ifEmpty { null }
    status = this@toMihon.status
    thumbnail_url = thumbnailUrl ?: seed?.thumbnail_url
    initialized = this@toMihon.initialized
}

private fun SManga.toHosted() = HostedManga(
    url = url,
    title = title,
    artist = artist,
    author = author,
    description = description,
    genres = genres,
    status = status,
    thumbnailUrl = thumbnail_url,
    initialized = initialized,
)

private fun HostedChapter.toMihon(): SChapter = SChapter.create().apply {
    url = this@toMihon.url
    name = this@toMihon.name
    date_upload = dateUpload
    chapter_number = chapterNumber
    scanlator = this@toMihon.scanlator
}
