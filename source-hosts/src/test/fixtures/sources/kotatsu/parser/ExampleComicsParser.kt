package app.yorin.tests.kotatsu

// An example Kotatsu-style parser written by Yorin for the tests, against Kotatsu's parser API v2 (the contract
// in source-hosts/src/main/kotlin/org/koitharu). Not a real parser: kotatsu.example.test is answered from ../pages (cases.json `routes`).

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.MangaParserAuthProvider
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Favicons
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterCapabilities
import org.koitharu.kotatsu.parsers.model.MangaListFilterOptions
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.ParserMangaSource
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.model.search.MangaSearchQuery
import org.koitharu.kotatsu.parsers.model.search.MangaSearchQueryCapabilities
import java.net.URLEncoder

object ExampleComicsSource : ParserMangaSource("EXAMPLE_COMICS", "Example Comics", "en", ContentType.COMICS, false)

@OptIn(org.koitharu.kotatsu.parsers.InternalParsersApi::class)
@MangaSourceParser("EXAMPLE_COMICS", "Example Comics", "en")
class ExampleComicsParser(private val context: MangaLoaderContext) : MangaParser {
    override val source: ParserMangaSource = ExampleComicsSource
    override val availableSortOrders = setOf(SortOrder.POPULARITY, SortOrder.UPDATED, SortOrder.RELEVANCE)
    override val filterCapabilities = MangaListFilterCapabilities(isSearchSupported = true)

    @Deprecated("Too complex. Use filterCapabilities instead")
    override val searchQueryCapabilities = MangaSearchQueryCapabilities()
    override val configKeyDomain = ConfigKey.Domain("kotatsu.example.test")
    override val authorizationProvider: MangaParserAuthProvider? = null
    override val config: MangaSourceConfig get() = context.getConfig(source)
    override val domain: String get() = config[configKeyDomain]

    @Deprecated("Too complex. Use getList with filter instead")
    override suspend fun getList(query: MangaSearchQuery): List<Manga> = emptyList()
    override suspend fun getFavicons(): Favicons = Favicons.EMPTY
    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        keys += configKeyDomain
    }
    override suspend fun getRelatedManga(seed: Manga): List<Manga> = emptyList()
    override fun intercept(chain: okhttp3.Interceptor.Chain): okhttp3.Response = chain.proceed(chain.request())

    override fun getRequestHeaders(): Headers = Headers.Builder().add("Referer", "https://$domain/").build()

    private suspend fun page(path: String): Document = withContext(Dispatchers.IO) {
        val url = "https://$domain$path"
        context.httpClient.newCall(Request.Builder().url(url).headers(getRequestHeaders()).build()).execute().use {
            check(it.isSuccessful) { "HTTP ${it.code}" }
            Jsoup.parse(it.body.string(), url)
        }
    }

    override suspend fun getList(offset: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val doc = when {
            !filter.query.isNullOrEmpty() ->
                page("/search?q=${URLEncoder.encode(filter.query, "UTF-8").replace("+", "%20")}&offset=$offset")
            order == SortOrder.UPDATED -> page("/list?sort=updated&offset=$offset")
            else -> page("/list?sort=popular&offset=$offset")
        }
        return doc.select("div.entry").map { e ->
            val link = e.selectFirst("a")!!
            Manga(
                id = link.attr("href").hashCode().toLong(),
                title = link.text(),
                altTitles = emptySet(),
                url = link.attr("href"),
                publicUrl = link.absUrl("href"),
                rating = -1f,
                contentRating = ContentRating.SAFE,
                coverUrl = e.selectFirst("img")?.absUrl("src"),
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                source = source,
            )
        }
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val doc = page(manga.url)
        return manga.copy(
            title = doc.selectFirst("h1")!!.text(),
            description = doc.selectFirst("p.summary")?.text(),
            authors = doc.select("span.author").map { it.text() }.toSet(),
            tags = doc.select("a.tag").map { MangaTag(it.text(), it.attr("data-key"), source) }.toCollection(LinkedHashSet()),
            state = when (doc.selectFirst("span.state")?.text()) {
                "ongoing" -> MangaState.ONGOING
                "finished" -> MangaState.FINISHED
                else -> null
            },
            largeCoverUrl = doc.selectFirst("img.cover")?.absUrl("src"),
            chapters = doc.select("li.chapter").map { li ->
                val a = li.selectFirst("a")!!
                MangaChapter(
                    id = a.attr("href").hashCode().toLong(),
                    title = a.text().ifEmpty { null },
                    number = li.attr("data-number").toFloat(),
                    volume = 0,
                    url = a.attr("href"),
                    scanlator = li.attr("data-group").ifEmpty { null },
                    uploadDate = li.attr("data-date").toLong(),
                    branch = null,
                    source = source,
                )
            },
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> =
        page(chapter.url).select("div.page").map { MangaPage(it.attr("data-page").hashCode().toLong(), it.attr("data-page"), null, source) }

    override suspend fun getPageUrl(page: MangaPage): String = page(page.url).selectFirst("img#image")!!.absUrl("src")

    override suspend fun getFilterOptions() = MangaListFilterOptions()
}
