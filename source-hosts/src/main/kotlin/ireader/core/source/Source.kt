package ireader.core.source

// Yorin's fresh declaration of the IReader extension API, written from IReader's published extension docs (names
// and signatures only, no IReader code). The app provides these classes to extensions at run time, as Mihon's app
// provides extensions-lib. Signatures are marked `confirm` in contracts/source-shims/README.md.

import io.ktor.client.HttpClient
import ireader.core.http.HttpClientsInterface
import ireader.core.prefs.PreferenceStore
import ireader.core.source.model.ChapterInfo
import ireader.core.source.model.Command
import ireader.core.source.model.CommandList
import ireader.core.source.model.FilterList
import ireader.core.source.model.Listing
import ireader.core.source.model.MangaInfo
import ireader.core.source.model.MangasPageInfo
import ireader.core.source.model.Page

interface Source {
    val id: Long
    val name: String
    val lang: String

    suspend fun getMangaDetails(manga: MangaInfo, commands: List<Command<*>>): MangaInfo
    suspend fun getChapterList(manga: MangaInfo, commands: List<Command<*>>): List<ChapterInfo>
    suspend fun getPageList(chapter: ChapterInfo, commands: List<Command<*>>): List<Page>
}

interface CatalogSource : Source {
    suspend fun getMangaList(sort: Listing?, page: Int): MangasPageInfo
    suspend fun getMangaList(filters: FilterList, page: Int): MangasPageInfo
    fun getListings(): List<Listing>
    fun getFilters(): FilterList
    fun getCommands(): CommandList
}

/** What the app hands every extension: HTTP clients (Ktor on the app's OkHttp) and the source's preferences. */
class Dependencies(val httpClients: HttpClientsInterface, val preferences: PreferenceStore)

abstract class HttpSource(protected val dependencies: Dependencies) : CatalogSource {
    abstract val baseUrl: String
    open val versionId: Int = 1
    open val client: HttpClient get() = dependencies.httpClients.default

    override fun getListings(): List<Listing> = emptyList()
    override fun getFilters(): FilterList = emptyList()
    override fun getCommands(): CommandList = emptyList()
}
