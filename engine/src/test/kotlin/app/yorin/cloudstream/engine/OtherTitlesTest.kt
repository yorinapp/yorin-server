package app.yorin.cloudstream.engine

import app.yorin.cloudstream.admin.AdminApi
import app.yorin.cloudstream.admin.ApiException
import app.yorin.cloudstream.repo.StateStore
import app.yorin.cloudstream.server.Router
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Regular titles (IMDb ids) answered by extensions that search themselves for them. Every title is made up. */
class OtherTitlesTest {
    private lateinit var dir: File
    private val repoUrl = "https://repo.test/repo.json"
    private val cinemeta = "https://cinemeta.test"
    private val films = (1..6).map { "Film$it" }

    /** A made-up title on a made-up site. */
    data class Title(val name: String, val year: Int?, val type: TvType, val path: String)

    private val catalog = listOf(
        Title("Quiet Harbor", 2001, TvType.Movie, "/m/quiet-harbor"),
        Title("Quiet Harbor Returns", 2004, TvType.Movie, "/m/quiet-harbor-returns"),
        Title("Night and Lanterns", 2015, TvType.TvSeries, "/s/night-and-lanterns"),
        Title("Copper Valley", 1990, TvType.Movie, "/m/copper-valley-1990"),
    )

    private val fetcher = object : Fetcher {
        val texts = ConcurrentHashMap<String, String>()
        val calls = CopyOnWriteArrayList<String>()
        override suspend fun text(url: String): String {
            calls += url
            return texts[url] ?: throw ApiException(502, "HTTP 404 for $url")
        }
        override suspend fun download(url: String, dest: File, maxBytes: Long): String {
            val name = url.substringAfterLast('/').removeSuffix(".cs3")
            dest.parentFile?.mkdirs()
            dest.writeText("$name:plugin")
            return java.security.MessageDigest.getInstance("SHA-256").digest(dest.readBytes()).joinToString("") { "%02x".format(it) }
        }
    }

    /** Counts per extension, shared by every load of it. */
    class Counters {
        val searches = AtomicInteger()
        val loads = AtomicInteger()
    }

    /** Searches in progress across all extensions, and the most at once. */
    private val inSearch = AtomicInteger()
    @Volatile private var mostSearching = 0
    @Volatile private var searchGate: CompletableDeferred<Unit>? = null
    private val counters = ConcurrentHashMap<String, Counters>()

    private inner class FilmApi(override var name: String, private val count: Counters) : MainAPI() {
        override var mainUrl = "https://${name.lowercase()}.test"
        // "Channels" is a live-TV site: not used for regular titles by default.
        override val supportedTypes = if (name == "Channels") setOf(TvType.Live) else setOf(TvType.Movie, TvType.TvSeries)

        override suspend fun search(query: String, page: Int): SearchResponseList {
            count.searches.incrementAndGet()
            val now = inSearch.incrementAndGet()
            synchronized(this@OtherTitlesTest) { mostSearching = maxOf(mostSearching, now) }
            try {
                searchGate?.await()
                val words = query.lowercase().split(' ').filter { it.length > 3 }
                val hits = catalog.filter { t -> words.any { t.name.lowercase().contains(it) } }
                return newSearchResponseList(
                    hits.map { t ->
                        if (t.type == TvType.Movie) {
                            newMovieSearchResponse(t.name, mainUrl + t.path, t.type) { year = t.year }
                        } else {
                            newTvSeriesSearchResponse(t.name, mainUrl + t.path, t.type) { year = t.year }
                        }
                    },
                    hasNext = false,
                )
            } finally {
                inSearch.decrementAndGet()
            }
        }

        override suspend fun load(url: String): LoadResponse? {
            count.loads.incrementAndGet()
            val t = catalog.firstOrNull { url == mainUrl + it.path } ?: return null
            return if (t.type == TvType.Movie) {
                newMovieLoadResponse(t.name, url, t.type, "$url/play") { year = t.year }
            } else {
                val episodes = (1..2).flatMap { s -> (1..4).map { e -> newEpisode("$url/ep/$s-$e") { season = s; episode = e } } }
                newTvSeriesLoadResponse(t.name, url, t.type, episodes) { year = t.year }
            }
        }

        override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
            callback(newExtractorLink(name, name, "$data/video.m3u8"))
            return true
        }
    }

    private inner class Loader : PluginLoader {
        val loads = CopyOnWriteArrayList<String>()
        override fun load(file: File): LoadedPlugin {
            val k = file.readText().substringBefore(':')
            loads += k
            val plugin = object : BasePlugin() {}.also { it.filename = file.absolutePath }
            return LoadedPlugin(plugin, listOf(FilmApi(k, counters.computeIfAbsent(k) { Counters() })), false)
        }
        override fun unload(loaded: LoadedPlugin) {}
    }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("engine-other-titles-test").toFile()
        fetcher.texts[repoUrl] = """{"name":"Repo","manifestVersion":1,"pluginLists":["plugins.json"]}"""
        val plugins = films.map { it to "\"Movie\",\"TvSeries\"" } + listOf("Channels" to "\"Live\"")
        fetcher.texts["https://repo.test/plugins.json"] = plugins.joinToString(prefix = "[", postfix = "]") { (name, types) ->
            """{"name":"$name Site","internalName":"$name","url":"$name.cs3","version":1,"apiVersion":1,"status":1,"tvTypes":[$types],"language":"en"}"""
        }
        meta("movie", "tt0000001", """{"meta":{"name":"The Quiet Harbor","year":"2001","type":"movie"}}""")
        meta("series", "tt0000002", """{"meta":{"name":"Night & Lanterns","releaseInfo":"2015–2018","type":"series"}}""")
        meta("movie", "tt0000003", """{"meta":{"name":"Copper Valley","year":"2006","type":"movie"}}""")
        meta("movie", "tt0000004", """{"meta":{"name":"Quiet Harbor: Returns Again","year":"2004","type":"movie"}}""")
    }

    private fun meta(type: String, id: String, json: String) {
        fetcher.texts["$cinemeta/meta/$type/$id.json"] = json
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun engine(loader: PluginLoader = Loader(), max: Int = 10) = Engine(
        StateStore(File(dir, "state.json")), fetcher, loader, File(dir, "extensions"),
        maxLoaded = max, cinemetaUrl = cinemeta,
    )

    private suspend fun installed(which: List<String> = listOf("Film1"), max: Int = 10, loader: PluginLoader = Loader()): Engine {
        val e = engine(loader, max)
        e.start()
        e.addRepo(repoUrl)
        for (name in which) e.install(repoUrl, name)
        return e
    }

    @Suppress("UNCHECKED_CAST")
    private fun urls(body: Any?): List<Any?> = ((body as Map<String, Any?>)["streams"] as List<Map<String, Any?>>).map { it["url"] }

    @Test
    fun aMovieIsFoundByTitleAndYear() = runBlocking {
        val e = installed()
        val response = e.otherTitleStreams("Film1", "movie", "tt0000001")!!
        assertEquals(200, response.status)
        assertEquals(listOf("https://film1.test/m/quiet-harbor/play/video.m3u8"), urls(response.body))
    }

    @Test
    fun anEpisodeIsFoundBySeasonAndNumber() = runBlocking {
        val e = installed()
        val response = e.otherTitleStreams("Film1", "series", "tt0000002:2:3")!!
        assertEquals(listOf("https://film1.test/s/night-and-lanterns/ep/2-3/video.m3u8"), urls(response.body))
        // An episode the extension does not have: nothing.
        assertEquals(emptyList<Any>(), urls(e.otherTitleStreams("Film1", "series", "tt0000002:3:1")!!.body))
        // A movie id asked as a series: Cinemeta has no such series.
        assertEquals(emptyList<Any>(), urls(e.otherTitleStreams("Film1", "series", "tt0000001:1:1")!!.body))
    }

    @Test
    fun anotherYearIsNoMatch() = runBlocking {
        val e = installed()
        // The extension has "Copper Valley" (1990); this one is from 2006.
        assertEquals(emptyList<Any>(), urls(e.otherTitleStreams("Film1", "movie", "tt0000003")!!.body))
    }

    @Test
    fun anotherTitleIsNoMatch() = runBlocking {
        val e = installed()
        // The search finds "Quiet Harbor Returns" (2004), close but not the same name.
        assertEquals(emptyList<Any>(), urls(e.otherTitleStreams("Film1", "movie", "tt0000004")!!.body))
        assertEquals(1, counters.getValue("Film1").searches.get())
        // The miss is kept: asking again searches nothing.
        assertEquals(emptyList<Any>(), urls(e.otherTitleStreams("Film1", "movie", "tt0000004")!!.body))
        assertEquals(1, counters.getValue("Film1").searches.get())
    }

    @Test
    fun theMatchIsKeptAcrossRequestsAndRestarts() = runBlocking {
        val e = installed()
        e.otherTitleStreams("Film1", "movie", "tt0000001")
        e.otherTitleStreams("Film1", "movie", "tt0000001")
        assertEquals(1, counters.getValue("Film1").searches.get())
        val cinemetaCalls = fetcher.calls.count { it.startsWith(cinemeta) }
        assertEquals(1, cinemetaCalls)

        val again = engine().also { it.start() }
        val response = again.otherTitleStreams("Film1", "movie", "tt0000001")!!
        assertEquals(listOf("https://film1.test/m/quiet-harbor/play/video.m3u8"), urls(response.body))
        assertEquals("no second search after a restart", 1, counters.getValue("Film1").searches.get())
        assertEquals(cinemetaCalls, fetcher.calls.count { it.startsWith(cinemeta) })
    }

    @Suppress("UNCHECKED_CAST")
    private fun streamResource(manifest: Map<String, Any?>): Any? =
        (manifest["resources"] as List<Any?>).first { it == "stream" || (it as? Map<String, Any?>)?.get("name") == "stream" }

    @Test
    fun theManifestTakesImdbIdsOnlyWhenUsedForOtherTitles() = runBlocking {
        val loader = Loader()
        val e = installed(listOf("Film1", "Channels"), loader = loader)
        @Suppress("UNCHECKED_CAST")
        val stream = streamResource(e.manifest("Film1")!!) as Map<String, Any?>
        assertEquals(listOf("cs3:Film1:", "tt"), stream["idPrefixes"])
        assertEquals(listOf("movie", "series"), stream["types"])
        assertEquals(mapOf("useForOtherTitles" to true), e.manifest("Film1")!!["yorin"])

        // A live-TV extension is not used by default.
        assertEquals("stream", streamResource(e.manifest("Channels")!!))
        assertEquals(false, e.extensionSettings("Channels")!!.useForOtherTitles)
        assertEquals(false, e.addons().first { it.internalName == "Channels" }.useForOtherTitles)

        // Switched off: no "tt" in the manifest, and a request answers empty without loading or searching.
        val off = e.updateExtensionSettings("Film1", false)!!
        assertFalse(off.useForOtherTitles)
        assertTrue(off.useForOtherTitlesDefault)
        assertEquals("stream", streamResource(e.manifest("Film1")!!))
        val loadsBefore = loader.loads.size
        assertEquals(emptyList<Any>(), urls(e.otherTitleStreams("Film1", "movie", "tt0000001")!!.body))
        assertEquals(loadsBefore, loader.loads.size)
        assertNull(counters["Film1"]?.searches?.get()?.takeIf { it > 0 })

        // The setting is kept across restarts; null goes back to the default.
        val again = engine().also { it.start() }
        assertEquals(false, again.extensionSettings("Film1")!!.useForOtherTitles)
        assertEquals(true, again.updateExtensionSettings("Film1", null)!!.useForOtherTitles)
        assertNull(again.updateExtensionSettings("Unknown", true))
    }

    @Test
    fun atMostThreeExtensionsSearchAtOnce() = runBlocking {
        val e = installed(films, max = 10)
        val gate = CompletableDeferred<Unit>()
        searchGate = gate
        withTimeout(20_000) {
            val calls = films.map { name -> async { e.otherTitleStreams(name, "movie", "tt0000001")!! } }
            while (inSearch.get() < 3) delay(20)
            delay(300)
            assertEquals(3, inSearch.get())
            gate.complete(Unit)
            val answers = calls.awaitAll()
            assertTrue(answers.all { urls(it.body).size == 1 })
        }
        assertEquals(3, mostSearching)
    }

    @Test
    fun fewerSearchAtOnceWhenFewerExtensionsMayBeLoaded() = runBlocking {
        val e = installed(films.take(4), max = 2)
        val gate = CompletableDeferred<Unit>()
        searchGate = gate
        withTimeout(20_000) {
            val calls = films.take(4).map { name -> async { e.otherTitleStreams(name, "movie", "tt0000001")!! } }
            while (inSearch.get() < 2) delay(20)
            delay(300)
            assertEquals(2, inSearch.get())
            gate.complete(Unit)
            assertTrue(calls.awaitAll().all { urls(it.body).size == 1 })
        }
        assertEquals(2, mostSearching)
    }

    @Test
    fun theRouterAndAdminApiServeIt() = runBlocking {
        val e = installed()
        val token = "tok"
        val router = Router(token, e, AdminApi(e, "1", { "http://127.0.0.1/$token" }))
        val mapper = jacksonObjectMapper()
        val stream = router.route("GET", "/$token/x/Film1/stream/movie/tt0000001.json", emptyMap(), null)
        assertEquals(200, stream.status)
        assertEquals(listOf("https://film1.test/m/quiet-harbor/play/video.m3u8"), urls(mapper.readValue(stream.body, Map::class.java)))

        val set = router.route("POST", "/$token/extensions/Film1/settings", emptyMap(), """{"useForOtherTitles":false}""")
        assertEquals(200, set.status)
        assertEquals(
            mapOf("internalName" to "Film1", "useForOtherTitles" to false, "useForOtherTitlesDefault" to true),
            mapper.readValue(set.body, Map::class.java),
        )
        val get = router.route("GET", "/$token/extensions/Film1/settings", emptyMap(), null)
        assertEquals(set.body, get.body)
        assertEquals(400, router.route("POST", "/$token/extensions/Film1/settings", emptyMap(), """{"useForOtherTitles":"no"}""").status)
        assertEquals(404, router.route("GET", "/$token/extensions/Nope/settings", emptyMap(), null).status)
        val addons = router.route("GET", "/$token/addons", emptyMap(), null)
        assertTrue(addons.body.contains("\"useForOtherTitles\":false"))
        val none = router.route("GET", "/$token/x/Film1/stream/movie/tt0000001.json", emptyMap(), null)
        assertEquals("""{"streams":[]}""", none.body)
    }

    @Test
    fun titlesNormalize() {
        assertEquals("quiet harbor", TitleMatch.normalize("The Quiet Harbor"))
        assertEquals("night and lanterns", TitleMatch.normalize("Night & Lanterns"))
        assertEquals("cafe noir", TitleMatch.normalize("Café: Noir!"))
        assertEquals("oceans twelve", TitleMatch.normalize("Ocean's Twelve"))
        assertEquals("Quiet Harbor" to 2001, TitleMatch.splitYear("Quiet Harbor (2001)"))
        assertEquals(ImdbRef("tt0000002", 2, 3), ImdbRef.parse("tt0000002:2:3"))
        assertNull(ImdbRef.parse("tt12x"))
    }
}
