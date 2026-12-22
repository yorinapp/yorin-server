package app.yorin.cloudstream.engine

import app.yorin.cloudstream.admin.ExtensionService
import app.yorin.cloudstream.stremio.AddonResponse
import app.yorin.cloudstream.stremio.StremioIds
import app.yorin.cloudstream.stremio.StremioTypes
import app.yorin.cloudstream.stremio.TtlCache
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.TvType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** A regular title's Stremio id: `tt…` (a movie), `tt…:<season>:<episode>` (an episode). */
data class ImdbRef(val imdbId: String, val season: Int?, val episode: Int?) {
    companion object {
        private val ID = Regex("(tt\\d{3,})(?::(\\d+):(\\d+))?")

        fun parse(id: String): ImdbRef? {
            val m = ID.matchEntire(id) ?: return null
            val season = m.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull()
            val episode = m.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull()
            return ImdbRef(m.groupValues[1], season, episode)
        }
    }
}

/** What Cinemeta says about a title: enough to search an extension for it. */
data class TitleInfo(val name: String, val year: Int?)

/**
 * Timings of a regular title's streams: [searchMs] and [loadMs] for each step of finding the extension's title,
 * [resolveMs] how long a request waits for the title to be found (it goes on in the background after: a request
 * then answers `"partial": true` and the next one finds it cached).
 */
data class OtherTitleTimings(
    val searchMs: Long = 15_000L,
    val loadMs: Long = 15_000L,
    val resolveMs: Long = 40_000L,
)

/** Titles and years of IMDb ids from Cinemeta's `meta/<type>/<id>.json`, cached for a day. */
class Cinemeta(
    private val fetcher: Fetcher,
    clock: () -> Long,
    private val baseUrl: String = DEFAULT_URL,
) {
    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }
    private val cache = TtlCache<String, Known>(clock, CACHE_MS, maxEntries = 512)
    private val running = ConcurrentHashMap<String, CompletableDeferred<Known?>>()

    /** [info] null: Cinemeta has no such title. */
    class Known(val info: TitleInfo?)

    /** What Cinemeta knows of [imdbId], or null when it can't be reached (not cached). Concurrent calls share one fetch. */
    suspend fun title(type: String, imdbId: String): Known? {
        val key = "$type/$imdbId"
        cache[key]?.let { return it }
        val mine = CompletableDeferred<Known?>()
        val other = running.putIfAbsent(key, mine)
        if (other != null) return other.await()
        try {
            val known = fetch(type, imdbId)
            if (known != null) cache[key] = known
            mine.complete(known)
            return known
        } catch (e: Throwable) {
            mine.complete(null)
            throw e
        } finally {
            running.remove(key, mine)
        }
    }

    private suspend fun fetch(type: String, imdbId: String): Known? {
        val text = try {
            fetcher.text("${baseUrl.trimEnd('/')}/meta/$type/$imdbId.json")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        val meta = try {
            mapper.readTree(text)?.get("meta")
        } catch (_: Exception) {
            return null
        }
        val name = meta?.get("name")?.takeIf { it.isTextual }?.asText()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return Known(null)
        val year = listOf("year", "releaseInfo", "released").firstNotNullOfOrNull { field ->
            meta.get(field)?.takeIf { it.isTextual || it.isNumber }?.asText()?.let { TitleMatch.firstYear(it) }
        }
        return Known(TitleInfo(name, year))
    }

    companion object {
        const val DEFAULT_URL = "https://v3-cinemeta.strem.io"
        private const val CACHE_MS = 24 * 60 * 60_000L
    }
}

/** How a search result is matched to a regular title: no fuzzy guesses. */
object TitleMatch {
    private val YEAR = Regex("(?<!\\d)(19|20)\\d{2}(?!\\d)")
    private val TRAILING_YEAR = Regex("\\s*[(\\[]\\s*((?:19|20)\\d{2})\\s*[)\\]]\\s*$")

    fun firstYear(text: String): Int? = YEAR.find(text)?.value?.toInt()

    /** Lower case, no diacritics, "&" as "and", apostrophes dropped, other punctuation as spaces, no leading "the". */
    fun normalize(title: String): String {
        var t = Normalizer.normalize(title, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        t = t.lowercase(Locale.ROOT).replace("&", " and ").replace(Regex("['’‘`´]"), "")
        t = t.replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
        if (t.startsWith("the ")) t = t.removePrefix("the ")
        return t
    }

    /** A result's name without a trailing "(2010)", and that year. */
    fun splitYear(name: String): Pair<String, Int?> {
        val m = TRAILING_YEAR.find(name) ?: return name to null
        return name.substring(0, m.range.first) to m.groupValues[1].toInt()
    }

    /** The year a search result gives, if any. */
    fun yearOf(result: SearchResponse): Int? = when (result) {
        is MovieSearchResponse -> result.year
        is TvSeriesSearchResponse -> result.year
        is AnimeSearchResponse -> result.year
        else -> null
    }

    /** Whether a result of [tvType] can be a [stremioType] title: the same family, an anime either, unknown any. */
    fun sameFamily(tvType: TvType?, stremioType: String): Boolean {
        if (tvType == null || tvType == TvType.Anime) return true
        val family = StremioTypes.of(tvType)
        return family == stremioType || (stremioType == StremioTypes.MOVIE && tvType == TvType.AnimeMovie)
    }

    fun yearsAgree(a: Int?, b: Int?): Boolean = a == null || b == null || kotlin.math.abs(a - b) <= 1

    /** Whether [result] is [title] (a [stremioType]): same family, year within one when both have one, same name. */
    fun matches(result: SearchResponse, title: TitleInfo, stremioType: String): Boolean {
        if (!sameFamily(result.type, stremioType)) return false
        val (name, nameYear) = splitYear(result.name)
        if (!yearsAgree(yearOf(result) ?: nameYear, title.year)) return false
        val wanted = normalize(title.name)
        return wanted.isNotEmpty() && normalize(name) == wanted
    }

    /** Whether a loaded title still agrees (its type and year): a search result may not say. */
    fun agrees(loaded: LoadResponse, title: TitleInfo, stremioType: String): Boolean =
        sameFamily(loaded.type, stremioType) && yearsAgree(loaded.year, title.year)

    /** TvTypes an extension must list to be used for regular titles by default. */
    val FILM_TYPES = setOf(TvType.Movie.name, TvType.TvSeries.name, TvType.Anime.name, TvType.AsianDrama.name)

    /** Whether [api] has its own search (it overrides MainAPI's). Unknown (reflection fails): yes. */
    fun hasOwnSearch(api: MainAPI): Boolean = try {
        var c: Class<*>? = api.javaClass
        var found = false
        while (c != null && c != MainAPI::class.java && !found) {
            found = c.declaredMethods.any { it.name == "search" || it.name == "quickSearch" }
            c = c.superclass
        }
        found
    } catch (_: Throwable) {
        true
    }
}

/**
 * Which title of an extension a regular title is, per extension version and IMDb id: a match for 7 days, no match
 * for 1 day. Kept in one JSON file (at most [maxEntries], the oldest go first), written atomically.
 */
class MatchCache(
    private val file: File,
    private val clock: () -> Long,
    private val maxEntries: Int = 4000,
) {
    data class Entry(val key: String = "", val url: String? = null, val at: Long = 0)
    private data class Stored(val entries: List<Entry> = emptyList())

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }
    private val entries: LinkedHashMap<String, Entry> by lazy { read() }

    /** A match (an url), a known miss (null url), or nothing known (null). */
    @Synchronized
    fun get(key: String): Entry? {
        val entry = entries[key] ?: return null
        if (expired(entry)) {
            entries.remove(key)
            return null
        }
        return entry
    }

    @Synchronized
    fun put(key: String, url: String?) {
        entries.remove(key)
        entries[key] = Entry(key, url, clock())
        while (entries.size > maxEntries) entries.remove(entries.keys.first())
        write()
    }

    private fun expired(e: Entry) = clock() - e.at > if (e.url != null) MATCH_MS else MISS_MS

    private fun read(): LinkedHashMap<String, Entry> {
        val map = LinkedHashMap<String, Entry>()
        if (!file.isFile) return map
        try {
            mapper.readValue<Stored>(file).entries.sortedBy { it.at }.filter { !expired(it) }.forEach { map[it.key] = it }
        } catch (_: Exception) {
            // A damaged file is a cache: start again.
        }
        return map
    }

    private fun write() {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeBytes(mapper.writeValueAsBytes(Stored(entries.values.toList())))
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }
    }

    companion object {
        const val MATCH_MS = 7 * 24 * 60 * 60_000L
        const val MISS_MS = 24 * 60 * 60_000L
    }
}

/**
 * Streams of regular titles (IMDb ids) from an extension: Cinemeta gives the title and year, the extension is
 * searched for it, a result with the same normalized name, family and year (within one) is loaded (for an episode,
 * the episode found by season and number), and its links come from the add-on's shared link job. At most [permits]
 * extensions search and load at once (link searches then run as the engine's other ones do); one (extension, title)
 * is found once however many requests ask, and the answer is kept in [cache].
 */
class OtherTitles(
    private val service: ExtensionService,
    private val cinemeta: Cinemeta,
    private val cache: MatchCache,
    permits: Int,
    private val timings: OtherTitleTimings = OtherTitleTimings(),
) {
    private val gate = Semaphore(permits.coerceAtLeast(1))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val finding = ConcurrentHashMap<String, Deferred<Found>>()

    private sealed interface Found {
        data class Match(val url: String) : Found
        object NoMatch : Found
        /** Cinemeta or the extension could not be reached in time: not kept. */
        object Failed : Found
    }

    suspend fun streams(internalName: String, version: Int, type: String, id: String): AddonResponse {
        val ref = ImdbRef.parse(id) ?: return AddonResponse.notFound("unknown id")
        if (type != StremioTypes.MOVIE && type != StremioTypes.SERIES) return empty()
        if (type == StremioTypes.SERIES && (ref.season == null || ref.episode == null)) return empty()
        val key = "$internalName@$version|$type|${ref.imdbId}"
        val url = when (val cached = cache.get(key)) {
            null -> {
                // Started after it is in the map: its end removes it, which must not happen inside computeIfAbsent.
                val job = finding.computeIfAbsent(key) { k ->
                    scope.async(start = CoroutineStart.LAZY) { find(k, internalName, type, ref.imdbId) }
                }
                job.invokeOnCompletion { finding.remove(key, job) }
                job.start()
                when (val found = withTimeoutOrNull(timings.resolveMs) { job.await() }) {
                    null -> return AddonResponse.ok(mapOf("streams" to emptyList<Any>(), "partial" to true))
                    is Found.Match -> found.url
                    else -> null
                }
            }
            else -> cached.url
        } ?: return empty()
        return service.withAddon(internalName) { addon ->
            if (type == StremioTypes.MOVIE) {
                addon.streams(type, StremioIds.encode(internalName, url))
            } else {
                val loaded = addon.loadTitle(url, timings.loadMs)
                val data = loaded?.let { addon.episodeData(it, ref.season!!, ref.episode!!) }
                if (data == null) empty() else addon.streams(type, StremioIds.encode(internalName, data))
            }
        } ?: empty()
    }

    /** Finds [imdbId]'s title in the extension and keeps the answer under [key] (not when something failed). */
    private suspend fun find(key: String, internalName: String, type: String, imdbId: String): Found {
        val known = cinemeta.title(type, imdbId) ?: return Found.Failed
        val title = known.info
        val found = if (title == null) Found.NoMatch else gate.withPermit {
            service.withAddon(internalName) { addon ->
                // Null: no provider answered (all failed or timed out), which says nothing about the title.
                val results = addon.searchAll(title.name, timings.searchMs) ?: return@withAddon Found.Failed
                val candidates = results.filter { TitleMatch.matches(it, title, type) }.distinctBy { it.url }
                var failed = false
                for (candidate in candidates.take(MAX_CANDIDATES)) {
                    val loaded = addon.loadTitle(candidate.url, timings.loadMs)
                    if (loaded == null) {
                        failed = true
                        continue
                    }
                    if (TitleMatch.agrees(loaded, title, type)) return@withAddon Found.Match(candidate.url)
                }
                if (failed) Found.Failed else Found.NoMatch
            } ?: Found.Failed
        }
        when (found) {
            is Found.Match -> cache.put(key, found.url)
            Found.NoMatch -> cache.put(key, null)
            Found.Failed -> {}
        }
        return found
    }

    private fun empty() = AddonResponse.ok(mapOf("streams" to emptyList<Any>()))

    companion object {
        private const val MAX_CANDIDATES = 3
    }
}
