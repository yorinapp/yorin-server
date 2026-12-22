package app.yorin.cloudstream.engine

import app.yorin.cloudstream.admin.ApiException
import app.yorin.cloudstream.repo.StateStore
import app.yorin.cloudstream.stremio.FakeApi
import com.lagradost.cloudstream3.plugins.BasePlugin
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

private class FakeFetcher : Fetcher {
    val texts = HashMap<String, String>()
    val files = HashMap<String, ByteArray>()
    val requested = mutableListOf<String>()

    override suspend fun text(url: String): String {
        requested += url
        return texts[url] ?: throw ApiException(502, "HTTP 404 for $url")
    }

    override suspend fun download(url: String, dest: File, maxBytes: Long): String {
        requested += url
        val bytes = files[url] ?: throw ApiException(502, "HTTP 404 for $url")
        if (bytes.size > maxBytes) throw ApiException(502, "too large")
        dest.parentFile?.mkdirs()
        dest.writeBytes(bytes)
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

private class FakeLoader : PluginLoader {
    val loaded = mutableListOf<String>()
    val unloaded = mutableListOf<String>()
    var settings = false

    override fun load(file: File): LoadedPlugin {
        val text = file.readText()
        if (text.startsWith("BROKEN")) throw IllegalStateException("ClassNotFoundException: com.example.Missing")
        if (text.startsWith("OOM")) throw OutOfMemoryError("Java heap space")
        if (text.startsWith("DEEP")) throw StackOverflowError()
        if (text.startsWith("EMPTY")) return LoadedPlugin(object : BasePlugin() {}, emptyList(), false)
        loaded += file.name
        val plugin = object : BasePlugin() {}.also { it.filename = file.absolutePath }
        return LoadedPlugin(plugin, listOf(FakeApi()), settings)
    }

    override fun unload(loaded: LoadedPlugin) {
        unloaded += loaded.plugin.filename ?: "?"
    }
}

class EngineTest {
    private lateinit var dir: File
    private val fetcher = FakeFetcher()
    private val loader = FakeLoader()
    private var now = 1_000_000L

    private val repoUrl = "https://repo.test/repo.json"

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("engine-test").toFile()
        fetcher.texts[repoUrl] = """{"name":"Repo","description":"d","manifestVersion":1,"pluginLists":["plugins.json"]}"""
        fetcher.texts["https://repo.test/plugins.json"] = pluginList(version = 1)
        fetcher.files["https://repo.test/Fake.cs3"] = "PLUGIN-1".toByteArray()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun sha(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun pluginList(version: Int, hash: String? = null, extra: String = "") =
        """[{"name":"Fake Site","internalName":"FakeProvider","url":"Fake.cs3","version":$version,"apiVersion":1,"status":1,
            "tvTypes":["Movie"],"language":"en","description":"about"${if (hash != null) ""","fileHash":"$hash"""" else ""}}$extra]"""

    private fun engine(): Engine = Engine(StateStore(File(dir, "state.json")), fetcher, loader, File(dir, "extensions"), { now })
        .also { runBlocking { it.start() } }

    @Test
    fun addingARepositoryListsItsCs3Extensions() = runBlocking {
        val e = engine()
        val repo = e.addRepo(repoUrl)
        assertEquals("Repo", repo.name)
        val ext = repo.extensions.single()
        assertEquals("FakeProvider", ext.internalName)
        assertEquals(1, ext.version)
        assertNull(ext.installedVersion)
        assertEquals(listOf("Movie"), ext.tvTypes)
        // The relative plugin url was resolved against the list.
        assertEquals(1, e.repos(false).size)
    }

    @Test
    fun aCloudStreamLinkIsAccepted() = runBlocking {
        assertEquals(repoUrl, engine().addRepo("cloudstreamrepo://repo.test/repo.json").url)
    }

    @Test
    fun aRepositoryWithoutPluginListsIsRejected() = runBlocking {
        fetcher.texts[repoUrl] = """{"name":"x"}"""
        try {
            engine().addRepo(repoUrl)
            fail("expected 400")
        } catch (e: ApiException) {
            assertEquals(400, e.status)
        }
    }

    @Test
    fun aRepositoryOfOtherPluginsIsRejected() = runBlocking {
        fetcher.texts["https://repo.test/plugins.json"] = """[{"name":"x","internalName":"X","url":"https://repo.test/X.zip","version":1}]"""
        try {
            engine().addRepo(repoUrl)
            fail("expected 400")
        } catch (e: ApiException) {
            assertEquals(400, e.status)
        }
    }

    @Test
    fun unreachableRepositoryIs502() = runBlocking {
        try {
            engine().addRepo("https://nowhere.test/repo.json")
            fail("expected 502")
        } catch (e: ApiException) {
            assertEquals(502, e.status)
        }
    }

    @Test
    fun installDownloadsLoadsAndExposesTheAddon() = runBlocking {
        val e = engine()
        e.addRepo(repoUrl)
        val ext = e.install(repoUrl, "FakeProvider")
        assertEquals(1, ext.installedVersion)
        assertNull(ext.error)
        assertEquals(1, loader.loaded.size)
        assertEquals(listOf("FakeProvider"), e.addons().map { it.internalName })
        assertNotNull(e.addon("FakeProvider"))
        assertNull(e.addon("Other"))
        assertEquals(1, File(dir, "extensions").listFiles()!!.size)
    }

    /** An iOS app update moves the app's data folder: installs, also ones saved with a full path, still load. */
    @Test
    fun installedExtensionsLoadAfterTheDataFolderMoves() = runBlocking {
        val first = engine()
        first.addRepo(repoUrl)
        first.install(repoUrl, "FakeProvider")
        val state = File(dir, "state.json")
        val saved = state.readText()
        val name = File(dir, "extensions").listFiles()!!.single().name
        assertTrue(saved.contains("\"$name\""))
        // What older engines saved: the full path in the old folder.
        state.writeText(saved.replace("\"$name\"", "\"${File(File(dir, "extensions"), name).absolutePath}\""))

        val moved = Files.createTempDirectory("engine-moved").toFile()
        dir.copyRecursively(moved, overwrite = true)
        dir.deleteRecursively()
        dir = moved

        val second = engine()
        assertEquals(listOf("FakeProvider"), second.addons().map { it.internalName })
        assertNull(second.repos(false).single().extensions.single().error)
    }

    @Test
    fun installedExtensionsAreListedAfterARestartAndLoadWhenUsed() = runBlocking {
        val first = engine()
        first.addRepo(repoUrl)
        first.install(repoUrl, "FakeProvider")

        val second = engine()
        // The index lists it; nothing loads until a request needs it.
        assertEquals(1, loader.loaded.size)
        assertEquals(listOf("FakeProvider"), second.addons().map { it.internalName })
        val ext = second.repos(false).single().extensions.single()
        assertEquals(1, ext.installedVersion)
        assertNotNull(second.addon("FakeProvider"))
        assertEquals(2, loader.loaded.size)
    }

    @Test
    fun withoutAnIndexInstalledExtensionsAreLoadedAgainAfterARestart() = runBlocking {
        val first = engine()
        first.addRepo(repoUrl)
        first.install(repoUrl, "FakeProvider")
        File(dir, Engine.INDEX_FILE).delete()

        val second = engine()
        assertEquals(2, loader.loaded.size)
        assertEquals(listOf("FakeProvider"), second.addons().map { it.internalName })
        assertTrue(File(dir, Engine.INDEX_FILE).isFile)
    }

    @Test
    fun loadingInTheBackgroundAnswersAtOnceAndKeepsTheAddonListed() = runBlocking {
        val first = engine()
        first.addRepo(repoUrl)
        first.install(repoUrl, "FakeProvider")

        val second = Engine(StateStore(File(dir, "state.json")), fetcher, loader, File(dir, "extensions"), { now })
        second.start(inBackground = true)
        // Listed while it loads, so the app doesn't drop its add-on; a request for it waits for the load.
        assertEquals(listOf("FakeProvider"), second.addons().map { it.internalName })
        assertNotNull(second.addon("FakeProvider"))
        assertEquals(2, loader.loaded.size)
    }

    @Test
    fun aSecondInstallOfTheSameExtensionWaitsForTheFirst() = runBlocking {
        val e = engine()
        e.addRepo(repoUrl)
        val both = listOf(
            async(kotlinx.coroutines.Dispatchers.Default) { e.install(repoUrl, "FakeProvider") },
            async(kotlinx.coroutines.Dispatchers.Default) { e.install(repoUrl, "FakeProvider") },
        ).map { it.await() }
        assertEquals(1, both.map { it.internalName }.distinct().size)
        assertEquals(listOf("FakeProvider"), e.addons().map { it.internalName })
    }

    @Test
    fun hashMismatchStillInstalls() = runBlocking {
        fetcher.texts["https://repo.test/plugins.json"] = pluginList(1, hash = "sha256-" + "0".repeat(64))
        val e = engine()
        e.addRepo(repoUrl)
        assertEquals(1, e.install(repoUrl, "FakeProvider").installedVersion)
        assertEquals(1, File(dir, "extensions").listFiles()?.size ?: 0)
        assertEquals(listOf("FakeProvider"), e.addons().map { it.internalName })
    }

    @Test
    fun anEmptyDownloadIsRefused() = runBlocking {
        fetcher.files["https://repo.test/Fake.cs3"] = ByteArray(0)
        val e = engine()
        e.addRepo(repoUrl)
        try {
            e.install(repoUrl, "FakeProvider")
            fail("expected an error")
        } catch (ex: ApiException) {
            assertEquals(502, ex.status)
        }
        assertTrue(loader.loaded.isEmpty())
        assertEquals(0, File(dir, "extensions").listFiles()?.size ?: 0)
    }

    @Test
    fun aDownloadFarBelowTheDeclaredSizeIsRefused() = runBlocking {
        fetcher.texts["https://repo.test/plugins.json"] =
            pluginList(1).replace(""""version":1""", """"version":1,"fileSize":1000""")
        val e = engine()
        e.addRepo(repoUrl)
        try {
            e.install(repoUrl, "FakeProvider")
            fail("expected an error")
        } catch (ex: ApiException) {
            assertEquals(502, ex.status)
        }
        assertEquals(0, File(dir, "extensions").listFiles()?.size ?: 0)
    }

    @Test
    fun aDownloadNearTheDeclaredSizeInstalls() = runBlocking {
        fetcher.texts["https://repo.test/plugins.json"] =
            pluginList(1).replace(""""version":1""", """"version":1,"fileSize":8""")
        val e = engine()
        e.addRepo(repoUrl)
        assertEquals(1, e.install(repoUrl, "FakeProvider").installedVersion)
    }

    @Test
    fun matchingHashInstalls() = runBlocking {
        fetcher.texts["https://repo.test/plugins.json"] = pluginList(1, hash = "sha256-" + sha("PLUGIN-1"))
        val e = engine()
        e.addRepo(repoUrl)
        assertEquals(1, e.install(repoUrl, "FakeProvider").installedVersion)
    }

    @Test
    fun loadFailureIsReportedInTheExtension() = runBlocking {
        fetcher.files["https://repo.test/Fake.cs3"] = "BROKEN".toByteArray()
        val e = engine()
        e.addRepo(repoUrl)
        val ext = e.install(repoUrl, "FakeProvider")
        assertEquals(1, ext.installedVersion)
        assertTrue(ext.error!!.contains("ClassNotFoundException"))
        assertTrue(e.addons().isEmpty())
        assertEquals(ext.error, e.repos(false).single().extensions.single().error)
    }

    @Test
    fun outOfMemoryWhileLoadingFailsThatExtensionOnlyAndTheEngineKeepsServing() = runBlocking {
        fetcher.files["https://repo.test/Fake.cs3"] = "OOM".toByteArray()
        val e = engine()
        e.addRepo(repoUrl)
        val ext = e.install(repoUrl, "FakeProvider")
        assertEquals(Engine.TOO_LARGE, ext.error)
        assertTrue(e.addons().isEmpty())
        // The engine still installs the next one.
        fetcher.files["https://repo.test/Fake.cs3"] = "PLUGIN-2".toByteArray()
        fetcher.texts["https://repo.test/plugins.json"] = pluginList(version = 2)
        val again = e.update(repoUrl, "FakeProvider")
        assertNull(again.error)
        assertEquals(1, e.addons().size)
        assertNull(e.currentActivity())
    }

    @Test
    fun reinstallingTheSameVersionWithAMatchingHashDoesNotDownloadAgain() = runBlocking {
        val bytes = "PLUGIN-1".toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        fetcher.texts["https://repo.test/plugins.json"] = pluginList(version = 1, hash = hash)
        val e = engine()
        e.addRepo(repoUrl)
        e.install(repoUrl, "FakeProvider")
        e.install(repoUrl, "FakeProvider")
        assertEquals(1, fetcher.requested.count { it.endsWith("Fake.cs3") })
        assertEquals(1, e.addons().size)
    }

    @Test
    fun theStatusNamesThePhaseOfAnInstallInProgress() = runBlocking {
        val inDownload = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = object : Fetcher by fetcher {
            override suspend fun download(url: String, dest: File, maxBytes: Long): String {
                inDownload.complete(Unit)
                release.await()
                return fetcher.download(url, dest, maxBytes)
            }
        }
        val e = Engine(StateStore(File(dir, "state.json")), slow, loader, File(dir, "extensions"), { now }).also { it.start() }
        e.addRepo(repoUrl)
        assertNull(e.currentActivity())
        val install = async { e.install(repoUrl, "FakeProvider") }
        inDownload.await()
        val busy = e.currentActivity()!!
        assertEquals("downloading", busy.phase)
        assertEquals("FakeProvider", busy.extension)
        release.complete(Unit)
        install.await()
        assertNull(e.currentActivity())
    }

    @Test
    fun stackOverflowWhileLoadingIsReportedToo() = runBlocking {
        fetcher.files["https://repo.test/Fake.cs3"] = "DEEP".toByteArray()
        val e = engine()
        e.addRepo(repoUrl)
        assertEquals(Engine.TOO_DEEP, e.install(repoUrl, "FakeProvider").error)
    }

    @Test
    fun anExtensionWithoutProvidersIsAnError() = runBlocking {
        fetcher.files["https://repo.test/Fake.cs3"] = "EMPTY".toByteArray()
        val e = engine()
        e.addRepo(repoUrl)
        assertTrue(e.install(repoUrl, "FakeProvider").error!!.contains("no sources to browse"))
    }

    @Test
    fun updateReplacesTheFileAndUnloadsTheOldVersion() = runBlocking {
        val e = engine()
        e.addRepo(repoUrl)
        e.install(repoUrl, "FakeProvider")
        val first = File(dir, "extensions").listFiles()!!.single()

        fetcher.texts["https://repo.test/plugins.json"] = pluginList(version = 2)
        fetcher.files["https://repo.test/Fake.cs3"] = "PLUGIN-2".toByteArray()
        now += 1000
        val updated = e.update(repoUrl, "FakeProvider")
        assertEquals(2, updated.installedVersion)
        val files = File(dir, "extensions").listFiles()!!
        assertEquals(1, files.size)
        assertFalse(files.single().name == first.name)
        assertEquals(listOf(first.absolutePath), loader.unloaded)
        assertEquals(2, loader.loaded.size)
    }

    @Test
    fun refreshPicksUpNewVersions() = runBlocking {
        val e = engine()
        e.addRepo(repoUrl)
        e.install(repoUrl, "FakeProvider")
        fetcher.texts["https://repo.test/plugins.json"] = pluginList(version = 5)
        val ext = e.repos(refresh = true).single().extensions.single()
        assertEquals(5, ext.version)
        assertEquals(1, ext.installedVersion)
    }

    @Test
    fun staleRepositoriesRefreshOnTheirOwnAndFailuresKeepTheCache() = runBlocking {
        val e = engine()
        e.addRepo(repoUrl)
        fetcher.texts["https://repo.test/plugins.json"] = pluginList(version = 7)
        assertEquals(1, e.repos(false).single().extensions.single().version)
        now += 16 * 60_000L
        assertEquals(7, e.repos(false).single().extensions.single().version)

        fetcher.texts.clear()
        now += 16 * 60_000L
        assertEquals(7, e.repos(false).single().extensions.single().version)
    }

    @Test
    fun uninstallRemovesFileAndAddon() = runBlocking {
        val e = engine()
        e.addRepo(repoUrl)
        e.install(repoUrl, "FakeProvider")
        assertTrue(e.uninstall("FakeProvider"))
        assertFalse(e.uninstall("FakeProvider"))
        assertTrue(e.addons().isEmpty())
        assertEquals(0, File(dir, "extensions").listFiles()!!.size)
        assertNull(e.repos(false).single().extensions.single().installedVersion)
    }

    @Test
    fun removingARepositoryRemovesItsExtensions() = runBlocking {
        val e = engine()
        e.addRepo(repoUrl)
        e.install(repoUrl, "FakeProvider")
        assertTrue(e.removeRepo(repoUrl))
        assertFalse(e.removeRepo(repoUrl))
        assertTrue(e.repos(false).isEmpty())
        assertTrue(e.addons().isEmpty())
        assertEquals(0, File(dir, "extensions").listFiles()!!.size)
    }

    @Test
    fun installingFromAnUnknownRepoOrExtensionIs404() = runBlocking {
        val e = engine()
        e.addRepo(repoUrl)
        for ((repo, name) in listOf("https://other.test/repo.json" to "FakeProvider", repoUrl to "Nope")) {
            try {
                e.install(repo, name)
                fail("expected 404")
            } catch (ex: ApiException) {
                assertEquals(404, ex.status)
            }
        }
    }

    @Test
    fun hasSettingsComesFromTheLoadedPlugin() = runBlocking {
        loader.settings = true
        val e = engine()
        e.addRepo(repoUrl)
        assertTrue(e.install(repoUrl, "FakeProvider").hasSettings)
        assertTrue(e.repos(false).single().extensions.single().hasSettings)
    }

    @Test
    fun aMissingFileOnRestartIsReported() = runBlocking {
        val first = engine()
        first.addRepo(repoUrl)
        first.install(repoUrl, "FakeProvider")
        File(dir, "extensions").listFiles()!!.forEach { it.delete() }
        val second = engine()
        assertTrue(second.addons().isEmpty())
        assertTrue(second.repos(false).single().extensions.single().error!!.contains("missing"))
    }
}
