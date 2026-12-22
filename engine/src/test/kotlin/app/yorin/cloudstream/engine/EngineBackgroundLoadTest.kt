package app.yorin.cloudstream.engine

import app.yorin.cloudstream.admin.ApiException
import app.yorin.cloudstream.repo.StateStore
import app.yorin.cloudstream.stremio.FakeApi
import com.lagradost.cloudstream3.plugins.BasePlugin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Which extensions an engine start loads first, and that nothing else waits behind a long conversion. */
class EngineBackgroundLoadTest {
    private lateinit var dir: File
    private val repoUrl = "https://repo.test/repo.json"
    private val files = HashMap<String, ByteArray>()
    private val texts = HashMap<String, String>()

    private val fetcher = object : Fetcher {
        override suspend fun text(url: String) = texts[url] ?: throw ApiException(502, "HTTP 404 for $url")
        override suspend fun download(url: String, dest: File, maxBytes: Long): String {
            val bytes = files[url] ?: throw ApiException(502, "HTTP 404 for $url")
            dest.parentFile?.mkdirs()
            dest.writeBytes(bytes)
            return java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        }
    }

    /** Loads of the files named in [convertsFor] are "conversions": not ready, and they wait for [release]. */
    private class Loader : PluginLoader {
        val order = CopyOnWriteArrayList<String>()
        val converts = HashSet<String>()
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        var blockOn: String? = null

        private fun key(file: File) = file.readText().substringBefore(':')

        override fun isReady(file: File) = key(file) !in converts

        override fun load(file: File): LoadedPlugin {
            val k = key(file)
            if (k == blockOn) {
                started.countDown()
                check(release.await(20, TimeUnit.SECONDS)) { "never released" }
            }
            order += k
            return LoadedPlugin(object : BasePlugin() {}.also { it.filename = file.absolutePath }, listOf(FakeApi()), false)
        }

        override fun unload(loaded: LoadedPlugin) {}
    }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("engine-bg-test").toFile()
        texts[repoUrl] = """{"name":"Repo","description":"d","manifestVersion":1,"pluginLists":["plugins.json"]}"""
        // Big and small convert; Cached does not. Installed in this order: Big, Cached, Small.
        val sizes = mapOf("Big" to 5000, "Cached" to 3000, "Small" to 10)
        texts["https://repo.test/plugins.json"] = sizes.keys.joinToString(prefix = "[", postfix = "]") {
            """{"name":"$it","internalName":"$it","url":"$it.cs3","version":1,"apiVersion":1,"status":1,"tvTypes":["Movie"],"language":"en"}"""
        }
        for ((name, size) in sizes) files["https://repo.test/$name.cs3"] = ("$name:" + "x".repeat(size)).toByteArray()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun engine(loader: PluginLoader) =
        Engine(StateStore(File(dir, "state.json")), fetcher, loader, File(dir, "extensions"))

    private suspend fun installAll() {
        val first = engine(Loader())
        first.start()
        first.addRepo(repoUrl)
        for (name in listOf("Big", "Cached", "Small")) first.install(repoUrl, name)
        // As installed by an engine before the index: each is loaded once at start to index it.
        File(dir, Engine.INDEX_FILE).delete()
    }

    @Test
    fun cachedOnesLoadFirstThenTheOthersSmallestFirst() = runBlocking {
        installAll()
        val loader = Loader().also { it.converts += setOf("Big", "Small") }
        val e = engine(loader)
        e.start(inBackground = true)
        // Everything is listed at once.
        assertEquals(setOf("Big", "Cached", "Small"), e.addons().map { it.internalName }.toSet())
        e.awaitIndexed()
        assertEquals(listOf("Cached", "Small", "Big"), loader.order.toList())
        assertNotNull(e.addon("Big"))
    }

    @Test
    fun theEngineServesWhileOneConverts() = runBlocking {
        installAll()
        val loader = Loader().also { it.converts += "Big"; it.blockOn = "Big" }
        val e = engine(loader)
        withTimeout(10_000) {
            e.start(inBackground = true)
            assertTrue(loader.started.await(10, TimeUnit.SECONDS))
            // Big is converting; the others are loaded and answer, and state calls do not wait for it.
            assertNotNull(e.addon("Cached"))
            assertNotNull(e.addon("Small"))
            assertEquals(3, e.addons().size)
            assertEquals(3, e.repos(false).single().extensions.size)
            assertTrue(e.uninstall("Small"))
            assertNull(e.currentActivity()?.takeIf { it.extension != "Big" })
            assertEquals("Big", e.currentActivity()?.extension)
            loader.release.countDown()
            assertNotNull(e.addon("Big"))
        }
        assertEquals(listOf("Cached", "Small", "Big"), loader.order.toList())
    }
}
