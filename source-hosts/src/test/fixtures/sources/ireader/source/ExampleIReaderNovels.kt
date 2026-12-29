package app.yorin.tests.ireader

// An example IReader-style source written by Yorin for the tests, against the host's fresh declaration of the
// IReader API (Ktor for HTTP, Ksoup for HTML). Not a real extension: ireader.example.test is answered from ../pages.

import com.fleeksoft.ksoup.Ksoup
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import ireader.core.source.Dependencies
import ireader.core.source.HttpSource
import ireader.core.source.model.ChapterInfo
import ireader.core.source.model.Command
import ireader.core.source.model.Filter
import ireader.core.source.model.FilterList
import ireader.core.source.model.Listing
import ireader.core.source.model.MangaInfo
import ireader.core.source.model.MangasPageInfo
import ireader.core.source.model.Page
import ireader.core.source.model.Text

class LatestListing : Listing("Latest")

class ExampleIReaderNovels(deps: Dependencies) : HttpSource(deps) {
    override val id = 5311770000000000001L
    override val name = "Example IReader Novels"
    override val lang = "en"
    override val baseUrl = "https://ireader.example.test"

    override fun getListings(): List<Listing> = listOf(LatestListing())
    override fun getFilters(): FilterList = listOf(Filter.Title())

    private suspend fun html(path: String) = Ksoup.parse(client.get(baseUrl + path).bodyAsText(), baseUrl)

    private fun list(doc: com.fleeksoft.ksoup.nodes.Document) = MangasPageInfo(
        mangas = doc.select("div.book").map { e ->
            val a = e.selectFirst("a")!!
            MangaInfo(key = a.attr("href"), title = a.text(), cover = e.selectFirst("img")?.absUrl("src").orEmpty())
        },
        hasNextPage = doc.selectFirst("a.next") != null,
    )

    override suspend fun getMangaList(sort: Listing?, page: Int) = list(html("/latest?page=$page"))

    override suspend fun getMangaList(filters: FilterList, page: Int): MangasPageInfo {
        val query = filters.filterIsInstance<Filter.Title>().firstOrNull()?.value.orEmpty()
        return list(html("/search?keyword=${query.replace(" ", "+")}&page=$page"))
    }

    override suspend fun getMangaDetails(manga: MangaInfo, commands: List<Command<*>>): MangaInfo {
        val doc = html(manga.key)
        return manga.copy(
            title = doc.selectFirst("h1")!!.text(),
            author = doc.selectFirst("span.author")?.text().orEmpty(),
            description = doc.select("div.summary p").joinToString("\n") { it.text() },
            genres = doc.select("a.genre").map { it.text() },
            status = if (doc.selectFirst("span.status")?.text() == "Ongoing") MangaInfo.ONGOING else MangaInfo.UNKNOWN,
            cover = doc.selectFirst("img.cover")?.absUrl("src").orEmpty(),
        )
    }

    override suspend fun getChapterList(manga: MangaInfo, commands: List<Command<*>>): List<ChapterInfo> =
        html(manga.key).select("li.chapter a").mapIndexed { i, a ->
            ChapterInfo(key = a.attr("href"), name = a.text(), number = (i + 1).toFloat())
        }

    override suspend fun getPageList(chapter: ChapterInfo, commands: List<Command<*>>): List<Page> =
        html(chapter.key).select("div.text p").map { Text(it.text()) }
}
