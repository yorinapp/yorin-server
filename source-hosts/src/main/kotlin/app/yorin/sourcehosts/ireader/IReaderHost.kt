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
import app.yorin.sourcehosts.SourceIds
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.gson.gson
import ireader.core.http.BrowserEngine
import ireader.core.http.HttpClients
import ireader.core.http.HttpClientsInterface
import ireader.core.prefs.Preference
import ireader.core.prefs.PreferenceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.SerializersModule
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
 * API (`ireader.core.*`, IReader's source-api 1.4.0 adapted in this module: `SourceFactory`, `ParsedHttpSource`,
 * the models), Ktor on the app's OkHttp client, and jsoup.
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
        // As IReader's app: Ktor on the app's client (its cookie jar keeps the cookies), JSON bodies through Gson.
        val ktor = HttpClient(OkHttp) {
            engine { preconfigured = environment.httpClient }
            install(ContentNegotiation) { gson() }
        }
        val clients: HttpClientsInterface = HttpClients(ktor, ktor, BrowserEngine(environment.httpClient))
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
                val cause = e.cause ?: e
                if (System.getProperty("yorin.debugSources") == "true") cause.printStackTrace()
                notLoaded += NotLoaded(label, "This IReader source failed to start: ${cause.message ?: cause.javaClass.name}")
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

    // Namespaced: IReader's own id is Mihon's formula, so it would equal a Tsundoku source's for the same site.
    override val info = HostedSourceInfo(
        id = SourceIds.of(IReaderHost.FORMAT, source.id.toString()),
        name = source.name,
        lang = source.lang,
        format = IReaderHost.FORMAT,
        section = "novels",
        supportsLatest = false,
        supportsSearch = source.getFilters().any { it is Filter.Title },
        baseUrl = (source as? HttpSource)?.baseUrl,
    )

    override val legacyIds: List<Long> = listOf(source.id)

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

/** IReader preferences kept in memory. */
class MemoryPreferenceStore : StringPreferenceStore(HashMap(), {})

/**
 * IReader's `PreferenceStore` over string values (each type written as text, objects by their serializer);
 * [save] is called with every value after each change.
 */
open class StringPreferenceStore(
    private val values: MutableMap<String, String>,
    private val save: (Map<String, String>) -> Unit,
) : PreferenceStore {
    private val changes = MutableSharedFlow<String>(extraBufferCapacity = 16)

    override fun getString(key: String, defaultValue: String): Preference<String> = pref(key, defaultValue, { it }, { it })
    override fun getLong(key: String, defaultValue: Long): Preference<Long> =
        pref(key, defaultValue, Long::toString) { it.toLongOrNull() ?: defaultValue }
    override fun getInt(key: String, defaultValue: Int): Preference<Int> =
        pref(key, defaultValue, Int::toString) { it.toIntOrNull() ?: defaultValue }
    override fun getFloat(key: String, defaultValue: Float): Preference<Float> =
        pref(key, defaultValue, Float::toString) { it.toFloatOrNull() ?: defaultValue }
    override fun getBoolean(key: String, defaultValue: Boolean): Preference<Boolean> =
        pref(key, defaultValue, Boolean::toString) { it.toBooleanStrictOrNull() ?: defaultValue }
    override fun getStringSet(key: String, defaultValue: Set<String>): Preference<Set<String>> =
        pref(key, defaultValue, { Json.encodeToString(SetSerializer(String.serializer()), it) }) {
            runCatching { Json.decodeFromString(SetSerializer(String.serializer()), it) }.getOrDefault(defaultValue)
        }
    override fun <T> getObject(
        key: String,
        defaultValue: T,
        serializer: (T) -> String,
        deserializer: (String) -> T,
    ): Preference<T> = pref(key, defaultValue, serializer, deserializer)
    override fun <T> getJsonObject(
        key: String,
        defaultValue: T,
        serializer: KSerializer<T>,
        serializersModule: SerializersModule,
    ): Preference<T> {
        val json = Json { this.serializersModule = serializersModule; ignoreUnknownKeys = true }
        return pref(key, defaultValue, { json.encodeToString(serializer, it) }) {
            runCatching { json.decodeFromString(serializer, it) }.getOrDefault(defaultValue)
        }
    }

    private fun <T> pref(key: String, default: T, write: (T) -> String, read: (String) -> T) = object : Preference<T> {
        override fun key() = key
        override fun get(): T = synchronized(values) { values[key] }?.let(read) ?: default
        override fun set(value: T) = update { values[key] = write(value) }
        override fun isSet() = synchronized(values) { key in values }
        override fun delete() = update { values.remove(key) }
        override fun defaultValue() = default
        override fun changes(): Flow<T> = changes.filter { it == key }.map { get() }
        override fun stateIn(scope: CoroutineScope): StateFlow<T> = changes().stateIn(scope, SharingStarted.Eagerly, get())

        private fun update(change: () -> Unit) {
            val snapshot = synchronized(values) {
                change()
                HashMap(values)
            }
            save(snapshot)
            changes.tryEmit(key)
        }
    }
}
