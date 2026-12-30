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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.ParsersBundle
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.bitmap.Rect
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.SortOrder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO

/**
 * Defined inside each JAR's loader by [KotatsuHost]; talks to the host only through the hosted models.
 *
 * Kotatsu's forks change a few members of the parser API (the type `MangaParser.source` returns, `evaluateJs`'s
 * arguments, how a library lists its parsers), so the bridge reaches those by reflection and links directly only
 * against members every current fork has the same.
 */
class YorinKotatsuBridge : KotatsuBridgeFactory {

    override fun create(
        environment: KotatsuEnvironment,
        classNames: List<String>,
        classLoader: ClassLoader?,
    ): KotatsuLoadResult {
        val loader = classLoader ?: javaClass.classLoader
        val sources = ArrayList<HostedMangaSource>()
        val notLoaded = ArrayList<NotLoaded>()
        // A parsers library names its parsers: a v2 bundle by ParsersBundleImpl, older ones by MangaParserSource.
        if (!bundle(environment, loader, sources, notLoaded)) factory(environment, loader, sources, notLoaded)
        if (sources.isEmpty() && notLoaded.isEmpty()) annotated(environment, classNames, loader, sources, notLoaded)
        return KotatsuLoadResult(sources, notLoaded)
    }

    /** Parser classes marked with `@MangaSourceParser`, as a JAR of the user's own parsers has them. */
    private fun annotated(
        environment: KotatsuEnvironment,
        classNames: List<String>,
        loader: ClassLoader?,
        sources: MutableList<HostedMangaSource>,
        notLoaded: MutableList<NotLoaded>,
    ) {
        for (name in classNames) {
            val cls = runCatching { Class.forName(name, false, loader) }.getOrNull() ?: continue
            val about = runCatching { cls.getAnnotation(MangaSourceParser::class.java) }.getOrNull() ?: continue
            if (!MangaParser::class.java.isAssignableFrom(cls)) {
                notLoaded += NotLoaded(about.title, "This Kotatsu entry is not a parser, so Yorin cannot open it")
                continue
            }
            if (about.type.name == "NOVEL") {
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
            start(environment, about.name, about.title, about.locale, sources, notLoaded) { context ->
                constructor.newInstance(context) as MangaParser
            }
        }
    }

    /** A v2 parsers bundle (`core.ParsersBundleImpl`): its sources, and its `newParser`. */
    private fun bundle(
        environment: KotatsuEnvironment,
        loader: ClassLoader?,
        sources: MutableList<HostedMangaSource>,
        notLoaded: MutableList<NotLoaded>,
    ): Boolean {
        val impl = runCatching { Class.forName(BUNDLE_CLASS, true, loader) }.getOrNull() ?: return false
        val bundle = runCatching { impl.getField("INSTANCE").get(null) }.getOrNull() ?: return false
        val list = runCatching { impl.getMethod("getSources").invoke(bundle) as List<*> }.getOrNull() ?: return false
        val create = impl.methods.firstOrNull { it.name == "newParser" && it.parameterCount == 2 } ?: return false
        for (entry in list) {
            if (entry == null) continue
            each(environment, entry, sources, notLoaded, bundle) { context -> create.invoke(bundle, entry, context) }
        }
        return true
    }

    /** A library without a bundle: its `MangaParserSource` list and `MangaParserFactoryKt.newParser`. */
    private fun factory(
        environment: KotatsuEnvironment,
        loader: ClassLoader?,
        sources: MutableList<HostedMangaSource>,
        notLoaded: MutableList<NotLoaded>,
    ) {
        val enum = runCatching { Class.forName("$API.model.MangaParserSource", false, loader) }.getOrNull() ?: return
        val create = runCatching { Class.forName("$API.MangaParserFactoryKt", false, loader) }.getOrNull()
            ?.methods?.firstOrNull { it.name == "newParser" && it.parameterCount == 2 && it.parameterTypes[0] == enum }
            ?: return
        for (entry in enum.enumConstants.orEmpty()) {
            each(environment, entry, sources, notLoaded, null) { context -> create.invoke(null, entry, context) }
        }
    }

    private fun each(
        environment: KotatsuEnvironment,
        entry: Any,
        sources: MutableList<HostedMangaSource>,
        notLoaded: MutableList<NotLoaded>,
        bundle: Any?,
        create: (MangaLoaderContext) -> Any?,
    ) {
        val name = read(entry, "getName") as? String ?: entry.toString()
        val title = read(entry, "getTitle") as? String ?: name
        val type = read(entry, "getContentType")?.toString()
        if (read(entry, "isBroken") == true || type == "NOVEL") return
        start(environment, name, title, read(entry, "getLocale") as? String ?: "", sources, notLoaded, bundle) {
            create(it) as MangaParser
        }
    }

    private fun start(
        environment: KotatsuEnvironment,
        key: String,
        title: String,
        locale: String,
        sources: MutableList<HostedMangaSource>,
        notLoaded: MutableList<NotLoaded>,
        bundle: Any? = null,
        create: (MangaLoaderContext) -> MangaParser,
    ) {
        val context = YorinMangaLoaderContext(environment, bundle)
        val parser = try {
            create(context)
        } catch (e: Throwable) {
            val cause = if (e is java.lang.reflect.InvocationTargetException) e.cause ?: e else e
            if (cause is VirtualMachineError) throw cause
            notLoaded += NotLoaded(title, "This Kotatsu parser failed to start: ${cause.message ?: cause.javaClass.name}")
            return
        }
        context.parser = parser
        sources += KotatsuMangaSource(parser, key, title, locale)
    }

    private companion object {
        const val API = "org.koitharu.kotatsu.parsers"
        const val BUNDLE_CLASS = "$API.core.ParsersBundleImpl"
    }
}

/** A getter's value, or null when [target] has no such getter. */
internal fun read(target: Any, getter: String): Any? =
    runCatching { target.javaClass.getMethod(getter).invoke(target) }.getOrNull()

/**
 * Yorin's `MangaLoaderContext`: the app's OkHttp client with the parser as its interceptor, settings, JS, Base64
 * and images. [bundle] is the library's parsers bundle, for a parser that opens another source of its library.
 */
internal class YorinMangaLoaderContext(
    private val environment: KotatsuEnvironment,
    private val bundle: Any?,
) : MangaLoaderContext() {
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

    override val parsers: ParsersBundle
        get() = bundle as? ParsersBundle ?: throw UnsupportedOperationException("This Kotatsu library has no bundle")

    @Deprecated("Provide a base url")
    override suspend fun evaluateJs(script: String): String? = environment.evaluateJs(script)

    override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? =
        environment.evaluateJs(script)

    /** The two-argument form some forks declare instead. */
    suspend fun evaluateJs(baseUrl: String, script: String): String? = environment.evaluateJs(script)

    override fun getConfig(source: MangaSource): MangaSourceConfig = object : MangaSourceConfig {
        @Suppress("UNCHECKED_CAST")
        override fun <T> get(key: ConfigKey<T>): T =
            (environment.setting(source.name, key.key) as T?) ?: key.defaultValue
    }

    override fun getDefaultUserAgent(): String = environment.userAgent
    override fun encodeBase64(data: ByteArray): String = Base64.getEncoder().encodeToString(data)
    override fun decodeBase64(data: String): ByteArray = Base64.getDecoder().decode(data)
    override fun getPreferredLocales(): List<Locale> = environment.locales

    override fun redrawImageResponse(response: Response, redraw: (image: Bitmap) -> Bitmap): Response {
        val body = response.body
        val image = body.byteStream().use { ImageIO.read(it) } ?: return response
        val result = redraw(ImageBitmap(image)) as ImageBitmap
        val out = ByteArrayOutputStream()
        ImageIO.write(result.image, "png", out)
        return response.newBuilder()
            .body(out.toByteArray().toResponseBody("image/png".toMediaType()))
            .removeHeader("Content-Length")
            .header("Content-Type", "image/png")
            .build()
    }

    override fun createBitmap(width: Int, height: Int): Bitmap =
        ImageBitmap(BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB))
}

/** Kotatsu's `Bitmap` on a Java image, for parsers that put scrambled pages back together. */
internal class ImageBitmap(val image: BufferedImage) : Bitmap {
    override val width: Int get() = image.width
    override val height: Int get() = image.height

    override fun drawBitmap(sourceBitmap: Bitmap, src: Rect, dst: Rect) {
        val from = (sourceBitmap as ImageBitmap).image
        val g = image.createGraphics()
        try {
            g.drawImage(from, dst.left, dst.top, dst.right, dst.bottom, src.left, src.top, src.right, src.bottom, null)
        } finally {
            g.dispose()
        }
    }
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

    /** The parser's source; its type differs between Kotatsu's forks, all of them a MangaSource. */
    private val source = read(parser, "getSource") as MangaSource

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
            scanlator = chapter.scanlator, uploadDate = chapter.dateUpload, branch = null, source = source,
        )
        return parser.getPages(known).mapIndexed { index, page ->
            pages[page.url] = page
            HostedPage(index, page.url, imageUrl = null)
        }
    }

    override suspend fun imageUrl(page: HostedPage): String =
        parser.getPageUrl(pages[page.url] ?: MangaPage(0, page.url, null, source))

    private suspend fun detailed(manga: HostedManga): Manga {
        val known = mangas[manga.url] ?: Manga(
            id = 0, title = manga.title, altTitles = emptySet(), url = manga.url, publicUrl = "",
            rating = -1f,
            contentRating = null, coverUrl = manga.thumbnailUrl, tags = emptySet(), state = null, authors = emptySet(),
            source = source,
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
