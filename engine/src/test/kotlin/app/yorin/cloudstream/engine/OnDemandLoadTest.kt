package app.yorin.cloudstream.engine

import app.yorin.cloudstream.admin.ApiException
import app.yorin.cloudstream.repo.StateStore
import app.yorin.cloudstream.stremio.StremioIds
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.extractorApis
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/** Extensions load when used, at most [Engine.maxLoaded] stay, and the index answers without loading. */
class OnDemandLoadTest {
    private lateinit var dir: File
    private val repoUrl = "https://repo.test/repo.json"
    private val names = (1..6).map { "Ext$it" }

    private val fetcher = object : Fetcher {
        val texts = HashMap<String, String>()
        override suspend fun text(url: String) = texts[url] ?: throw ApiException(502, "HTTP 404 for $url")
        override suspend fun download(url: String, dest: File, maxBytes: Long): String {
            val name = url.substringAfterLast('/').removeSuffix(".cs3")
            val bytes = "$name:plugin".toByteArray()
            dest.parentFile?.mkdirs()
            dest.writeBytes(bytes)
            return java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        }
    }

    /** An extractor for links on [mainUrl]: each gives one link. */
    private class HostExtractor(override val name: String, override val mainUrl: String) : ExtractorApi() {
        override val requiresReferer = false
        override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
            callback(newExtractorLink(name, name, "$url/video.m3u8"))
        }
    }

    /** A provider whose links are [linkTo] (an url some extractor has to resolve), via loadExtractor. */
    private class LinkingApi(override var name: String, private val linkTo: String?) : MainAPI() {
        override var mainUrl = "https://${name.lowercase()}.test"
        override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

        override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
            val target = linkTo ?: return false
            return loadExtractor(target, null, subtitleCallback, callback)
        }
    }

    /**
     * Loads "<name>:..." files. [extractorHosts]: the extractor an extension registers (as CloudStream's
     * registerExtractorAPI does); [linkTargets]: the url its links point to.
     */
    private class Loader(
        val extractorHosts: Map<String, String> = emptyMap(),
        val linkTargets: Map<String, String> = emptyMap(),
        val noSources: Set<String> = emptySet(),
    ) : PluginLoader {
        val loads = CopyOnWriteArrayList<String>()
        val unloads = CopyOnWriteArrayList<String>()
        val current = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        @Volatile var mostAtOnce = 0

        private val keys = java.util.concurrent.ConcurrentHashMap<String, String>()

        override fun load(file: File): LoadedPlugin {
            val k = file.readText().substringBefore(':')
            keys[file.absolutePath] = k
            loads += k
            current += k
            mostAtOnce = maxOf(mostAtOnce, current.size)
            val plugin = object : BasePlugin() {}.also { it.filename = file.absolutePath }
            extractorHosts[k]?.let { host ->
                extractorApis.add(HostExtractor("$k host", host).also { it.sourcePlugin = file.absolutePath })
            }
            val apis = if (k in noSources) emptyList() else listOf(LinkingApi(k, linkTargets[k]))
            return LoadedPlugin(plugin, apis, false)
        }

        override fun unload(loaded: LoadedPlugin) {
            val file = loaded.plugin.filename ?: return
            val k = keys[file] ?: return
            unloads += k
            current -= k
            extractorApis.withLock { extractorApis.removeAll { it.sourcePlugin == file } }
        }
    }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("engine-ondemand-test").toFile()
        fetcher.texts[repoUrl] = """{"name":"Repo","manifestVersion":1,"pluginLists":["plugins.json"]}"""
        fetcher.texts["https://repo.test/plugins.json"] = (names + listOf("Host", "Pack")).joinToString(prefix = "[", postfix = "]") {
            """{"name":"$it Site","internalName":"$it","url":"$it.cs3","version":1,"apiVersion":1,"status":1,"tvTypes":["Movie"],"language":"en"}"""
        }
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
        // Stand-ins of engines of this test stay in the global list otherwise.
        extractorApis.withLock { extractorApis.removeAll { it is OnDemandExtractor || it is HostExtractor } }
    }

    private fun engine(loader: PluginLoader, max: Int, eager: Boolean = false) =
        Engine(StateStore(File(dir, "state.json")), fetcher, loader, File(dir, "extensions"), maxLoaded = max, eagerLoad = eager)

    private suspend fun installed(loader: PluginLoader, max: Int, which: List<String> = names): Engine {
        val e = engine(loader, max)
        e.start()
        e.addRepo(repoUrl)
        for (name in which) e.install(repoUrl, name)
        return e
    }

    @Test
    fun atMostTheCapStaysLoadedAndTheLeastRecentlyUsedGoesFirst() = runBlocking {
        val loader = Loader()
        val e = installed(loader, max = 2)
        assertEquals(2, e.loadedCount())
        assertEquals(listOf("Ext5", "Ext6"), e.loadedNames())
        assertTrue(loader.mostAtOnce <= 2)

        for (name in names) assertNotNull(e.withAddon(name) { it.catalog("movie", "a0s", mapOf("search" to "x")) })
        assertEquals(2, e.loadedCount())
        assertEquals(listOf("Ext5", "Ext6"), e.loadedNames())
        assertTrue(loader.mostAtOnce <= 2)
        // Using one moves it to the end: the other goes next.
        e.withAddon("Ext5") {}
        e.withAddon("Ext1") {}
        assertEquals(listOf("Ext5", "Ext1"), e.loadedNames())
        assertEquals(names.size, e.addons().size)
    }

    @Test
    fun aRestartLoadsNothingAndServesManifestsFromTheIndex() = runBlocking {
        val first = installed(Loader(), max = 2)
        val manifests = names.associateWith { first.manifest(it) }

        val loader = Loader()
        val second = engine(loader, max = 2).also { it.start() }
        assertEquals(0, second.loadedCount())
        assertTrue(loader.loads.isEmpty())
        assertEquals(names, second.addons().map { it.internalName })
        for (name in names) assertEquals(manifests[name], second.manifest(name))
        assertTrue(second.repos(false).single().extensions.filter { it.installedVersion != null }.all { it.error == null })
        assertTrue("manifests and lists load nothing", loader.loads.isEmpty())

        // A request loads only its own.
        val response = second.withAddon("Ext3") { it.catalog("movie", "a0s", mapOf("search" to "x")) }
        assertEquals(200, response!!.status)
        assertEquals(listOf("Ext3"), loader.loads.toList())
    }

    @Test
    fun anExtensionInUseIsNotUnloadedAndANewOneWaitsForASlot() = runBlocking {
        installed(Loader(), max = 1)
        val loader = Loader()
        val e = engine(loader, max = 1).also { it.start() }
        withTimeout(15_000) {
            val holding = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val first = async { e.withAddon("Ext1") { holding.complete(Unit); release.await() } }
            holding.await()
            val second = async { e.withAddon("Ext2") { "done" } }
            delay(300)
            assertFalse("Ext2 waits while Ext1 is in use", second.isCompleted)
            assertEquals(listOf("Ext1"), e.loadedNames())
            release.complete(Unit)
            first.await()
            assertEquals("done", second.await())
            assertEquals(listOf("Ext2"), e.loadedNames())
            assertEquals(1, loader.mostAtOnce)
        }
    }

    @Test
    fun concurrentRequestsForOneExtensionLoadItOnce() = runBlocking {
        installed(Loader(), max = 2)
        val loader = Loader()
        val e = engine(loader, max = 2).also { it.start() }
        val calls = (1..8).map { async { e.withAddon("Ext4") { it.internalName } } }
        assertEquals(List(8) { "Ext4" }, calls.map { it.await() })
        assertEquals(listOf("Ext4"), loader.loads.toList())
    }

    @Test
    fun anExtractorOfAnUnloadedExtensionLoadsItWhenAnotherNeedsIt() = runBlocking {
        val loader = Loader(
            extractorHosts = mapOf("Host" to "https://files.host.test"),
            linkTargets = mapOf("Ext1" to "https://files.host.test/e/42"),
        )
        // Host is installed first, then Ext1 and Ext2: with one slot, Host is unloaded by the time Ext1 runs.
        val e = installed(loader, max = 1, which = listOf("Host", "Ext1", "Ext2"))
        assertFalse("Host" in e.loadedNames())

        val id = StremioIds.encode("Ext1", "https://ext1.test/ep/1")
        val response = e.withAddon("Ext1") { it.streams("series", id) }!!
        assertEquals(200, response.status)
        @Suppress("UNCHECKED_CAST")
        val streams = (response.body as Map<String, Any?>)["streams"] as List<Map<String, Any?>>
        assertEquals(listOf("https://files.host.test/e/42/video.m3u8"), streams.map { it["url"] })
        // Host was loaded for the call, then the engine went back to one loaded extension.
        assertEquals(2, loader.loads.count { it == "Host" })
        assertEquals(1, e.loadedCount())

        // After a restart the stand-in comes from the index, without loading Host first.
        val restarted = Loader(loader.extractorHosts, loader.linkTargets)
        val again = engine(restarted, max = 1).also { it.start() }
        val second = again.withAddon("Ext1") { it.streams("series", id) }!!
        @Suppress("UNCHECKED_CAST")
        assertEquals(1, ((second.body as Map<String, Any?>)["streams"] as List<*>).size)
        assertEquals(listOf("Ext1", "Host"), restarted.loads.toList())
    }

    @Test
    fun anExtensionWithOnlyExtractorsIsNoAddonButItsExtractorsServeOthers() = runBlocking {
        val loader = Loader(
            extractorHosts = mapOf("Pack" to "https://pack.host.test"),
            linkTargets = mapOf("Ext1" to "https://pack.host.test/v/1"),
            noSources = setOf("Pack"),
        )
        val e = installed(loader, max = 1, which = listOf("Pack", "Ext1"))
        assertEquals(listOf("Ext1"), e.addons().map { it.internalName })
        assertTrue(e.repos(false).single().extensions.first { it.internalName == "Pack" }.error!!.contains("no sources"))
        val id = StremioIds.encode("Ext1", "https://ext1.test/ep/1")
        val response = e.withAddon("Ext1") { it.streams("series", id) }!!
        @Suppress("UNCHECKED_CAST")
        assertEquals(1, ((response.body as Map<String, Any?>)["streams"] as List<*>).size)
    }

    @Test
    fun installsWithoutAnIndexAreIndexedInTheBackgroundOneAtATime() = runBlocking {
        installed(Loader(), max = 2)
        File(dir, Engine.INDEX_FILE).delete()
        val loader = Loader()
        val e = engine(loader, max = 2)
        e.start(inBackground = true)
        assertEquals(names, e.addons().map { it.internalName })
        withTimeout(15_000) { e.awaitIndexed() }
        assertEquals(names, loader.loads.toList())
        assertEquals(2, e.loadedCount())
        assertTrue(loader.mostAtOnce <= 2)
        assertTrue(File(dir, Engine.INDEX_FILE).readText().contains("\"Ext6\""))
    }

    @Test
    fun eagerLoadKeepsTheOldBehaviour() = runBlocking {
        installed(Loader(), max = 2)
        val loader = Loader()
        val e = engine(loader, max = 2, eager = true).also { it.start() }
        assertEquals(Int.MAX_VALUE, e.maxLoaded)
        assertEquals(names.size, e.loadedCount())
        assertEquals(names, loader.loads.toList())
        for (name in names) e.withAddon(name) {}
        assertTrue(loader.unloads.isEmpty())
    }

    @Test
    fun uninstallingALoadedOneUnloadsItAndForgetsItsIndexEntry() = runBlocking {
        val loader = Loader(extractorHosts = mapOf("Host" to "https://files.host.test"))
        val e = installed(loader, max = 3, which = listOf("Host", "Ext1"))
        assertTrue(extractorApis.any { it is OnDemandExtractor && it.owner == "Host" })
        assertTrue(e.uninstall("Host"))
        assertFalse("Host" in e.loadedNames())
        assertTrue(loader.unloads.contains("Host"))
        assertFalse(extractorApis.any { it is OnDemandExtractor && it.owner == "Host" })
        assertFalse(File(dir, Engine.INDEX_FILE).readText().contains("\"Host\""))
        assertNull(e.manifest("Host"))
    }
}
