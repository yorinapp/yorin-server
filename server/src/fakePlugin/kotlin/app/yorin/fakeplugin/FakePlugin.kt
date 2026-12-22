package app.yorin.fakeplugin

import android.content.Context
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.util.Properties
import java.util.concurrent.Executors
import java.util.zip.ZipFile

/**
 * A fictional CloudStream extension for the server's on-demand loading tests, loaded from a jar by its own class
 * loader (never on the test class path). What it registers comes from `fake.properties` in its `.cs3`: a provider
 * named `name`, whose links point at `linkTo` (resolved with loadExtractor), and an extractor for `extractorHost`.
 */
class FakePlugin : Plugin() {
    /** Some weight, as a real extension's classes and state have, so a class loader that stays shows in the heap. */
    @Suppress("unused")
    private val ballast = ByteArray(2 * 1024 * 1024)

    override fun load(context: Context) {
        val props = ZipFile(filename!!).use { zip ->
            Properties().apply { zip.getInputStream(zip.getEntry("fake.properties")).use { load(it) } }
        }
        val name = props.getProperty("name")
        registerMainAPI(FakeSiteApi(name, props.getProperty("linkTo")))
        props.getProperty("extractorHost")?.let { registerExtractorAPI(FakeHostExtractor("$name host", it)) }
        // Real extensions subscribe to events like this; an unload has to drop the observer.
        MainActivity.afterPluginsLoadedEvent += ::onPluginsLoaded
        // And they start pool threads that outlive them (here a pool of their own, its worker idle for good, as a
        // shared pool's worker started from their code is): the thread keeps the security context it started in.
        Executors.newFixedThreadPool(1).execute(Thread())
    }

    private fun onPluginsLoaded(@Suppress("UNUSED_PARAMETER") forceReload: Boolean) {}
}

class FakeSiteApi(override var name: String, private val linkTo: String?) : MainAPI() {
    override var mainUrl = "https://${name.lowercase()}.example.test"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override suspend fun search(query: String, page: Int): SearchResponseList =
        newSearchResponseList(listOf(newMovieSearchResponse("$name: $query", "$mainUrl/movie/1", TvType.Movie)), hasNext = false)

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = linkTo?.let { loadExtractor(it, null, subtitleCallback, callback) } ?: false
}

class FakeHostExtractor(override val name: String, override val mainUrl: String) : ExtractorApi() {
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        callback(newExtractorLink(name, name, "$url/master.m3u8"))
    }
}
