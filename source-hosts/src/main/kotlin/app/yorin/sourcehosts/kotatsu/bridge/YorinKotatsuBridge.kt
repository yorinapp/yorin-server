package app.yorin.sourcehosts.kotatsu.bridge

import app.yorin.sourcehosts.HostedChapter
import app.yorin.sourcehosts.HostedManga
import app.yorin.sourcehosts.HostedMangaPage
import app.yorin.sourcehosts.HostedMangaSource
import app.yorin.sourcehosts.HostedPage
import app.yorin.sourcehosts.HostedSourceException
import app.yorin.sourcehosts.HostedSourceInfo
import app.yorin.sourcehosts.MangaStatus
import app.yorin.sourcehosts.NotLoaded
import app.yorin.sourcehosts.SourceIds
import app.yorin.sourcehosts.kotatsu.KotatsuBridgeFactory
import app.yorin.sourcehosts.kotatsu.KotatsuEnvironment
import app.yorin.sourcehosts.kotatsu.KotatsuHost
import app.yorin.sourcehosts.kotatsu.KotatsuLoadResult
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.SortOrder
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Defined inside each JAR's loader by [KotatsuHost]; talks to the host only through the hosted models. */
class YorinKotatsuBridge : KotatsuBridgeFactory {

    override fun create(
        environment: KotatsuEnvironment,
        classNames: List<String>,
        classLoader: ClassLoader?,
    ): KotatsuLoadResult {
        val loader = classLoader ?: javaClass.classLoader
        val sources = ArrayList<HostedMangaSource>()
        val notLoaded = ArrayList<NotLoaded>()
        for (name in classNames) {
            val cls = runCatching { Class.forName(name, false, loader) }.getOrNull() ?: continue
            val about = cls.getAnnotation(MangaSourceParser::class.java) ?: continue
            if (!MangaParser::class.java.isAssignableFrom(cls)) {
                notLoaded += NotLoaded(about.title, "This Kotatsu entry is not a parser, so Yorin cannot open it")
                continue
            }
            if (about.type == ContentType.NOVEL) {
                notLoaded += NotLoaded(about.title, "Kotatsu novel parsers don't run in Yorin yet")
                continue
            }
            val constructor = cls.constructors.firstOrNull {
                it.parameterTypes.singleOrNull() == MangaLoaderContext::class.java
            }
            if (constructor == null) {
                notLoaded += NotLoaded(about.title, "This Kotatsu parser needs a newer Yorin")
                continue
            }
            val context = YorinMangaLoaderContext(environment)
            val parser = try {
                constructor.newInstance(context) as MangaParser
            } catch (e: Exception) {
                notLoaded += NotLoaded(about.title, "This Kotatsu parser failed to start: ${(e.cause ?: e).message}")
                continue
            }
            context.parser = parser
            sources += KotatsuMangaSource(parser, about.name, about.title, about.locale)
        }
        if (sources.isEmpty() && notLoaded.isEmpty()) factory(environment, loader, sources, notLoaded)
        return KotatsuLoadResult(sources, notLoaded)
    }
    /** A shrunk library has no annotations left: its `MangaParserSource` list and parser factory name the parsers. */
    private fun factory(
        environment: KotatsuEnvironment,
        loader: ClassLoader?,
        sources: MutableList<HostedMangaSource>,
        notLoaded: MutableList<NotLoaded>,
    ) {
        val enum = runCatching {
            Class.forName("org.koitharu.kotatsu.parsers.model.MangaParserSource", false, loader)
        }.getOrNull() ?: return
        val create = runCatching {
            Class.forName("org.koitharu.kotatsu.parsers.MangaParserFactoryKt", false, loader)
                .getMethod("newParser", enum, MangaLoaderContext::class.java)
        }.getOrNull() ?: return
        for (entry in enum.enumConstants.orEmpty()) {
            fun read(getter: String): Any? = runCatching { enum.getMethod(getter).invoke(entry) }.getOrNull()
            val name = (entry as Enum<*>).name
            val title = read("getTitle") as? String ?: name
            val type = read("getContentType")
            if (read("isBroken") == true || type == ContentType.NOVEL) continue
            val context = YorinMangaLoaderContext(environment)
            val parser = try {
                create.invoke(null, entry, context) as MangaParser
            } catch (e: Exception) {
                notLoaded += NotLoaded(title, "This Kotatsu parser failed to start: ${(e.cause ?: e).message}")
                continue
            }
            context.parser = parser
            sources += KotatsuMangaSource(parser, name, title, read("getLocale") as? String ?: "")
        }
    }
}

/** Yorin's `MangaLoaderContext`: the app's OkHttp client with the parser as its interceptor, settings and Base64. */
internal class YorinMangaLoaderContext(private val environment: KotatsuEnvironment) : MangaLoaderContext() {
    @Volatile var parser: MangaParser? = null

    override val httpClient: OkHttpClient by lazy {
        // First in the chain, so the app's own interceptors (and its network) see the parser's request.
        val parserStep = okhttp3.Interceptor { chain ->
            val request = chain.request()
            val withAgent = if (request.header("User-Agent") == null) {
                request.newBuilder().header("User-Agent", environment.userAgent).build()
            } else {
                request
            }
            val current = parser
            if (current == null) {
                chain.proceed(withAgent)
            } else {
                current.intercept(ProceedWith(chain, withAgent))
            }
        }
        environment.httpClient.newBuilder().apply { interceptors().add(0, parserStep) }.build()
    }

    override val cookieJar: CookieJar get() = environment.httpClient.cookieJar

    override suspend fun evaluateJs(script: String): String? = environment.evaluateJs(script)

    override fun getConfig(source: MangaSource): MangaSourceConfig = object : MangaSourceConfig {
        @Suppress("UNCHECKED_CAST")
        override fun <T> get(key: ConfigKey<T>): T =
            (environment.setting(source.name, key.key) as T?) ?: key.defaultValue
    }

    override fun getDefaultUserAgent(): String = environment.userAgent
    override fun encodeBase64(data: ByteArray): String = Base64.getEncoder().encodeToString(data)
    override fun decodeBase64(data: String): ByteArray = Base64.getDecoder().decode(data)
    override fun getPreferredLocales(): List<Locale> = environment.locales
}

/** A chain whose request is [request] (the one with the user agent), for the parser's own interceptor. */
private class ProceedWith(private val chain: okhttp3.Interceptor.Chain, private val request: okhttp3.Request) :
    okhttp3.Interceptor.Chain by chain {
    override fun request(): okhttp3.Request = request
}

internal class KotatsuMangaSource(
    private val parser: MangaParser,
    key: String,
    title: String,
    locale: String,
) : HostedMangaSource {

    private val orders = parser.availableSortOrders

    override val info = HostedSourceInfo(
        id = SourceIds.of(KotatsuHost.FORMAT, key),
        name = title,
        lang = locale.ifEmpty { "all" },
        format = KotatsuHost.FORMAT,
        section = "manga",
        supportsLatest = SortOrder.UPDATED in orders,
        supportsSearch = parser.filterCapabilities.isSearchSupported,
        baseUrl = "https://${parser.domain}",
    )

    private val mangas = ConcurrentHashMap<String, Manga>()
    private val chapters = ConcurrentHashMap<String, MangaChapter>()
    private val pages = ConcurrentHashMap<String, MangaPage>()
    private val pageSizes = ConcurrentHashMap<String, Int>()

    override suspend fun popular(page: Int) =
        list(orders.firstOrNull { it == SortOrder.POPULARITY } ?: orders.sorted().first(), MangaListFilter.EMPTY, page)

    override suspend fun latest(page: Int): HostedMangaPage {
        if (!info.supportsLatest) throw HostedSourceException("This source has no Latest list")
        return list(SortOrder.UPDATED, MangaListFilter.EMPTY, page)
    }

    override suspend fun search(query: String, page: Int): HostedMangaPage {
        if (!info.supportsSearch) throw HostedSourceException("This source has no search")
        val order =
            listOf(SortOrder.RELEVANCE, SortOrder.POPULARITY).firstOrNull { it in orders } ?: orders.sorted().first()
        return list(order, MangaListFilter(query = query.trim()), page)
    }

    /** Kotatsu pages by offset: page n starts after n - 1 times the size of the first page; empty is the end. */
    private suspend fun list(order: SortOrder, filter: MangaListFilter, page: Int): HostedMangaPage {
        val key = "$order\u0000${filter.query}"
        val offset = if (page <= 1) 0 else (pageSizes[key] ?: list(order, filter, 1).mangas.size) * (page - 1)
        val result = parser.getList(offset, order, filter)
        if (page <= 1) pageSizes[key] = result.size
        result.forEach { mangas[it.url] = it }
        return HostedMangaPage(result.map { it.toHosted(initialized = false) }, hasNextPage = result.isNotEmpty())
    }

    override suspend fun details(manga: HostedManga): HostedManga = detailed(manga).toHosted(initialized = true)

    override suspend fun chapters(manga: HostedManga): List<HostedChapter> =
        detailed(manga).chapters.orEmpty().asReversed().map { chapter ->
            chapters[chapter.url] = chapter
            HostedChapter(
                url = chapter.url,
                name = chapter.title?.takeIf(String::isNotBlank) ?: "Chapter ${number(chapter.number)}",
                dateUpload = chapter.uploadDate,
                chapterNumber = chapter.number,
                scanlator = chapter.scanlator,
            )
        }

    override suspend fun pages(chapter: HostedChapter): List<HostedPage> {
        val known = chapters[chapter.url] ?: MangaChapter(
            id = 0, title = chapter.name, number = chapter.chapterNumber, volume = 0, url = chapter.url,
            scanlator = chapter.scanlator, uploadDate = chapter.dateUpload, branch = null, source = parser.source,
        )
        return parser.getPages(known).mapIndexed { index, page ->
            pages[page.url] = page
            HostedPage(index, page.url, imageUrl = null)
        }
    }

    override suspend fun imageUrl(page: HostedPage): String =
        parser.getPageUrl(pages[page.url] ?: MangaPage(0, page.url, null, parser.source))

    private suspend fun detailed(manga: HostedManga): Manga {
        val known = mangas[manga.url] ?: Manga(
            id = 0, title = manga.title, altTitles = emptySet(), url = manga.url, publicUrl = "",
            rating = Manga.NO_RATING,
            contentRating = null, coverUrl = manga.thumbnailUrl, tags = emptySet(), state = null, authors = emptySet(),
            source = parser.source,
        )
        return parser.getDetails(known).also { mangas[it.url] = it }
    }

    private fun Manga.toHosted(initialized: Boolean) = HostedManga(
        url = url,
        title = title,
        author = authors.joinToString(", ").ifEmpty { null },
        description = description,
        genres = tags.map { it.title },
        status = when (state) {
            MangaState.ONGOING -> MangaStatus.ONGOING
            MangaState.FINISHED -> MangaStatus.COMPLETED
            MangaState.ABANDONED -> MangaStatus.CANCELLED
            MangaState.PAUSED -> MangaStatus.ON_HIATUS
            else -> MangaStatus.UNKNOWN
        },
        thumbnailUrl = largeCoverUrl ?: coverUrl,
        initialized = initialized,
    )

    private fun number(value: Float): String =
        if (value == value.toLong().toFloat()) value.toLong().toString() else value.toString()
}
