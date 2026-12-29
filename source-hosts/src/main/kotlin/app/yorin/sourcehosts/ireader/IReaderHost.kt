package app.yorin.sourcehosts.ireader

import app.yorin.sourcehosts.ExtensionClassLoader
import app.yorin.sourcehosts.HostedNovel
import app.yorin.sourcehosts.HostedNovelChapter
import app.yorin.sourcehosts.HostedNovelItem
import app.yorin.sourcehosts.HostedNovelSource
import app.yorin.sourcehosts.HostedSourceException
import app.yorin.sourcehosts.HostedSourceInfo
import app.yorin.sourcehosts.NotLoaded
import app.yorin.sourcehosts.NovelText
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import ireader.core.http.HttpClientsInterface
import ireader.core.prefs.PreferenceStore
import ireader.core.source.CatalogSource
import ireader.core.source.Dependencies
import ireader.core.source.HttpSource
import ireader.core.source.Source
import ireader.core.source.model.ChapterInfo
import ireader.core.source.model.Filter
import ireader.core.source.model.ImageUrl
import ireader.core.source.model.MangaInfo
import ireader.core.source.model.PageUrl
import ireader.core.source.model.Text
import okhttp3.OkHttpClient
import java.io.File

/** What the app gives IReader extensions. */
class IReaderEnvironment(
    val httpClient: OkHttpClient,
    /** The source's preference store, by source class name. */
    val preferences: (sourceClass: String) -> PreferenceStore = { MemoryPreferenceStore() },
)

class IReaderLoadResult(val sources: List<HostedNovelSource>, val notLoaded: List<NotLoaded>)

/**
 * IReader extensions (an APK on Android, its JAR on the JVM host) as Novels sources. The app provides the IReader
 * API (`ireader.core.*`, written fresh in this module), Ktor on the app's OkHttp client, and Ksoup.
 */
object IReaderHost {
    const val FORMAT = "ireader"
    private const val API_PACKAGE = "ireader.core."

    fun loadJar(
        jar: File,
        sourceClasses: List<String>,
        environment: IReaderEnvironment,
        parent: ClassLoader = IReaderHost::class.java.classLoader,
    ): IReaderLoadResult = load(
        ExtensionClassLoader(jar, parent, hostPrefixes = listOf(API_PACKAGE)),
        sourceClasses,
        environment,
    )

    /**
     * Creates the sources named in the extension's metadata ([sourceClasses], `confirm`) from [loader]; on Android
     * the loader is the extension APK's DexClassLoader with the app as parent.
     */
    fun load(loader: ClassLoader, sourceClasses: List<String>, environment: IReaderEnvironment): IReaderLoadResult {
        val ktor = HttpClient(OkHttp) { engine { preconfigured = environment.httpClient } }
        val clients = object : HttpClientsInterface {
            override val default = ktor
            override val cloudflareClient = ktor
        }
        val sources = ArrayList<HostedNovelSource>()
        val notLoaded = ArrayList<NotLoaded>()
        for (name in sourceClasses) {
            val label = name.substringAfterLast('.')
            val cls = runCatching { Class.forName(name, false, loader) }.getOrNull()
            if (cls == null || !Source::class.java.isAssignableFrom(cls)) {
                notLoaded += NotLoaded(label, "This IReader extension has no source $label, so Yorin cannot add it")
                continue
            }
            val source = try {
                val withDeps = cls.constructors.firstOrNull {
                    it.parameterTypes.singleOrNull() ==
                        Dependencies::class.java
                }
                (
                    withDeps?.newInstance(Dependencies(clients, environment.preferences(name)))
                        ?: cls.getConstructor().newInstance()
                    ) as Source
            } catch (e: Exception) {
                notLoaded += NotLoaded(label, "This IReader source failed to start: ${(e.cause ?: e).message}")
                continue
            }
            if (source !is CatalogSource) {
                notLoaded += NotLoaded(source.name, "This IReader source has no catalogue, so Yorin cannot list it")
                continue
            }
            sources += IReaderNovelSource(source)
        }
        return IReaderLoadResult(sources, notLoaded)
    }
}

internal class IReaderNovelSource(private val source: CatalogSource) : HostedNovelSource {

    override val info = HostedSourceInfo(
        id = source.id,
        name = source.name,
        lang = source.lang,
        format = IReaderHost.FORMAT,
        section = "novels",
        supportsLatest = false,
        supportsSearch = source.getFilters().any { it is Filter.Title },
        baseUrl = (source as? HttpSource)?.baseUrl,
    )

    override suspend fun popular(page: Int): List<HostedNovelItem> =
        source.getMangaList(source.getListings().firstOrNull(), page).mangas.map(::item)

    override suspend fun search(query: String, page: Int): List<HostedNovelItem> {
        if (!info.supportsSearch) throw HostedSourceException("This source has no search")
        val title = Filter.Title().apply { value = query.trim() }
        return source.getMangaList(listOf(title), page).mangas.map(::item)
    }

    override suspend fun details(path: String): HostedNovel {
        val novel = source.getMangaDetails(MangaInfo(key = path, title = ""), emptyList())
        val chapters = source.getChapterList(novel.copy(key = path), emptyList())
        return HostedNovel(
            path = path,
            name = novel.title,
            cover = novel.cover.ifEmpty { null },
            genres = novel.genres.joinToString(", ").ifEmpty { null },
            summary = novel.description.ifEmpty { null },
            author = novel.author.ifEmpty { null },
            artist = novel.artist.ifEmpty { null },
            status = NovelText.statusWord(novel.status.toInt()),
            chapters = chapters.map {
                HostedNovelChapter(
                    name = it.name,
                    path = it.key,
                    releaseTime = null,
                    chapterNumber = it.number.takeIf { n -> n >= 0 }?.toDouble(),
                )
            },
        )
    }

    override suspend fun chapterText(path: String): String {
        val pages = source.getPageList(ChapterInfo(key = path, name = ""), emptyList())
        if (pages.any { it is ImageUrl || it is PageUrl } && pages.none { it is Text }) {
            throw HostedSourceException("This chapter is pictures, which IReader sources can't show in Yorin yet")
        }
        return NovelText.paragraphsToHtml(pages.filterIsInstance<Text>().map { it.text })
    }

    private fun item(info: MangaInfo) = HostedNovelItem(info.title, info.key, info.cover.ifEmpty { null })
}

class MemoryPreferenceStore : PreferenceStore {
    private val values = HashMap<String, Any>()
    override fun getString(key: String, defaultValue: String) = values[key] as? String ?: defaultValue
    override fun getInt(key: String, defaultValue: Int) = values[key] as? Int ?: defaultValue
    override fun getBoolean(key: String, defaultValue: Boolean) = values[key] as? Boolean ?: defaultValue
    override fun putString(key: String, value: String) {
        values[key] = value
    }
}
