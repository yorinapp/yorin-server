package app.yorin.cloudstream.stremio

import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TorrentLoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.SubtitleHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/** What the add-on tells the HTTP layer: a status and a JSON-able body. */
data class AddonResponse(val status: Int, val body: Any?) {
    companion object {
        fun ok(body: Any?) = AddonResponse(200, body)
        fun notFound(message: String) = AddonResponse(404, mapOf("error" to message))
        fun failed(message: String) = AddonResponse(502, mapOf("error" to message))
    }
}

/**
 * How long a stream request waits for an extension's links. loadLinks runs as one shared job per (data, api) that
 * stops after [hardMs] (or the api's own loadLinksTimeoutMs); a request answers at the first of: the job finished,
 * [earlyMs] since the job started and at least one link, or [answerMs] since the request came (with what is there).
 */
data class LinkTimings(
    val earlyMs: Long = 25_000L,
    val answerMs: Long = 50_000L,
    val hardMs: Long = 180_000L,
)

/**
 * One loaded extension as a Stremio add-on. Maps CloudStream's [MainAPI] calls to Stremio resources
 * (docs/cloudstream-companion.md in Yorin: "Mapping"). Pure Kotlin over the library, so it runs in JVM tests.
 */
class StremioAddon(
    val internalName: String,
    private val displayName: String,
    private val version: Int,
    private val description: String?,
    private val apis: List<MainAPI>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val linkTimings: LinkTimings = LinkTimings(),
    private val linkScope: CoroutineScope = LINK_SCOPE,
) {
    private val pageSizes = ConcurrentHashMap<String, Int>()
    private val loadCache = TtlCache<String, LoadResponse>(clock, CACHE_LOAD_MS)
    private val linkCache = TtlCache<String, LinkResult>(clock, CACHE_LINKS_MS)

    // Catalog ids: "a<api index>r<row index>" for a main page row, "a<api index>s" for search.
    private data class CatalogRef(val apiIndex: Int, val rowIndex: Int?)

    private fun parseCatalogId(id: String): CatalogRef? {
        val m = CATALOG_ID.matchEntire(id) ?: return null
        val apiIndex = m.groupValues[1].toInt()
        if (apiIndex !in apis.indices) return null
        val row = m.groupValues[2]
        return CatalogRef(apiIndex, if (row == "s") null else row.drop(1).toInt())
    }

    private fun apiTypes(api: MainAPI): List<String> =
        api.supportedTypes.map { StremioTypes.of(it) }.distinct().ifEmpty { listOf(StremioTypes.MOVIE) }

    // ---- manifest ----------------------------------------------------------------------------------------

    fun manifest(): Map<String, Any?> {
        val catalogs = ArrayList<Map<String, Any?>>()
        val multi = apis.size > 1
        apis.forEachIndexed { apiIndex, api ->
            val prefix = if (multi) "${api.name} - " else ""
            val types = apiTypes(api)
            if (api.hasMainPage) {
                api.mainPage.forEachIndexed { rowIndex, row ->
                    val rowName = row.name.ifBlank { api.name }
                    for (type in types) {
                        catalogs += mapOf(
                            "type" to type,
                            "id" to "a${apiIndex}r$rowIndex",
                            "name" to prefix + rowName,
                            "extra" to listOf(mapOf("name" to "skip")),
                        )
                    }
                }
            }
            for (type in types) {
                catalogs += mapOf(
                    "type" to type,
                    "id" to "a${apiIndex}s",
                    "name" to (if (multi) api.name else displayName) + " search",
                    "extra" to listOf(
                        mapOf("name" to "search", "isRequired" to true),
                        mapOf("name" to "skip"),
                    ),
                )
            }
        }
        return mapOf(
            "id" to "app.yorin.cloudstream.$internalName",
            "version" to "$version.0.0",
            "name" to displayName,
            "description" to (description ?: "CloudStream extension $displayName, served by the Yorin CloudStream add-on."),
            "resources" to listOf("catalog", "meta", "stream", "subtitles"),
            "types" to apis.flatMap { apiTypes(it) }.distinct().ifEmpty { listOf(StremioTypes.MOVIE) },
            "idPrefixes" to listOf(StremioIds.prefix(internalName)),
            "catalogs" to catalogs,
        )
    }

    // ---- catalog -----------------------------------------------------------------------------------------

    suspend fun catalog(type: String, catalogId: String, extra: Map<String, String>): AddonResponse {
        val ref = parseCatalogId(catalogId) ?: return AddonResponse.notFound("unknown catalog $catalogId")
        val api = apis[ref.apiIndex]
        val skip = extra["skip"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val query = extra["search"]
        return try {
            val (items, horizontal) = if (ref.rowIndex == null) {
                if (query.isNullOrBlank()) return AddonResponse.ok(mapOf("metas" to emptyList<Any>()))
                searchPage(api, catalogId, type, query, skip) to false
            } else {
                mainPage(api, catalogId, ref.rowIndex, type, skip)
            }
            val metas = items
                .filter { StremioTypes.of(it.type) == type }
                .map { preview(it, horizontal) }
            AddonResponse.ok(mapOf("metas" to metas))
        } catch (e: CancellationException) {
            throw e
        } catch (_: NotImplementedError) {
            AddonResponse.ok(mapOf("metas" to emptyList<Any>()))
        } catch (e: Throwable) {
            AddonResponse.failed(describe(e))
        }
    }

    /** Stremio paginates by `skip` (items), CloudStream by page number: the first page's size converts. */
    private suspend fun pageFor(key: String, skip: Int, fetchFirst: suspend () -> Int): Int {
        if (skip == 0) return 1
        val size = pageSizes[key] ?: fetchFirst().also { if (it > 0) pageSizes[key] = it }
        return if (size <= 0) 1 else skip / size + 1
    }

    private suspend fun mainPage(
        api: MainAPI, key: String, rowIndex: Int, type: String, skip: Int,
    ): Pair<List<SearchResponse>, Boolean> {
        val row = api.mainPage.getOrNull(rowIndex) ?: return emptyList<SearchResponse>() to false
        val request = MainPageRequest(row.name, row.data, row.horizontalImages)
        suspend fun fetch(page: Int): List<SearchResponse> {
            val response = io(api.getMainPageTimeoutMs) { api.getMainPage(page, request) }
            return response?.items?.flatMap { it.list }.orEmpty()
        }
        val sizeKey = "$key/$type"
        val page = pageFor(sizeKey, skip) { fetch(1).filter { StremioTypes.of(it.type) == type }.size }
        val items = fetch(page)
        if (page == 1) pageSizes[sizeKey] = items.count { StremioTypes.of(it.type) == type }
        return items to row.horizontalImages
    }

    private suspend fun searchPage(api: MainAPI, key: String, type: String, query: String, skip: Int): List<SearchResponse> {
        suspend fun fetch(page: Int): List<SearchResponse> =
            io(api.searchTimeoutMs) { api.search(query, page) }?.items.orEmpty()

        val sizeKey = "$key/$type/$query"
        val page = pageFor(sizeKey, skip) { fetch(1).filter { StremioTypes.of(it.type) == type }.size }
        val items = fetch(page)
        if (page == 1) pageSizes[sizeKey] = items.count { StremioTypes.of(it.type) == type }
        return items
    }

    private fun preview(item: SearchResponse, horizontal: Boolean): Map<String, Any?> = buildMap {
        put("id", StremioIds.encode(internalName, item.url))
        put("type", StremioTypes.of(item.type))
        put("name", item.name)
        item.posterUrl?.let { put("poster", it) }
        put("posterShape", if (horizontal) "landscape" else "poster")
    }

    // ---- meta --------------------------------------------------------------------------------------------

    suspend fun meta(type: String, id: String): AddonResponse {
        val url = StremioIds.decode(internalName, id) ?: return AddonResponse.notFound("unknown id")
        return try {
            val response = loadCached(url) ?: return AddonResponse.ok(mapOf("meta" to null))
            AddonResponse.ok(mapOf("meta" to metaOf(id, response)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AddonResponse.failed(describe(e))
        }
    }

    internal fun metaOf(id: String, r: LoadResponse): Map<String, Any?> {
        val type = StremioTypes.of(r.type)
        val episodes = episodesOf(r)
        return buildMap {
            put("id", id)
            put("type", type)
            put("name", r.name)
            r.posterUrl?.let { put("poster", it) }
            (r.backgroundPosterUrl ?: r.posterUrl)?.let { put("background", it) }
            r.logoUrl?.let { put("logo", it) }
            r.plot?.let { put("description", it) }
            r.year?.let { put("releaseInfo", it.toString()); put("year", it.toString()) }
            r.duration?.takeIf { it > 0 }?.let { put("runtime", "$it min") }
            r.tags?.takeIf { it.isNotEmpty() }?.let { put("genres", it) }
            r.score?.let { put("imdbRating", String.format(Locale.ROOT, "%.1f", it.toFloat(10))) }
            r.actors?.map { it.actor.name }?.takeIf { it.isNotEmpty() }?.let { put("cast", it) }
            r.contentRating?.let { put("certification", it) }
            // Standard Stremio ids, so the apps can ask other add-ons for streams of a title with a cs3: id.
            imdbIdOf(r)?.let { put("imdb_id", it) }
            tmdbIdOf(r)?.let { put("moviedb_id", it) }
            if (type == StremioTypes.SERIES && episodes.isNotEmpty()) {
                put("videos", episodes.mapIndexed { index, e -> videoOf(index, e) })
            }
        }
    }

    /** The IMDb id ("tt…") an extension gave the title (CloudStream's addImdbId/addImdbUrl, or sync data "imdb"). */
    internal fun imdbIdOf(r: LoadResponse): String? {
        val raw = runCatching { with(LoadResponse) { r.getImdbId() } }.getOrNull()
            ?: runCatching { r.syncData["imdb"] }.getOrNull()
        return raw?.let { IMDB_ID.find(it)?.value }
    }

    /** The TMDB id an extension gave the title (CloudStream's addTMDbId, or sync data "tmdb"). */
    internal fun tmdbIdOf(r: LoadResponse): Int? {
        val raw = runCatching { with(LoadResponse) { r.getTMDbId() } }.getOrNull()
            ?: runCatching { r.syncData["tmdb"] }.getOrNull()
        return raw?.trim()?.toIntOrNull()?.takeIf { it > 0 }
    }

    private data class EpisodeRef(val episode: Episode, val dub: Boolean)

    private fun episodesOf(r: LoadResponse): List<EpisodeRef> = when (r) {
        is TvSeriesLoadResponse -> r.episodes.map { EpisodeRef(it, false) }
        is AnimeLoadResponse -> r.episodes.entries.flatMap { (status, list) ->
            list.map { EpisodeRef(it, status == DubStatus.Dubbed) }
        }
        else -> emptyList()
    }

    private fun videoOf(index: Int, ref: EpisodeRef): Map<String, Any?> {
        val e = ref.episode
        val number = e.episode ?: (index + 1)
        val title = (e.name ?: "Episode $number") + if (ref.dub) " (Dub)" else ""
        return buildMap {
            put("id", StremioIds.encode(internalName, e.data))
            put("title", title)
            put("season", e.season ?: 1)
            put("episode", number)
            e.date?.let { put("released", isoDate(it)) }
            e.posterUrl?.let { put("thumbnail", it) }
            e.description?.let { put("overview", it) }
        }
    }

    // ---- streams and subtitles ---------------------------------------------------------------------------

    suspend fun streams(type: String, id: String): AddonResponse {
        val payload = StremioIds.decode(internalName, id) ?: return AddonResponse.notFound("unknown id")
        return try {
            val target = resolve(type, payload)
            when (target) {
                is Target.Torrent -> AddonResponse.ok(mapOf("streams" to listOfNotNull(torrentStream(target))))
                is Target.Links -> {
                    val answer = collect(target)
                    val streams = answer.result.links.mapNotNull { streamOf(it) }
                    // "partial": the extension is still looking; the full list is cached when it finishes.
                    AddonResponse.ok(
                        if (answer.partial) mapOf("streams" to streams, "partial" to true) else mapOf("streams" to streams),
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: NotImplementedError) {
            AddonResponse.ok(mapOf("streams" to emptyList<Any>()))
        } catch (e: Throwable) {
            AddonResponse.failed(describe(e))
        }
    }

    suspend fun subtitles(type: String, id: String): AddonResponse {
        val payload = StremioIds.decode(internalName, id) ?: return AddonResponse.notFound("unknown id")
        return try {
            val target = resolve(type, payload)
            val subs = (target as? Target.Links)?.let { collect(it).result.subtitles }.orEmpty()
            AddonResponse.ok(mapOf("subtitles" to subs.mapIndexed { i, s -> subtitleOf(i, s) }))
        } catch (e: CancellationException) {
            throw e
        } catch (_: NotImplementedError) {
            AddonResponse.ok(mapOf("subtitles" to emptyList<Any>()))
        } catch (e: Throwable) {
            AddonResponse.failed(describe(e))
        }
    }

    private sealed interface Target {
        /** Call loadLinks(data) on the first of [apis] that yields something. */
        data class Links(val data: String, val apis: List<MainAPI>) : Target
        data class Torrent(val name: String, val magnet: String?, val torrent: String?) : Target
    }

    /** A series video id carries the episode's `data`; a movie id carries the title url, so `load` runs first. */
    private suspend fun resolve(type: String, payload: String): Target {
        val candidates = candidatesFor(payload)
        if (type == StremioTypes.SERIES) return Target.Links(payload, candidates)
        val loaded = try {
            loadCached(payload)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        val data = when (loaded) {
            is MovieLoadResponse -> loaded.dataUrl
            is LiveStreamLoadResponse -> loaded.dataUrl
            is TorrentLoadResponse -> return Target.Torrent(loaded.name, loaded.magnet, loaded.torrent)
            is TvSeriesLoadResponse, is AnimeLoadResponse -> episodesOf(loaded).firstOrNull()?.episode?.data
            else -> null
        }
        return Target.Links(data ?: payload, candidates)
    }

    private fun candidatesFor(payload: String): List<MainAPI> {
        val match = apis.firstOrNull { it.mainUrl.length > 4 && payload.startsWith(it.mainUrl) }
        return if (match == null) apis else listOf(match) + apis.filter { it !== match }
    }

    private data class LinkResult(val links: List<ExtractorLink>, val subtitles: List<SubtitleFile>) {
        fun isEmpty() = links.isEmpty() && subtitles.isEmpty()
    }

    /** What a request answers with: [partial] when the extension had not finished yet. */
    private data class LinkAnswer(val result: LinkResult, val partial: Boolean)

    /** One running loadLinks(data) of one api, shared by every request for the same data. */
    private class LinkJob(val startedAt: Long) {
        val links: MutableList<ExtractorLink> = Collections.synchronizedList(ArrayList())
        val subs: MutableList<SubtitleFile> = Collections.synchronizedList(ArrayList())
        val firstLink = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        @Volatile var error: Throwable? = null
        lateinit var job: Job

        fun snapshot() = LinkResult(
            synchronized(links) { links.distinctBy { it.url } },
            synchronized(subs) { subs.distinctBy { it.url } },
        )
    }

    private class LinkKey(val api: MainAPI, val data: String) {
        override fun equals(other: Any?) = other is LinkKey && other.api === api && other.data == data
        override fun hashCode() = System.identityHashCode(api) * 31 + data.hashCode()
    }

    private val linkJobs = ConcurrentHashMap<LinkKey, LinkJob>()

    /** A loadLinks job still runs (it outlives the request that started it): the extension must stay loaded. */
    val isBusy: Boolean get() = linkJobs.isNotEmpty()

    private suspend fun collect(target: Target.Links): LinkAnswer {
        linkCache[target.data]?.let { return LinkAnswer(it, partial = false) }
        var last: Throwable? = null
        for (api in target.apis) {
            val lj = linkJob(api, target.data)
            awaitAnswer(lj)
            // Read "finished" before the links: a finished job's list no longer changes.
            val finished = lj.done.isCompleted
            val result = lj.snapshot()
            if (!result.isEmpty()) return LinkAnswer(result, partial = !finished)
            if (finished) lj.error?.let { last = it }
        }
        last?.let { throw it }
        return LinkAnswer(LinkResult(emptyList(), emptyList()), partial = false)
    }

    /** The running job for (api, data), or a new one. It lives in [linkScope], so a request that goes away leaves it. */
    private fun linkJob(api: MainAPI, data: String): LinkJob {
        val key = LinkKey(api, data)
        val lj = linkJobs.computeIfAbsent(key) {
            LinkJob(monotonicMs()).also { lj ->
                lj.job = linkScope.launch(start = CoroutineStart.LAZY) { runLinks(key, lj) }
            }
        }
        lj.job.start()
        return lj
    }

    private suspend fun runLinks(key: LinkKey, lj: LinkJob) {
        val api = key.api
        val hardMs = api.loadLinksTimeoutMs ?: linkTimings.hardMs
        try {
            withTimeout(hardMs) {
                api.loadLinks(
                    key.data,
                    false,
                    { lj.subs += it },
                    { lj.links += it; lj.firstLink.complete(Unit) },
                )
            }
        } catch (_: TimeoutCancellationException) {
            // The links found so far are kept; only an empty result reads as an error.
            lj.error = IllegalStateException("The extension found no links in ${hardMs / 1000} s")
        } catch (e: CancellationException) {
            lj.error = e
            throw e
        } catch (e: Throwable) {
            lj.error = e
        } finally {
            val result = lj.snapshot()
            if (!result.isEmpty()) linkCache[key.data] = result
            linkJobs.remove(key, lj)
            lj.done.complete(Unit)
        }
    }

    /**
     * Waits for the first of: the job finished; [LinkTimings.earlyMs] since it started and a link is there;
     * [LinkTimings.answerMs] since this request came. The caller's own cancellation still propagates.
     */
    private suspend fun awaitAnswer(lj: LinkJob) {
        withTimeoutOrNull(linkTimings.answerMs) {
            val earlyLeft = lj.startedAt + linkTimings.earlyMs - monotonicMs()
            val finishedEarly = earlyLeft > 0 && withTimeoutOrNull(earlyLeft) { lj.done.await() } != null
            if (!finishedEarly) {
                select<Unit> {
                    lj.done.onAwait {}
                    lj.firstLink.onAwait {}
                }
            }
        }
    }

    private fun monotonicMs() = System.nanoTime() / 1_000_000L

    internal fun streamOf(link: ExtractorLink): Map<String, Any?>? {
        if (link.url.isBlank() || link.javaClass.simpleName == "DrmExtractorLink") return null
        if (link.type == ExtractorLinkType.MAGNET || link.url.startsWith("magnet:")) {
            return magnetStream(link.name, link.url)
        }
        val quality = Qualities.getStringByInt(link.quality)
        val label = link.name.ifBlank { link.source }
        val name = if (quality.isNotEmpty() && !label.contains(quality, ignoreCase = true)) "$label $quality" else label
        val headers = link.getAllHeaders().mapKeys { headerName(it.key) }
        return buildMap {
            put("name", name)
            if (link.source.isNotBlank() && link.source != label) put("description", link.source)
            put("url", link.url)
            val hints = LinkedHashMap<String, Any?>()
            if (headers.isNotEmpty()) {
                hints["notWebReady"] = true
                hints["proxyHeaders"] = mapOf("request" to headers)
            }
            if (hints.isNotEmpty()) put("behaviorHints", hints)
        }
    }

    /** Common header names in their usual spelling; HTTP ignores the case, some clients don't. */
    private fun headerName(name: String) = when (name.lowercase(Locale.ROOT)) {
        "referer" -> "Referer"
        "user-agent" -> "User-Agent"
        "origin" -> "Origin"
        "cookie" -> "Cookie"
        else -> name
    }

    private fun torrentStream(t: Target.Torrent): Map<String, Any?>? =
        t.magnet?.takeIf { it.isNotBlank() }?.let { magnetStream(t.name, it) }
            ?: t.torrent?.takeIf { it.isNotBlank() }?.let { mapOf("name" to t.name, "url" to it) }

    private fun magnetStream(name: String, magnet: String): Map<String, Any?>? {
        val query = magnet.substringAfter('?', "")
        val params = query.split('&').mapNotNull {
            val k = it.substringBefore('=')
            if (it.contains('=')) k to java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8") else null
        }
        val hash = params.firstOrNull { it.first == "xt" }?.second?.removePrefix("urn:btih:") ?: return null
        val trackers = params.filter { it.first == "tr" }.map { "tracker:${it.second}" }
        return buildMap {
            put("name", name)
            put("infoHash", hash.lowercase(Locale.ROOT))
            if (trackers.isNotEmpty()) put("sources", trackers)
        }
    }

    private fun subtitleOf(index: Int, s: SubtitleFile): Map<String, Any?> = mapOf(
        "id" to "cs3-sub-$index",
        "url" to s.url,
        "lang" to languageCode(s.lang),
    )

    @Suppress("DEPRECATION")
    private fun languageCode(lang: String): String {
        val trimmed = lang.trim()
        if (trimmed.length == 3 && trimmed.all { it.isLetter() }) return trimmed.lowercase(Locale.ROOT)
        return SubtitleHelper.fromLanguageToThreeLetters(trimmed)
            ?: SubtitleHelper.fromLanguageToThreeLetters(trimmed.substringBefore(' '))
            ?: trimmed
    }

    // ---- regular titles (IMDb ids) -----------------------------------------------------------------------

    /**
     * Page one of every provider's search for [query], the providers in parallel, each within [timeoutMs]. A provider
     * without search adds nothing; null when no provider answered (each failed or timed out).
     */
    suspend fun searchAll(query: String, timeoutMs: Long): List<SearchResponse>? = coroutineScope {
        val answers = apis.map { api ->
            async {
                try {
                    withTimeoutOrNull(timeoutMs) {
                        io(minOf(api.searchTimeoutMs ?: timeoutMs, timeoutMs)) { api.search(query, 1) }?.items.orEmpty()
                    }
                } catch (_: TimeoutCancellationException) {
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (_: NotImplementedError) {
                    emptyList()
                } catch (_: Throwable) {
                    null
                }
            }
        }.awaitAll()
        if (answers.all { it == null }) null else answers.filterNotNull().flatten()
    }

    /** The title at [url] (cached a few minutes, as for meta), or null when it does not load in [timeoutMs]. */
    suspend fun loadTitle(url: String, timeoutMs: Long): LoadResponse? = try {
        withTimeoutOrNull(timeoutMs) { loadCached(url) }
    } catch (e: TimeoutCancellationException) {
        null
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    /**
     * The `data` of episode [episode] of season [season] of [r] (an episode without a season counts as season 1, one
     * without a number by its place in the list), subbed before dubbed. Null when there is no such episode.
     */
    fun episodeData(r: LoadResponse, season: Int, episode: Int): String? {
        val refs = episodesOf(r)
        val lists = refs.partition { !it.dub }.toList()
        for (list in lists) {
            list.forEachIndexed { index, ref ->
                val e = ref.episode
                if ((e.season ?: 1) == season && (e.episode ?: (index + 1)) == episode) return e.data
            }
        }
        return null
    }

    // ---- helpers -----------------------------------------------------------------------------------------

    private suspend fun loadCached(url: String): LoadResponse? {
        loadCache[url]?.let { return it }
        var last: Throwable? = null
        val order = candidatesFor(url)
        for (api in order) {
            try {
                val response = io(api.loadTimeoutMs) { api.load(url) }
                if (response != null) {
                    loadCache[url] = response
                    return response
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                last = e
            }
        }
        last?.let { throw it }
        return null
    }

    private suspend fun <T> io(timeoutMs: Long?, block: suspend () -> T): T =
        withContext(Dispatchers.IO) { withTimeout(timeoutMs ?: DEFAULT_TIMEOUT_MS) { block() } }

    private fun describe(e: Throwable): String =
        (e.message ?: e.javaClass.simpleName).lineSequence().first().take(300)

    private fun isoDate(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(ms))

    companion object {
        private val CATALOG_ID = Regex("a(\\d+)(r\\d+|s)")
        private val IMDB_ID = Regex("tt\\d{4,}")
        private const val DEFAULT_TIMEOUT_MS = 30_000L

        /** Engine-wide scope for shared loadLinks jobs: no request owns them, one failing stops no other. */
        private val LINK_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private const val CACHE_LOAD_MS = 5 * 60_000L
        private const val CACHE_LINKS_MS = 2 * 60_000L
    }
}
