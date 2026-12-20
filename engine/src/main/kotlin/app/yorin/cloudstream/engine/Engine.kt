package app.yorin.cloudstream.engine

import app.yorin.cloudstream.admin.AddonInfo
import app.yorin.cloudstream.admin.ApiException
import app.yorin.cloudstream.admin.ExtensionService
import app.yorin.cloudstream.admin.ExtensionView
import app.yorin.cloudstream.admin.RepoView
import app.yorin.cloudstream.repo.CompanionState
import app.yorin.cloudstream.repo.InstalledExtension
import app.yorin.cloudstream.repo.RepositoryParser
import app.yorin.cloudstream.repo.SitePlugin
import app.yorin.cloudstream.repo.StateStore
import app.yorin.cloudstream.repo.StoredRepo
import app.yorin.cloudstream.stremio.StremioAddon
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Repositories, installed extensions and the add-ons built from them. Everything that changes state runs under
 * one lock; reads are served from memory.
 */
class Engine(
    private val store: StateStore,
    private val fetcher: Fetcher,
    private val loader: PluginLoader,
    private val extensionsDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
) : ExtensionService {

    private class Live(val loaded: LoadedPlugin?, val addon: StremioAddon?, val error: String?)

    private val lock = Mutex()
    @Volatile private var state: CompanionState = CompanionState()
    private val live = ConcurrentHashMap<String, Live>()
    private val ready = CompletableDeferred<Unit>()

    /** Installed extensions still loading after a [start] with `inBackground`; a request for one waits for it. */
    private val loading = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    /**
     * Loads every installed extension. Called once at process start; requests wait for it. With [inBackground] (the
     * iPhone, where a large extension takes minutes to load) the engine answers at once and loads them one by one
     * after: the add-on list still names each, and a request for one waits until that one has loaded.
     */
    suspend fun start(inBackground: Boolean = false) {
        lock.withLock {
            state = store.load()
            if (inBackground) {
                for (installed in state.installed) loading[installed.internalName] = CompletableDeferred()
            } else {
                for (installed in state.installed) loadInstalled(installed)
            }
        }
        ready.complete(Unit)
        if (!inBackground) return
        thread(name = "cloudstream-load", isDaemon = true) {
            runBlocking {
                for (installed in state.installed.toList()) {
                    val name = installed.internalName
                    try {
                        lock.withLock {
                            val current = state.installed.firstOrNull { it.internalName == name }
                            if (current != null && live[name] == null) loadInstalled(current)
                        }
                    } finally {
                        loading.remove(name)?.complete(Unit)
                    }
                }
            }
        }
    }

    private suspend fun awaitLoaded(internalName: String) {
        awaitReady()
        loading[internalName]?.await()
    }

    private suspend fun awaitReady() = ready.await()

    // ---- repositories -------------------------------------------------------------------------------------

    override suspend fun repos(refresh: Boolean): List<RepoView> {
        awaitReady()
        val now = clock()
        val stale = state.repos.filter { refresh || now - it.fetchedAt > STALE_MS }
        for (repo in stale) {
            try {
                lock.withLock { replaceRepo(fetchRepo(repo.url)) }
            } catch (_: ApiException) {
                // Offline or the repository moved: keep what we have.
            }
        }
        return state.repos.map { view(it) }
    }

    override suspend fun addRepo(url: String): RepoView {
        awaitReady()
        val normalized = RepositoryParser.normalizeUrl(url) ?: throw ApiException(400, "not a repository url")
        val repo = fetchRepo(normalized)
        lock.withLock { replaceRepo(repo) }
        return view(repo)
    }

    override suspend fun removeRepo(url: String): Boolean {
        awaitReady()
        val normalized = RepositoryParser.normalizeUrl(url) ?: url
        return lock.withLock {
            val repo = state.repos.firstOrNull { it.url == normalized } ?: return@withLock false
            for (installed in state.installed.filter { it.repoUrl == repo.url }) remove(installed)
            state = state.copy(repos = state.repos - repo)
            store.save(state)
            true
        }
    }

    /** Fetches `repo.json` and its plugin lists. Only `.cs3` entries are kept. */
    private suspend fun fetchRepo(url: String): StoredRepo {
        val manifest = RepositoryParser.parseRepo(fetcher.text(url))
            ?: throw ApiException(400, "This isn't a CloudStream repository (no pluginLists in repo.json).")
        val all = ArrayList<SitePlugin>()
        var failures = 0
        for (listRef in manifest.pluginLists) {
            val listUrl = RepositoryParser.resolve(url, listRef)
            val plugins = try {
                RepositoryParser.parsePlugins(fetcher.text(listUrl))
            } catch (e: ApiException) {
                failures++
                continue
            }
            all += plugins.map { it.copy(url = RepositoryParser.resolve(listUrl, it.url)) }
        }
        if (manifest.pluginLists.isNotEmpty() && failures == manifest.pluginLists.size) {
            throw ApiException(502, "cannot read the plugin lists of this repository")
        }
        val cs3 = all.filter { RepositoryParser.isCs3(it) }
        if (all.isNotEmpty() && cs3.isEmpty()) {
            throw ApiException(400, "This isn't a CloudStream repository (no .cs3 extensions).")
        }
        return StoredRepo(
            url = url,
            name = manifest.name.ifBlank { runCatching { URI(url).host }.getOrNull() ?: url },
            description = manifest.description,
            iconUrl = manifest.iconUrl,
            fetchedAt = clock(),
            plugins = cs3.distinctBy { it.internalName },
        )
    }

    private fun replaceRepo(repo: StoredRepo) {
        val index = state.repos.indexOfFirst { it.url == repo.url }
        val repos = if (index < 0) state.repos + repo else state.repos.toMutableList().also { it[index] = repo }
        state = state.copy(repos = repos)
        store.save(state)
    }

    // ---- extensions ---------------------------------------------------------------------------------------

    override suspend fun install(repoUrl: String, internalName: String): ExtensionView = installOrUpdate(repoUrl, internalName)

    /** Like install, but looks at the repository's current list first so the newest version is the one fetched. */
    override suspend fun update(repoUrl: String, internalName: String): ExtensionView {
        awaitReady()
        val normalized = RepositoryParser.normalizeUrl(repoUrl) ?: repoUrl
        if (state.repos.any { it.url == normalized }) {
            try {
                val fresh = fetchRepo(normalized)
                lock.withLock { replaceRepo(fresh) }
            } catch (_: ApiException) {
                // Offline: update from the cached list.
            }
        }
        return installOrUpdate(repoUrl, internalName)
    }

    /** Installs in progress: a second request for the same extension (a double tap) waits for the first. */
    private val installing = ConcurrentHashMap<String, CompletableDeferred<ExtensionView>>()

    private suspend fun installOrUpdate(repoUrl: String, internalName: String): ExtensionView {
        val mine = CompletableDeferred<ExtensionView>()
        val running = installing.putIfAbsent(internalName, mine)
        if (running != null) return running.await()
        try {
            return doInstall(repoUrl, internalName).also { mine.complete(it) }
        } catch (e: Throwable) {
            mine.completeExceptionally(e)
            throw e
        } finally {
            installing.remove(internalName, mine)
        }
    }

    private suspend fun doInstall(repoUrl: String, internalName: String): ExtensionView {
        awaitReady()
        val normalized = RepositoryParser.normalizeUrl(repoUrl) ?: repoUrl
        val repo = state.repos.firstOrNull { it.url == normalized } ?: throw ApiException(404, "unknown repository")
        var plugin = repo.plugins.firstOrNull { it.internalName == internalName }
        if (plugin == null) {
            // The list may have changed since we cached it.
            val fresh = fetchRepo(repo.url)
            lock.withLock { replaceRepo(fresh) }
            plugin = fresh.plugins.firstOrNull { it.internalName == internalName }
                ?: throw ApiException(404, "unknown extension $internalName")
        }

        val file = File(extensionsDir, "$internalName-${plugin.version}-${clock()}.cs3")
        val hash = fetcher.download(plugin.url, file, MAX_EXTENSION_BYTES)
        // The hash comes from the same repository as the file, so it only guards against a damaged download, and some
        // repositories ship a stale one (the .cs3 was updated, plugins.json was not). CloudStream installs anyway, so a
        // mismatch is logged and the install goes on; an empty or clearly truncated file is still refused.
        val size = file.length()
        val declared = plugin.fileSize
        if (size == 0L || (declared != null && declared > 0 && size < declared * TRUNCATED_BELOW)) {
            file.delete()
            throw ApiException(502, "The downloaded file is empty or incomplete.")
        }
        plugin.fileHash?.let {
            if (!RepositoryParser.sameHash(it, hash)) {
                System.err.println(
                    "warning: ${plugin.internalName} ${plugin.version}: file hash does not match the repository " +
                        "(expected $it, got $hash); installing anyway",
                )
            }
        }

        lock.withLock {
            state.installed.firstOrNull { it.internalName == internalName }?.let { remove(it) }
            val installed = InstalledExtension(internalName, repo.url, file.name, plugin)
            state = state.copy(installed = state.installed + installed)
            store.save(state)
            loadInstalled(installed)
        }
        return extensionView(plugin, repo.url)
    }

    override suspend fun uninstall(internalName: String): Boolean {
        awaitReady()
        return lock.withLock {
            val installed = state.installed.firstOrNull { it.internalName == internalName } ?: return@withLock false
            remove(installed)
            true
        }
    }

    /** Unloads, deletes the file and forgets [installed]. The caller holds the lock. */
    private fun remove(installed: InstalledExtension) {
        live.remove(installed.internalName)?.loaded?.let { runCatching { loader.unload(it) } }
        fileOf(installed).delete()
        state = state.copy(installed = state.installed.filter { it.internalName != installed.internalName })
        store.save(state)
    }

    /**
     * The extension's file. It is kept in [extensionsDir] and stored by name; older installs stored a full path, which
     * goes stale when the folder moves (an iOS app update gives the app a new data folder), so the name is looked up
     * in [extensionsDir] when that path no longer exists.
     */
    private fun fileOf(installed: InstalledExtension): File {
        val stored = File(installed.file)
        if (stored.isAbsolute && stored.exists()) return stored
        return File(extensionsDir, stored.name)
    }

    private fun loadInstalled(installed: InstalledExtension) {
        val name = installed.internalName
        live.remove(name)?.loaded?.let { runCatching { loader.unload(it) } }
        val file = fileOf(installed)
        if (!file.exists()) {
            live[name] = Live(null, null, "The extension file is missing; install it again.")
            return
        }
        try {
            val loaded = loader.load(file)
            if (loaded.apis.isEmpty()) {
                live[name] = Live(loaded, null, "This extension has no sources to browse: it only adds features to the CloudStream app (such as more repositories or settings).")
                return
            }
            val addon = StremioAddon(
                internalName = name,
                displayName = installed.plugin.name,
                version = installed.plugin.version,
                description = installed.plugin.description,
                apis = loaded.apis,
            )
            live[name] = Live(loaded, addon, null)
        } catch (t: Throwable) {
            live[name] = Live(null, null, shortMessage(t))
        }
    }

    // ---- add-ons ------------------------------------------------------------------------------------------

    override suspend fun addons(): List<AddonInfo> {
        awaitReady()
        return state.installed.mapNotNull { installed ->
            val name = installed.internalName
            if (live[name]?.addon != null || loading.containsKey(name)) AddonInfo(name, installed.plugin.name) else null
        }
    }

    override suspend fun addon(internalName: String): StremioAddon? {
        awaitLoaded(internalName)
        return live[internalName]?.addon
    }

    /** The loaded plugin of [internalName], for its settings screen. */
    suspend fun loadedPlugin(internalName: String): LoadedPlugin? {
        awaitLoaded(internalName)
        return live[internalName]?.loaded
    }

    // ---- views --------------------------------------------------------------------------------------------

    private fun view(repo: StoredRepo) = RepoView(
        url = repo.url,
        name = repo.name,
        description = repo.description,
        extensions = repo.plugins.map { extensionView(it, repo.url) },
    )

    private fun extensionView(plugin: SitePlugin, repoUrl: String): ExtensionView {
        val installed = state.installed.firstOrNull { it.internalName == plugin.internalName && it.repoUrl == repoUrl }
        val entry = installed?.let { live[it.internalName] }
        return ExtensionView(
            internalName = plugin.internalName,
            name = plugin.name,
            version = plugin.version,
            installedVersion = installed?.plugin?.version,
            tvTypes = plugin.tvTypes,
            language = plugin.language,
            iconUrl = plugin.iconUrl,
            description = plugin.description,
            status = plugin.status,
            hasSettings = entry?.loaded?.hasSettings ?: false,
            error = entry?.error,
        )
    }

    private fun shortMessage(t: Throwable): String {
        val root = generateSequence(t) { it.cause }.last()
        val text = "${root.javaClass.simpleName}: ${root.message ?: ""}".trim().trimEnd(':')
        return text.lineSequence().first().take(300)
    }

    companion object {
        const val MAX_EXTENSION_BYTES = 50L * 1024 * 1024

        /** A file under this share of the repository's `fileSize` counts as truncated (a stale size may be a bit off). */
        const val TRUNCATED_BELOW = 0.9
        private const val STALE_MS = 15 * 60_000L
    }
}
