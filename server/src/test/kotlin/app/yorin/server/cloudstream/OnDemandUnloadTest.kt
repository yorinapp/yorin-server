package app.yorin.server.cloudstream

import app.yorin.cloudstream.admin.ApiException
import app.yorin.cloudstream.engine.Engine
import app.yorin.cloudstream.engine.Fetcher
import app.yorin.cloudstream.repo.StateStore
import app.yorin.cloudstream.stremio.StremioIds
import app.yorin.server.android.JvmContext
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.utils.extractorApis
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * On-demand loading with real class loaders ([JvmPluginLoader]): N fictional extensions with a cap of K, each loaded
 * from its own jar. Only K stay loaded, and an unloaded extension's class loader is collected (nothing keeps it:
 * CloudStream's provider and extractor lists, events, the engine's maps).
 */
class OnDemandUnloadTest {
    private lateinit var dir: File
    private val repoUrl = "https://repo.example.test/repo.json"
    private val count = 6
    private val cap = 2
    private val names = (1..count).map { "Fake$it" }
    private val files = HashMap<String, ByteArray>()

    private val fetcher = object : Fetcher {
        override suspend fun text(url: String): String = when (url) {
            repoUrl -> """{"name":"Fake","manifestVersion":1,"pluginLists":["plugins.json"]}"""
            "https://repo.example.test/plugins.json" -> files.keys.joinToString(prefix = "[", postfix = "]") {
                """{"name":"$it","internalName":"$it","url":"$it.cs3","version":1,"apiVersion":1,"status":1,"tvTypes":["Movie"],"language":"en"}"""
            }
            else -> throw ApiException(502, "HTTP 404 for $url")
        }

        override suspend fun download(url: String, dest: File, maxBytes: Long): String {
            val bytes = files[url.substringAfterLast('/').removeSuffix(".cs3")] ?: throw ApiException(502, "HTTP 404 for $url")
            dest.parentFile?.mkdirs()
            dest.writeBytes(bytes)
            return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        }
    }

    private lateinit var pluginJar: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("ondemand-unload").toFile()
        pluginJar = File(dir, "fake-plugin.jar")
        jarOf(System.getProperty("yorin.fakePlugin.classes").split(File.pathSeparator).map(::File).filter { it.isDirectory }, pluginJar)
        for (name in names) {
            val props = buildString {
                append("name=$name\n")
                // Fake1's links need Fake2's extractor.
                if (name == "Fake1") append("linkTo=https://cdn.fake2.example.test/v/7\n")
                if (name == "Fake2") append("extractorHost=https://cdn.fake2.example.test\n")
            }
            files[name] = cs3(name, props)
        }
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun cs3(name: String, props: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write("""{"name":"$name","pluginClassName":"app.yorin.fakeplugin.FakePlugin","version":1,"requiresResources":false}""".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("fake.properties"))
            zip.write(props.toByteArray())
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    private fun jarOf(dirs: List<File>, dest: File) {
        ZipOutputStream(dest.outputStream()).use { zip ->
            for (root in dirs) {
                root.walkTopDown().filter { it.isFile }.forEach { f ->
                    zip.putNextEntry(ZipEntry(f.relativeTo(root).invariantSeparatorsPath))
                    f.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }
    }

    /** A converter whose "converted" jar is the fake plugin's classes, put where it looks for each `.cs3`. */
    private class PreConverted(jars: File, private val pluginJar: File) {
        val converter = DexConverter(jars)
        fun prepare(cs3: File) {
            val target = converter.jarOf(cs3)
            target.parentFile.mkdirs()
            if (!target.isFile) pluginJar.copyTo(target)
        }
    }

    /** The class loader of [name]'s plugin while it is loaded, held weakly (no strong reference stays in this frame). */
    private suspend fun classLoaderOf(engine: Engine, name: String): WeakReference<ClassLoader> =
        WeakReference(engine.loadedPlugin(name)!!.plugin.javaClass.classLoader)

    private fun collected(refs: List<WeakReference<ClassLoader>>, atLeast: Int, timeoutMs: Long = 20_000): Int {
        val end = System.currentTimeMillis() + timeoutMs
        while (true) {
            System.gc()
            System.runFinalization()
            val gone = refs.count { it.get() == null }
            if (gone >= atLeast || System.currentTimeMillis() > end) return gone
            // Soft references and the like give way under pressure: make a little.
            runCatching { ByteArray(16 * 1024 * 1024) }
            Thread.sleep(100)
        }
    }

    @Test
    fun onlyTheCapStaysLoadedAndUnloadedClassLoadersAreCollected() = runBlocking {
        val context = JvmContext(File(dir, "data"))
        val pre = PreConverted(File(dir, "jars"), pluginJar)
        val loader = JvmPluginLoader(context, pre.converter)
        val extensions = File(dir, "extensions")
        // Each download lands in extensions/; the jar for it is put in place before the engine loads it.
        val preparing = object : Fetcher by fetcher {
            override suspend fun download(url: String, dest: File, maxBytes: Long): String =
                fetcher.download(url, dest, maxBytes).also { pre.prepare(dest) }
        }
        val engine = Engine(StateStore(File(dir, "state.json")), preparing, loader, extensions, maxLoaded = cap)
        engine.start()
        engine.addRepo(repoUrl)
        val refs = ArrayList<WeakReference<ClassLoader>>()
        for (name in names) {
            engine.install(repoUrl, name)
            refs += classLoaderOf(engine, name)
            assertTrue("at most $cap loaded", engine.loadedCount() <= cap)
        }
        // Every one used again, by a search: each loads anew, the oldest goes.
        for (name in names) {
            val reply = engine.withAddon(name) { it.catalog("movie", "a0s", mapOf("search" to "q")) }!!
            assertEquals(200, reply.status)
            refs += classLoaderOf(engine, name)
            assertTrue(engine.loadedCount() <= cap)
        }
        assertEquals(cap, engine.loadedCount())
        val mine = extensions.absolutePath
        assertEquals(cap, APIHolder.allProviders.count { it.sourcePlugin?.startsWith(mine) == true })

        // Each install and each use loaded it anew (the cap is below the count); only the last `cap` are loaded.
        val gone = collected(refs, atLeast = refs.size - cap)
        assertTrue("collected $gone of ${refs.size} class loaders, expected ${refs.size - cap}", gone >= refs.size - cap)
    }

    @Test
    fun anUnloadedExtensionsExtractorServesAnotherAndIsUnloadedAfter() = runBlocking {
        val pre = PreConverted(File(dir, "jars"), pluginJar)
        val loader = JvmPluginLoader(JvmContext(File(dir, "data")), pre.converter)
        val preparing = object : Fetcher by fetcher {
            override suspend fun download(url: String, dest: File, maxBytes: Long): String =
                fetcher.download(url, dest, maxBytes).also { pre.prepare(dest) }
        }
        val engine = Engine(StateStore(File(dir, "state.json")), preparing, loader, File(dir, "extensions"), maxLoaded = 1)
        engine.start()
        engine.addRepo(repoUrl)
        engine.install(repoUrl, "Fake2")
        engine.install(repoUrl, "Fake1")
        assertEquals(listOf("Fake1"), engine.loadedNames())
        assertTrue(extractorApis.none { it.javaClass.name == "app.yorin.fakeplugin.FakeHostExtractor" && it.sourcePlugin?.startsWith(dir.absolutePath) == true })

        val id = StremioIds.encode("Fake1", "https://fake1.example.test/ep/1")
        val reply = engine.withAddon("Fake1") { it.streams("series", id) }!!
        @Suppress("UNCHECKED_CAST")
        val streams = (reply.body as Map<String, Any?>)["streams"] as List<Map<String, Any?>>
        assertEquals(listOf("https://cdn.fake2.example.test/v/7/master.m3u8"), streams.map { it["url"] })
        assertEquals(listOf("Fake1"), engine.loadedNames())
        assertTrue(extractorApis.none { it.javaClass.name == "app.yorin.fakeplugin.FakeHostExtractor" && it.sourcePlugin?.startsWith(dir.absolutePath) == true })
    }
}
