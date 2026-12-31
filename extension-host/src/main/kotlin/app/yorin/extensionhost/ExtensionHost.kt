package app.yorin.extensionhost

import android.app.Application
import app.yorin.extensionhost.hosted.HostedImages
import app.yorin.extensionhost.hosted.HostedNovelCatalogue
import app.yorin.extensionhost.hosted.HostedSettingsSource
import app.yorin.extensionhost.hosted.HostedSources
import app.yorin.server.android.JvmContext
import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.AnimeSourceFactory
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.IOException
import java.net.URLClassLoader
import java.util.Base64
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Runs Mihon (manga) and Aniyomi (anime) extensions: one entry point, [call], taking and returning JSON, the same on
 * Yorin Server and on the iPhone runtime. Both kinds install, check and load the same way, each in its own class
 * loader; the APK's feature says which kind it is ([ApkInfo.family]).
 *
 * Every answer is `{"result": ...}` or `{"error": {"code": ..., "message": ...}}`. Methods and their arguments:
 * - `repo` `{url}`: the repository at [url] (`repo.json`, `index.min.json`, or a store index in JSON or protobuf,
 *   `index_v2`; following redirects, at most 5, never https to http) as `{store, extensions}`.
 * - `install` `{apkUrl, signingKeys?, trustedExtensions?, allowedContentWarnings?, pkgName?}`: downloads, checks
 *   (signer, lib version, content warning; [ExtensionSupport]), converts and loads; the extension with its sources.
 *   A refused APK answers with the support check's reason code (`unsigned`, `untrusted`, ...).
 * - `installed` `{}`, `uninstall` `{pkgName}`.
 * - `sources` `{}`: every loaded source.
 * - `popular`, `latest` `{source, page}`; `search` `{source, page, query, filters?}`: `{mangas, hasNextPage}`.
 * - `filters` `{source}`: the source's filters as [FilterJson]; `search` takes them back as `filters`.
 * - `details` `{source, manga}`, `chapters` `{source, manga}`, `pages` `{source, chapter}`.
 * - `image` `{source, page}`: the page's image through the source's client, `{imageUrl, contentType, data}` (base64).
 * - `cover` `{source, url}`: a cover as Mihon loads it, `GET url` with the source's headers through its client; the
 *   same answer as `image`.
 * - `preferences` `{source, set?}`: the source's settings, after setting the values in `set` (`{key: value}`);
 *   manga and anime sources alike.
 *
 * Anime (Aniyomi extensions, lib 14, 16 and 17), the same shapes with anime and episodes:
 * - `anime.popular`, `anime.latest` `{source, page}`; `anime.search` `{source, page, query, filters?}`:
 *   `{animes, hasNextPage}`. `anime.filters` `{source}`: the filters as [AnimeFilterJson] (the form of [FilterJson]).
 * - `anime.details` `{source, anime}`, `anime.episodes` `{source, anime}`.
 * - `anime.videos` `{source, episode}`: `[{url, quality, headers, subtitles, audio, ...}]`, in the extension's
 *   preferred order: lib 14's videos of the episode (with `videoUrlParse` for those without a stream address) or
 *   lib 16's hosters and their videos (with `resolveVideo`), then `sort()` / `sortVideos()`.
 *
 * `repo` and `installed` say each extension's `family` (`manga` or `anime`), `sources` each source's.
 *
 * Novels (yorinapp/yorin docs/sources-everywhere.md, contracts/source-shims/README.md):
 * - Tsundoku sources (Mihon extensions whose sources have `isNovelSource` and `fetchPageText`, [NovelSources]) are
 *   listed by `sources` with `"novel": true`; one that says it is a novel source but has no `fetchPageText` is left out
 *   (`installed` lists it under the extension's `notLoaded`). `pageText` `{source, page: {index, url, imageUrl}}`:
 *   `{text}`, the page's text as the source answers it (HTML or plain text).
 * - Kotatsu parser files, Shosetsu Lua extensions and IReader extensions ([HostedSources], the `source-hosts`
 *   module): `hosted.repo` and `hosted.install` read their repositories and install them; they are then extensions of
 *   this host (`installed`, `uninstall`, with a `format`), Kotatsu parsers manga sources answering the manga calls
 *   (and `preferences`: domain, user agent, show suspicious), Shosetsu and IReader sources novel sources as Tsundoku's
 *   (`popular`, `search`, `details`, `chapters`, `pages`, `pageText`). `hosted.notLoaded` `{}`: the files that did not
 *   load, each with its reason in words.
 *
 * The network, as the apps' resilience steps need it:
 * - `cookies` `{url, set?}`: the cookies the host sends to [url], after saving `set` (a `Cookie` header's
 *   `name=value; …`, or `[{name, value, domain?, path?, expiresAt?, secure?, httpOnly?}]`): the apps hand over what
 *   their WebView's Cloudflare step got. `{cookies: [{name, value, domain, path, expiresAt}]}`.
 * - `userAgent` `{set?}`: the user agent the host's client sends, after setting it (empty: back to the default);
 *   a Cloudflare clearance holds only for the user agent that got it. `{userAgent}`.
 * - An `error` answer after a failed HTTP answer has `http`: `{status, url, headers (server, content-type, location,
 *   retry-after, cf-*, …; cookie values left out), snippet (at most 2 KB of the body), cloudflare}` ([HttpFailures]).
 *
 * Source ids are strings (they exceed 2^53). The host keeps APKs, converted jars and preferences under [dataDir],
 * and with [persistCookies] the extensions' persistent cookies in `<dataDir>/cookies.json` (Yorin Server; the iPhone
 * runtime keeps them in memory).
 */
class ExtensionHost @JvmOverloads constructor(
    private val dataDir: File,
    private val http: HostHttp,
    private val converter: DexConverter = Dex2JarConverter(),
    userAgent: String = HostInfo.DEFAULT_USER_AGENT,
    persistCookies: Boolean = false,
) {
    /** The app's Json (Mihon's AppModule), also what extensions get from Injekt. */
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }
    private val application = Application().also { it.attach(JvmContext(File(dataDir, "android"))) }
    /** The `userAgent` call's value, else the host's default. */
    @Volatile
    private var userAgentOverride: String? = null
    val network = NetworkHelper(http, { userAgentOverride ?: userAgent }, if (persistCookies) File(dataDir, "cookies.json") else null)

    /** Kotatsu, Shosetsu and IReader extensions (`hosted.*`). */
    private val hosted = HostedSources(dataDir, network, converter)

    private val apksDir = File(dataDir, "apks")
    private val jarsDir = File(dataDir, "jars")
    private val stateFile = File(dataDir, "installed.json")

    private class Loaded(
        val record: InstalledRecord,
        val sources: List<Source>,
        val animeSources: List<AnimeSource>,
        val loader: URLClassLoader,
    )

    private val loaded = LinkedHashMap<String, Loaded>()
    private var loadErrors = LinkedHashMap<String, String>()
    private var started = false

    init {
        HostServices.install(application, network, json)
    }

    class HostException(val code: String, message: String) : Exception(message)

    /** Runs [method] with the JSON object [args]; never throws. */
    fun call(method: String, args: String): String {
        val started = System.nanoTime()
        val answer = try {
            val obj = if (args.isBlank()) JsonObject(emptyMap()) else json.parseToJsonElement(args) as? JsonObject
                ?: throw HostException("badRequest", "arguments must be a JSON object")
            buildJsonObject { put("result", dispatch(method, obj)) }
        } catch (e: HostException) {
            error(e.code, e.message, failure(e, started, null))
        } catch (e: HttpException) {
            error("http", "HTTP ${e.code}", failure(e, started, e.code))
        } catch (e: IOException) {
            error("network", e.message ?: e.javaClass.simpleName, failure(e, started, null))
        } catch (e: kotlinx.serialization.SerializationException) {
            error("badRequest", e.message)
        } catch (e: Throwable) {
            error("failed", "${e.javaClass.simpleName}: ${e.message}", failure(e, started, null))
        }
        return answer.toString()
    }

    /**
     * The failed HTTP answer behind [e], if one was recorded during this call: the status [e] names (an
     * [HttpException]'s code, "HTTP 403" in a message), else the newest when [e] is about HTTP at all.
     */
    private fun failure(e: Throwable, started: Long, status: Int?): HttpFailures.Failure? {
        val named = status ?: HttpFailures.statusIn(e)
        val cloudflare = generateSequence(e) { it.cause }.any { it.message.orEmpty().contains("Cloudflare") }
        if (named == null && !cloudflare) return null
        return HttpFailures.since(started, named)?.takeIf { named == null || it.status == named }
    }

    private fun error(code: String, message: String?, failure: HttpFailures.Failure? = null) = buildJsonObject {
        put("error", buildJsonObject {
            put("code", code)
            put("message", message ?: code)
            failure?.let { put("http", HttpFailures.json(it)) }
        })
    }

    private fun dispatch(method: String, args: JsonObject): JsonElement = when (method) {
        "repo" -> repo(args.string("url"))
        "install" -> install(args)
        "installed" -> synchronized(this) {
            start()
            val hidden = shadowed()
            JsonArray(loaded.values.map { extensionJson(it, hidden) } + hosted.installed().map { hosted.extension(it, hidden) })
        }
        "uninstall" -> args.string("pkgName").let { pkg ->
            if (hosted.owns(pkg)) {
                if (!hosted.uninstall(pkg)) throw HostException("notInstalled", "$pkg is not installed")
                JsonPrimitive(true)
            } else {
                uninstall(pkg)
            }
        }
        "sources" -> synchronized(this) {
            start()
            val hidden = shadowed()
            JsonArray(
                loaded.values.flatMap { sourcesJson(it, hidden) } +
                    hosted.installed().flatMap { l -> l.sources.filter { it !in hidden }.map { hosted.source(it, l.pkgName) } },
            )
        }
        "hosted.repo", "hosted.install" -> hosted.call(method, args)
        "hosted.notLoaded" -> JsonArray(hosted.notLoaded().map(hosted::failure))
        "pageText" -> {
            val source = source(args)
            val p = args.obj("page")
            val page = Page(
                index = (p["index"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0,
                url = p.stringOrNull("url").orEmpty(),
                imageUrl = p.stringOrNull("imageUrl"),
            )
            if (NovelSources.classify(source).route != NovelSources.Route.Novels) {
                throw HostException("unsupported", NovelSources.NO_READER)
            }
            buildJsonObject { put("text", NovelSources.pageText(source, page)) }
        }
        "cookies" -> cookies(args)
        "userAgent" -> {
            (args["set"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.let { userAgentOverride = it.ifEmpty { null } }
            buildJsonObject { put("userAgent", network.defaultUserAgentProvider()) }
        }
        "popular" -> mangasPage(args) { source, page -> source.getPopularManga(page) }
        "latest" -> mangasPage(args) { source, page ->
            if (!source.supportsLatest) throw HostException("unsupported", "${source.name} has no latest updates")
            source.getLatestUpdates(page)
        }
        "search" -> mangasPage(args) { source, page ->
            val filters = source.getFilterList()
            (args["filters"] as? JsonArray)?.let { FilterJson.apply(filters, it) }
            source.getSearchManga(page, args.stringOrNull("query").orEmpty(), filters)
        }
        "filters" -> FilterJson.encode(catalogue(args).getFilterList())
        "details" -> {
            val source = source(args)
            val manga = mangaFrom(args.obj("manga"))
            val details = runBlocking {
                source.getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga()
            }
            mangaJson(details, manga)
        }
        "chapters" -> {
            val source = source(args)
            val manga = mangaFrom(args.obj("manga"))
            val list = runBlocking {
                source.getMangaUpdate(manga, emptyList(), fetchDetails = false, fetchChapters = true).chapters()
            }
            JsonArray(
                list.map { chapter ->
                    @Suppress("DEPRECATION")
                    if (source is HttpSource) source.prepareNewChapter(chapter, manga)
                    chapterJson(chapter)
                },
            )
        }
        "pages" -> {
            val source = source(args)
            val pages = runBlocking { source.getPageList(chapterFrom(args.obj("chapter"))) }
            JsonArray(
                pages.mapIndexed { i, page ->
                    buildJsonObject {
                        put("index", i)
                        put("url", page.url)
                        put("imageUrl", page.imageUrl)
                    }
                },
            )
        }
        "image" -> image(args)
        "cover" -> cover(args)
        "preferences" -> preferences(args)
        "anime.popular" -> animesPage(args) { source, page -> source.getPopularAnime(page) }
        "anime.latest" -> animesPage(args) { source, page ->
            if (!source.supportsLatest) throw HostException("unsupported", "${source.name} has no latest updates")
            source.getLatestUpdates(page)
        }
        "anime.search" -> animesPage(args) { source, page ->
            val filters = source.getFilterList()
            (args["filters"] as? JsonArray)?.let { AnimeFilterJson.apply(filters, it) }
            source.getSearchAnime(page, args.stringOrNull("query").orEmpty(), filters)
        }
        "anime.filters" -> AnimeFilterJson.encode(animeSource(args).source.getFilterList())
        "anime.details" -> {
            val source = animeSource(args).source
            val anime = AnimeJson.animeFrom(args.obj("anime"))
            val update = runBlocking { source.getAnimeEpisodeUpdate(anime, emptyList(), fetchDetails = true, fetchEpisodes = false) }
            AnimeJson.anime(update.anime, anime)
        }
        "anime.episodes" -> {
            val source = animeSource(args).source
            val anime = AnimeJson.animeFrom(args.obj("anime"))
            val update = runBlocking { source.getAnimeEpisodeUpdate(anime, emptyList(), fetchDetails = false, fetchEpisodes = true) }
            JsonArray(
                update.episodes.map { episode ->
                    @Suppress("DEPRECATION")
                    if (source is AnimeHttpSource) source.prepareNewEpisode(episode, anime)
                    AnimeJson.episode(episode)
                },
            )
        }
        "anime.videos" -> {
            val (source, record) = animeSource(args)
            val episode = AnimeJson.episodeFrom(args.obj("episode"))
            // A video without headers plays with the source's, as in Aniyomi's player.
            val fallback = (source as? AnimeHttpSource)?.headers
            JsonArray(runBlocking { videos(source, record.libVersion, episode) }.map { (video, hoster) -> AnimeJson.video(video, hoster, fallback) })
        }
        else -> throw HostException("unknownMethod", "unknown method $method")
    }

    // Repositories

    private fun repo(url: String): JsonElement {
        val (store, extensions) = try {
            ExtensionIndex.resolve(json, url, ::get)
        } catch (e: RepoRedirects.FetchException) {
            throw HostException(e.code, e.message ?: e.code)
        } catch (e: IllegalArgumentException) {
            throw HostException("badRepository", e.message ?: "not an extension repository")
        }
        return buildJsonObject {
            put("store", storeJson(store))
            put("extensions", JsonArray(extensions.map(::availableJson)))
        }
    }

    /** One request without redirects: [HostHttp] never follows them; [fetch] does, by [RepoRedirects]. */
    private fun get(url: String): RepoRedirects.Answer {
        val response = http.execute(
            HostRequest("GET", url, listOf("User-Agent" to network.defaultUserAgentProvider()), null, FETCH_TIMEOUT_MS),
        )
        val location = response.headers.lastOrNull { it.first.equals("Location", ignoreCase = true) }?.second
        return RepoRedirects.Answer(response.code, location, response.body)
    }

    /** A repository file or an APK, following redirects (at most 5, never https to http). */
    private fun fetch(url: String): ByteArray = try {
        RepoRedirects.fetch(url, ::get)
    } catch (e: RepoRedirects.FetchException) {
        throw HostException(e.code, e.message ?: e.code)
    }

    // Installing

    @Synchronized
    private fun install(args: JsonObject): JsonElement {
        start()
        val apkUrl = args.string("apkUrl")
        val signingKeys = args.strings("signingKeys")
        val trusted = args.strings("trustedExtensions").toSet()
        val allowed = (args["allowedContentWarnings"] as? JsonArray)?.map {
            runCatching { ContentWarning.valueOf(it.jsonString()) }.getOrElse { throw HostException("badRequest", "unknown content warning") }
        }?.toSet()

        apksDir.mkdirs()
        val tmp = File.createTempFile("download", ".apk", apksDir)
        try {
            tmp.writeBytes(fetch(apkUrl))
            val info = try {
                ApkInfo.read(tmp)
            } catch (e: Exception) {
                throw HostException("malformed", "not an APK: ${e.message}")
            }
            val family = info.family
                ?: throw HostException("malformed", "${info.packageName} is not a Mihon or Aniyomi extension")
            args.stringOrNull("pkgName")?.let {
                if (it != info.packageName) throw HostException("malformed", "the APK is ${info.packageName}, not $it")
            }
            val signed = ApkSignatures.verify(tmp)
            val verdict = ExtensionSupport.check(
                metadata = info.supportMetadata,
                versionName = info.versionName,
                signatures = signed.signatures,
                isTrusted = {
                    ExtensionSupport.isTrusted(info.packageName, info.versionCode, signed.signatures, signingKeys, trusted)
                },
                allowedContentWarnings = allowed,
                family = family,
            )
            if (!verdict.supported) {
                val detail = when (verdict.reason) {
                    ExtensionSupport.Reason.Unsigned -> signed.error?.let { "the signature does not verify: $it" } ?: "the APK is not signed"
                    ExtensionSupport.Reason.Untrusted -> "signer ${signed.signatures.last()} is not trusted"
                    ExtensionSupport.Reason.UnsupportedLibVersion ->
                        "extension lib ${verdict.libVersion}; supported: ${ExtensionSupport.supportedLibVersions(family).joinToString()}"
                    else -> verdict.reason.code
                }
                throw HostException(verdict.reason.code, detail)
            }
            // As Android: an update must be signed by the same signers.
            loaded[info.packageName]?.let { current ->
                if (!signed.signatures.containsAll(current.record.signatures)) {
                    throw HostException("untrusted", "the update is not signed like the installed ${info.packageName}")
                }
            }

            val hash = ApkSignatures.sha256(tmp.readBytes())
            val apk = File(apksDir, "${info.packageName}.apk")
            val record = InstalledRecord(
                pkgName = info.packageName,
                name = info.name ?: info.packageName,
                versionName = info.versionName.orEmpty(),
                versionCode = info.versionCode,
                libVersion = verdict.libVersion ?: 0.0,
                contentWarning = verdict.contentWarning,
                signatures = signed.signatures,
                apkSha256 = hash,
                sourceClasses = info.sourceClasses,
                family = family,
            )
            val jar = jarFor(record)
            try {
                converter.convert(tmp, jar)
            } catch (e: Exception) {
                throw HostException("failed", e.message ?: "dex2jar failed")
            }
            val newly = try {
                load(record, jar)
            } catch (e: Throwable) {
                jar.delete()
                throw HostException("failed", "cannot load ${info.packageName}: ${describe(e)}")
            }
            loaded.remove(info.packageName)?.let { old ->
                stopServers(old)
                old.loader.close()
                val oldJar = jarFor(old.record)
                if (oldJar != jar) oldJar.delete()
            }
            apk.delete()
            if (!tmp.renameTo(apk)) throw HostException("failed", "cannot keep the APK")
            loaded[record.pkgName] = newly
            loadErrors.remove(record.pkgName)
            save()
            return extensionJson(newly, shadowed())
        } finally {
            tmp.delete()
        }
    }

    @Synchronized
    private fun uninstall(pkgName: String): JsonElement {
        start()
        val old = loaded.remove(pkgName) ?: throw HostException("notInstalled", "$pkgName is not installed")
        stopServers(old)
        old.loader.close()
        jarFor(old.record).delete()
        File(apksDir, "$pkgName.apk").delete()
        save()
        return JsonPrimitive(true)
    }

    private fun jarFor(record: InstalledRecord) = File(jarsDir, "${record.pkgName}-${record.apkSha256.take(16)}-c${Dex2JarConverter.OUTPUT_VERSION}.jar")

    /** Loads the extensions installed before, once. */
    @Synchronized
    private fun start() {
        if (started) return
        started = true
        val records = if (stateFile.isFile) {
            runCatching { json.decodeFromString<List<InstalledRecord>>(stateFile.readText()) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        for (record in records) {
            try {
                val apk = File(apksDir, "${record.pkgName}.apk")
                if (!apk.isFile || ApkSignatures.sha256(apk.readBytes()) != record.apkSha256) {
                    throw IllegalStateException("the APK changed or is missing")
                }
                val jar = jarFor(record)
                if (!jar.isFile) converter.convert(apk, jar)
                loaded[record.pkgName] = load(record, jar)
            } catch (e: Throwable) {
                loadErrors[record.pkgName] = describe(e)
            }
        }
    }

    /**
     * A load failure as a reader needs it: a source constructor's exception arrives wrapped (reflection, a static
     * initialiser), so the innermost cause, with where it was thrown.
     */
    private fun describe(e: Throwable): String {
        var t = e
        while ((t is java.lang.reflect.InvocationTargetException || t is ExceptionInInitializerError) && t.cause != null) t = t.cause!!
        val at = t.stackTrace.firstOrNull()?.let { " at ${it.className}.${it.methodName}" }.orEmpty()
        return "${t.javaClass.simpleName}: ${t.message}$at"
    }

    private fun load(record: InstalledRecord, jar: File): Loaded {
        val prefix = if (record.family == ExtensionFamily.ANIME) "aniyomi" else "mihon"
        val loader = URLClassLoader("$prefix:${record.pkgName}", arrayOf(jar.toURI().toURL()), javaClass.classLoader)
        try {
            val sources = ArrayList<Source>()
            val animeSources = ArrayList<AnimeSource>()
            for (name in record.sourceClasses) {
                val obj = Class.forName(name, false, loader).getDeclaredConstructor().newInstance()
                when (record.family) {
                    ExtensionFamily.MANGA -> when (obj) {
                        is Source -> sources += obj
                        is SourceFactory -> sources += obj.createSources()
                        else -> throw IllegalStateException("Unknown source class type: ${obj.javaClass}")
                    }
                    ExtensionFamily.ANIME -> when (obj) {
                        is AnimeSource -> animeSources += obj
                        is AnimeSourceFactory -> animeSources += obj.createSources()
                        else -> throw IllegalStateException("Unknown anime source class type: ${obj.javaClass}")
                    }
                }
            }
            return Loaded(record, sources, animeSources, loader)
        } catch (t: Throwable) {
            loader.close()
            throw t
        }
    }

    private fun save() {
        dataDir.mkdirs()
        val tmp = File(dataDir, "installed.json.tmp")
        tmp.writeText(json.encodeToString(loaded.values.map { it.record }))
        if (!tmp.renameTo(stateFile)) {
            stateFile.delete()
            tmp.renameTo(stateFile)
        }
    }

    // Sources

    private fun sourceId(args: JsonObject): String =
        (args["source"] ?: args["sourceId"])?.let { (it as? JsonPrimitive)?.content } ?: throw HostException("badRequest", "missing source")

    private fun source(args: JsonObject): Source {
        val id = sourceId(args)
        synchronized(this) {
            start()
            return loaded.values.firstNotNullOfOrNull { l -> l.sources.firstOrNull { it.id.toString() == id } }
                ?: hosted.installed().firstNotNullOfOrNull { l -> l.sources.firstOrNull { it.id.toString() == id } }
                ?: legacySource(id)
                ?: throw HostException("unknownSource", "no source $id")
        }
    }

    /**
     * A hosted source by an id it had before ([HostedNovelCatalogue.legacyIds]: an IReader source's own id, which
     * 0.1.12 and 0.1.13 listed), when no source has that id now; so saved novels keep working until a client moves
     * them to the new id. A source that now owns the id always wins.
     */
    private fun legacySource(id: String): Source? {
        val n = id.toLongOrNull() ?: return null
        return hosted.installed().firstNotNullOfOrNull { l ->
            l.sources.firstOrNull { (it as? HostedNovelCatalogue)?.legacyIds?.contains(n) == true }
        }
    }

    /** Source clashes already logged ("id pkg name"), so each is logged once. */
    private val reportedClashes = HashSet<String>()

    /**
     * The sources left out (by identity) because an earlier source has their id: Mihon and Aniyomi extensions in
     * install order, then the hosted ones (Kotatsu, Shosetsu, IReader). Calls already go to the first; this keeps
     * `installed` and `sources` from listing an id twice. Each clash is logged once.
     */
    private fun shadowed(): Set<Any> {
        val firstOwner = HashMap<Long, String>()
        val out: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())
        fun visit(id: Long, name: String, pkgName: String, source: Any) {
            val first = firstOwner.putIfAbsent(id, "$name ($pkgName)") ?: return
            out += source
            if (reportedClashes.add("$id $pkgName $name")) {
                System.err.println("Source $name ($pkgName) has id $id, which $first already has; it is left out")
            }
        }
        for (l in loaded.values) {
            l.sources.forEach { visit(it.id, it.name, l.record.pkgName, it) }
            l.animeSources.forEach { visit(it.id, it.name, l.record.pkgName, it) }
        }
        for (l in hosted.installed()) l.sources.forEach { visit(it.id, it.name, l.pkgName, it) }
        return out
    }

    /** A manga or anime source by id. */
    private fun anySource(args: JsonObject): Any {
        val id = sourceId(args)
        synchronized(this) {
            start()
            return loaded.values.firstNotNullOfOrNull { l ->
                l.sources.firstOrNull { it.id.toString() == id } ?: l.animeSources.firstOrNull { it.id.toString() == id }
            } ?: hosted.installed().firstNotNullOfOrNull { l -> l.sources.firstOrNull { it.id.toString() == id } }
                ?: legacySource(id)
                ?: throw HostException("unknownSource", "no source $id")
        }
    }

    private class FoundAnimeSource(val source: AnimeSource, val record: InstalledRecord) {
        operator fun component1() = source
        operator fun component2() = record
    }

    private fun animeSource(args: JsonObject): FoundAnimeSource {
        val id = args["source"]?.let { (it as? JsonPrimitive)?.content } ?: throw HostException("badRequest", "missing source")
        synchronized(this) {
            start()
            for (l in loaded.values) {
                l.animeSources.firstOrNull { it.id.toString() == id }?.let { return FoundAnimeSource(it, l.record) }
            }
            throw HostException("unknownSource", "no anime source $id")
        }
    }

    private fun animesPage(args: JsonObject, load: suspend (AnimeCatalogueSource, Int) -> AnimesPage): JsonElement {
        val source = animeSource(args).source as? AnimeCatalogueSource
            ?: throw HostException("unsupported", "not a catalogue source")
        val page = (args["page"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 1
        val result = runBlocking { load(source, page) }
        return buildJsonObject {
            put("animes", JsonArray(result.animes.map { AnimeJson.anime(it, null) }))
            put("hasNextPage", result.hasNextPage)
        }
    }

    /**
     * The videos of [episode], each with the hoster it came from, in the extension's order. Lib 16 and later list
     * hosters (sorted by `sortHosters`), take each hoster's videos (its list, or `getVideoList(hoster)`) and resolve
     * them (`resolveVideo`, dropping the ones it refuses); lib 14 lists the episode's videos and asks
     * `getVideoUrl` (`videoUrlRequest` and `videoUrlParse`) for those without a stream address. Then `sortVideos()`,
     * which is lib 14's `sort()` unless the extension overrides it. A hoster or video that fails is left out; when
     * nothing is left the first error is the answer.
     */
    private suspend fun videos(source: AnimeSource, libVersion: Double, episode: SEpisode): List<Pair<Video, Hoster?>> {
        val http = source as? AnimeHttpSource
        var firstError: Throwable? = null
        suspend fun <T> attempt(block: suspend () -> T): T? = try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (firstError == null) firstError = e
            null
        }

        val hosters = if (libVersion >= 16.0) {
            try {
                source.getHosterList(episode)
            } catch (_: UnsupportedOperationException) {
                null
            }
        } else {
            null
        }
        val found = ArrayList<Video>()
        val hosterOf = java.util.IdentityHashMap<Video, Hoster>()
        if (hosters != null) {
            for (hoster in http?.hostSortHosters(hosters) ?: hosters) {
                val list = hoster.videoList ?: attempt { source.getVideoList(hoster) } ?: continue
                for (video in list) {
                    val ready = if (http == null) video else attempt { http.resolveVideo(video) } ?: continue
                    found += ready
                    if (hoster.hosterName != Hoster.NO_HOSTER_LIST) hosterOf[ready] = hoster
                }
            }
        } else {
            for (video in source.getVideoList(episode)) {
                if (video.videoUrl.isBlank() || video.videoUrl == "null") {
                    video.videoUrl = http?.let { attempt { it.getVideoUrl(video) } } ?: continue
                }
                found += video
            }
        }
        if (found.isEmpty()) firstError?.let { throw it }
        val sorted = http?.hostSortVideos(found) ?: found
        return sorted.map { (if (http != null) onLocalServer(http, it) else it) to hosterOf[it] }
    }

    private val servers = LocalVideoServers()

    private fun onLocalServer(source: AnimeHttpSource, video: Video): Video = servers.onLocalServer(source, video)

    private fun stopServers(l: Loaded) = servers.stop(l.animeSources)


    private fun catalogue(args: JsonObject): CatalogueSource =
        source(args) as? CatalogueSource ?: throw HostException("unsupported", "not a catalogue source")

    private fun mangasPage(
        args: JsonObject,
        load: suspend (CatalogueSource, Int) -> eu.kanade.tachiyomi.source.model.MangasPage,
    ): JsonElement {
        val source = catalogue(args)
        val page = (args["page"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 1
        val result = runBlocking { load(source, page) }
        return buildJsonObject {
            put("mangas", JsonArray(result.mangas.map { mangaJson(it, null) }))
            put("hasNextPage", result.hasNextPage)
        }
    }

    private fun image(args: JsonObject): JsonElement {
        (source(args) as? HostedImages)?.let { return hostedImage(it, args) }
        val source = source(args) as? HttpSource ?: throw HostException("unsupported", "not an HTTP source")
        val p = args.obj("page")
        val page = Page(
            index = (p["index"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0,
            url = p.stringOrNull("url").orEmpty(),
            imageUrl = p.stringOrNull("imageUrl"),
        )
        return runBlocking {
            if (page.imageUrl == null) page.imageUrl = source.getImageUrl(page)
            source.getImage(page).use { response ->
                buildJsonObject {
                    put("imageUrl", page.imageUrl)
                    put("contentType", response.header("Content-Type"))
                    put("data", Base64.getEncoder().encodeToString(response.body.bytes()))
                }
            }
        }
    }

    /**
     * A manga's cover as Mihon loads it (MangaCoverFetcher): a plain GET of [url] with the source's headers through
     * its client, so its interceptors and cookies apply. Not the page path: `imageRequest` may read a page's own
     * address (some do), which a cover has not.
     */
    private fun cover(args: JsonObject): JsonElement {
        (source(args) as? HostedImages)?.let { hostedSource ->
            val url = args.string("url")
            return runBlocking { download(hostedSource, url) }
        }
        val source = source(args) as? HttpSource ?: throw HostException("unsupported", "not an HTTP source")
        val url = args.string("url")
        return runBlocking {
            source.client.newCall(GET(url, source.headers)).awaitSuccess().use { response ->
                buildJsonObject {
                    put("imageUrl", url)
                    put("contentType", response.header("Content-Type"))
                    put("data", Base64.getEncoder().encodeToString(response.body.bytes()))
                }
            }
        }
    }

    /** A hosted source's page: its own image address when it has none yet, then the host's client with its headers. */
    private fun hostedImage(source: HostedImages, args: JsonObject): JsonElement {
        val p = args.obj("page")
        val page = Page(
            index = (p["index"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0,
            url = p.stringOrNull("url").orEmpty(),
            imageUrl = p.stringOrNull("imageUrl"),
        )
        return runBlocking { download(source, page.imageUrl ?: source.imageUrl(page)) }
    }

    private suspend fun download(source: HostedImages, url: String): JsonElement =
        source.client.newCall(GET(url, source.headers)).awaitSuccess().use { response ->
            buildJsonObject {
                put("imageUrl", url)
                put("contentType", response.header("Content-Type"))
                put("data", Base64.getEncoder().encodeToString(response.body.bytes()))
            }
        }

    private fun cookies(args: JsonObject): JsonElement {
        val url = args.string("url").toHttpUrlOrNull() ?: throw HostException("badRequest", "that is not a web address")
        when (val set = args["set"]) {
            is JsonPrimitive -> if (set.isString) {
                val cookies = set.content.split(';').mapNotNull { part ->
                    val name = part.substringBefore('=').trim()
                    if (name.isEmpty() || !part.contains('=')) null else Cookie.Builder().name(name).value(part.substringAfter('=').trim()).domain(url.host).path("/").build()
                }
                network.cookieJar.saveFromResponse(url, cookies)
            }
            is JsonArray -> network.cookieJar.saveFromResponse(
                url,
                set.mapNotNull { element ->
                    val o = element as? JsonObject ?: return@mapNotNull null
                    runCatching {
                        Cookie.Builder().apply {
                            name(o.string("name"))
                            value(o.stringOrNull("value").orEmpty())
                            val domain = o.stringOrNull("domain")?.removePrefix(".") ?: url.host
                            if (o.stringOrNull("domain")?.startsWith(".") == true) domain(domain) else hostOnlyDomain(domain)
                            path(o.stringOrNull("path") ?: "/")
                            (o["expiresAt"] as? JsonPrimitive)?.content?.toLongOrNull()?.let { expiresAt(it) }
                            if ((o["secure"] as? JsonPrimitive)?.content == "true") secure()
                            if ((o["httpOnly"] as? JsonPrimitive)?.content == "true") httpOnly()
                        }.build()
                    }.getOrNull()
                },
            )
            else -> Unit
        }
        return buildJsonObject {
            put("cookies", JsonArray(network.cookieJar.get(url).map { c ->
                buildJsonObject {
                    put("name", c.name)
                    put("value", c.value)
                    put("domain", c.domain)
                    put("path", c.path)
                    put("expiresAt", c.expiresAt)
                }
            }))
        }
    }

    private fun preferences(args: JsonObject): JsonElement {
        (anySource(args) as? HostedSettingsSource)?.let { return it.preferences(args["set"] as? JsonObject) }
        val screen = when (val source = anySource(args)) {
            is ConfigurableSource -> SourcePreferences.screen(application, source)
            is ConfigurableAnimeSource -> SourcePreferences.screen(application, source)
            else -> throw HostException("unsupported", "the source has no settings")
        }
        val rejected = (args["set"] as? JsonObject)?.let { SourcePreferences.set(screen, it) }.orEmpty()
        return buildJsonObject {
            put("preferences", SourcePreferences.encode(screen))
            put("rejected", JsonArray(rejected.map(::JsonPrimitive)))
        }
    }

    // JSON forms

    private fun storeJson(store: ExtensionStore) = buildJsonObject {
        put("indexUrl", store.indexUrl)
        put("name", store.name)
        put("badgeLabel", store.badgeLabel)
        put("signingKey", store.signingKey)
        put("website", store.contact.website)
        put("discord", store.contact.discord)
        put("isLegacy", store.isLegacy)
        put("extensionListUrl", store.extensionListUrl)
    }

    private fun availableJson(e: AvailableExtension) = buildJsonObject {
        put("name", e.name)
        put("pkg", e.pkgName)
        put("family", e.family.code)
        put("apkUrl", e.apkUrl)
        put("iconUrl", e.iconUrl)
        put("libVersion", e.libVersion)
        put("versionCode", e.versionCode)
        put("versionName", e.versionName)
        put("lang", e.lang)
        put("contentWarning", e.contentWarning.name)
        put("sources", JsonArray(e.sources.map { s ->
            buildJsonObject {
                put("id", s.id.toString())
                put("name", s.name)
                put("lang", s.lang)
                put("baseUrl", s.baseUrl)
            }
        }))
    }

    private fun extensionJson(l: Loaded, hidden: Set<Any>) = buildJsonObject {
        val record = l.record
        put("pkgName", record.pkgName)
        put("family", record.family.code)
        put("name", record.name)
        put("versionName", record.versionName)
        put("versionCode", record.versionCode)
        put("libVersion", record.libVersion)
        put("contentWarning", record.contentWarning.name)
        put("signatures", JsonArray(record.signatures.map(::JsonPrimitive)))
        val langs = (l.sources.filter { it !in hidden }.map { it.lang } + l.animeSources.filter { it !in hidden }.map { it.lang }).toSet()
        put("lang", when (langs.size) { 0 -> ""; 1 -> langs.first(); else -> "all" })
        put("sources", JsonArray(sourcesJson(l, hidden)))
        val notLoaded = l.sources.mapNotNull { s ->
            NovelSources.classify(s).takeIf { it.route == NovelSources.Route.NotLoaded }?.let { s to it.reason }
        }
        if (notLoaded.isNotEmpty()) put("notLoaded", JsonArray(notLoaded.map { (s, reason) ->
            buildJsonObject {
                put("id", s.id.toString())
                put("name", s.name)
                put("reason", reason)
            }
        }))
    }

    /** A Tsundoku source without a text reader is left out ([NovelSources]); the others are listed, novels flagged. */
    private fun sourcesJson(l: Loaded, hidden: Set<Any>): List<JsonObject> =
        l.sources.filter { it !in hidden && NovelSources.classify(it).route != NovelSources.Route.NotLoaded }.map { sourceJson(it, l.record) } +
            l.animeSources.filter { it !in hidden }.map { AnimeJson.source(it, l.record.pkgName) }

    private fun sourceJson(source: Source, record: InstalledRecord) = buildJsonObject {
        put("id", source.id.toString())
        put("name", source.name)
        put("lang", source.lang)
        put("supportsLatest", source.supportsLatest)
        put("pkgName", record.pkgName)
        put("family", ExtensionFamily.MANGA.code)
        put("configurable", source is ConfigurableSource)
        // A Tsundoku source: its chapters are text, read with `pageText`, and the apps list it under Novels.
        if (NovelSources.classify(source).route == NovelSources.Route.Novels) put("novel", true)
        if (source is HttpSource) {
            put("baseUrl", runCatching { source.baseUrl }.getOrNull())
            put("versionId", source.versionId)
        }
    }

    private fun mangaJson(manga: SManga, fallback: SManga?) = buildJsonObject {
        // A details answer may leave url and title unset (Mihon keeps its own).
        put("url", runCatching { manga.url }.getOrNull() ?: fallback?.url)
        put("title", runCatching { manga.title }.getOrNull() ?: fallback?.title)
        put("artist", manga.artist)
        put("author", manga.author)
        put("description", manga.description)
        // tachiyomix 1.7 extensions may set only the list.
        put("genre", manga.genre?.takeIf { it.isNotBlank() } ?: manga.genres.joinToString(", ").ifEmpty { null })
        put("status", manga.status)
        put("thumbnailUrl", manga.thumbnail_url)
        put("updateStrategy", manga.update_strategy.name)
        put("initialized", manga.initialized)
        if (manga.memo.isNotEmpty()) put("memo", manga.memo)
    }

    private fun mangaFrom(o: JsonObject): SManga = SManga.create().apply {
        url = o.string("url")
        title = o.stringOrNull("title").orEmpty()
        artist = o.stringOrNull("artist")
        author = o.stringOrNull("author")
        description = o.stringOrNull("description")
        genre = o.stringOrNull("genre")
        status = (o["status"] as? JsonPrimitive)?.content?.toIntOrNull() ?: SManga.UNKNOWN
        thumbnail_url = o.stringOrNull("thumbnailUrl")
        update_strategy = o.stringOrNull("updateStrategy")?.let { s -> UpdateStrategy.entries.firstOrNull { it.name == s } }
            ?: UpdateStrategy.ALWAYS_UPDATE
        initialized = (o["initialized"] as? JsonPrimitive)?.content == "true"
        (o["memo"] as? JsonObject)?.let { memo = it }
    }

    private fun chapterJson(chapter: SChapter) = buildJsonObject {
        put("url", chapter.url)
        put("name", chapter.name)
        put("dateUpload", chapter.date_upload)
        // tachiyomix 1.7 extensions may set only the text number and the scanlator list.
        put("chapterNumber", chapter.chapter_number.takeIf { it >= 0f } ?: chapter.number?.toFloatOrNull() ?: -1f)
        put("scanlator", chapter.scanlator ?: chapter.scanlators.joinToString(", ").ifEmpty { null })
        if (chapter.memo.isNotEmpty()) put("memo", chapter.memo)
    }

    private fun chapterFrom(o: JsonObject): SChapter = SChapter.create().apply {
        url = o.string("url")
        name = o.stringOrNull("name").orEmpty()
        date_upload = (o["dateUpload"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
        chapter_number = (o["chapterNumber"] as? JsonPrimitive)?.content?.toFloatOrNull() ?: -1f
        scanlator = o.stringOrNull("scanlator")
        (o["memo"] as? JsonObject)?.let { memo = it }
    }

    private companion object {
        const val FETCH_TIMEOUT_MS = 120_000L
    }
}

/** What the host keeps about an installed extension (`installed.json`). */
@Serializable
internal data class InstalledRecord(
    val pkgName: String,
    val name: String,
    val versionName: String,
    val versionCode: Long,
    val libVersion: Double,
    val contentWarning: ContentWarning,
    val signatures: List<String>,
    val apkSha256: String,
    val sourceClasses: List<String>,
    /** Absent in records written before anime extensions: those are all Mihon's. */
    val family: ExtensionFamily = ExtensionFamily.MANGA,
)

internal fun JsonElement.jsonString(): String =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw ExtensionHost.HostException("badRequest", "expected a string")

internal fun JsonObject.string(key: String): String =
    stringOrNull(key) ?: throw ExtensionHost.HostException("badRequest", "missing $key")

internal fun JsonObject.stringOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.content

internal fun JsonObject.obj(key: String): JsonObject =
    this[key] as? JsonObject ?: throw ExtensionHost.HostException("badRequest", "missing $key")

internal fun JsonObject.strings(key: String): List<String> =
    (this[key] as? JsonArray)?.map { it.jsonString() }.orEmpty()
