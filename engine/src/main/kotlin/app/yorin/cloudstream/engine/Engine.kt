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

    /** What the engine is busy with right now: [phase] is downloading, converting or loading. */
    class Activity(val phase: String, val extension: String)

    @Volatile
    private var activity: Activity? = null

    /** The install or load in progress, for a cheap status call that never waits for the lock. */
    fun currentActivity(): Activity? = activity

    private inline fun <T> doing(phase: String, extension: String, block: () -> T): T {
        val before = activity
        activity = Activity(phase, extension)
        try {
            return block()
        } finally {
            activity = before
        }
    }

    private class Live(val loaded: LoadedPlugin?, val addon: StremioAddon?, val error: String?)

    private val lock = Mutex()
    @Volatile private var state: CompanionState = CompanionState()
    private val live = ConcurrentHashMap<String, Live>()
    private val ready = CompletableDeferred<Unit>()

    /** Installed extensions still loading after a [start] with `inBackground`; a request for one waits for it. */
    private val loading = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    init {
        loader.onPhase { phase -> activity?.let { activity = Activity(phase, it.extension) } }
    }

    /**
     * Loads one extension at a time: a conversion takes most of the device's memory, so two never run together. It
     * is not the state lock, so installs, removals and repository calls go on while one converts, and an install
     * waits for its turn only when it has to convert too.
     */
    private val loadGate = Mutex()

    /**
     * Loads every installed extension. Called once at process start; requests wait for it. With [inBackground] (the
     * iPhone, where a large extension takes minutes to convert) the engine answers at once and loads in the
     * background: the ones whose converted jar is already there first, in their order, then the ones that need a
     * conversion, the smallest first. The add-on list still names each, a request for one waits until that one has
     * loaded, and the loaded ones serve meanwhile.
     */
    suspend fun start(inBackground: Boolean = false) {
        lock.withLock {
            state = store.load()
            if (inBackground) for (installed in state.installed) loading[installed.internalName] = CompletableDeferred()
        }
        if (!inBackground) {
            for (installed in state.installed.toList()) loadAndPublish(installed)
            ready.complete(Unit)
            return
        }
        ready.complete(Unit)
        thread(name = "cloudstream-load", isDaemon = true) {
            runBlocking {
                for (installed in loadOrder(state.installed.toList())) {
                    val name = installed.internalName
                    try {
                        val current = lock.withLock { state.installed.firstOrNull { it.internalName == name } }
                        if (current != null && live[name] == null) loadAndPublish(current)
                    } finally {
                        loading.remove(name)?.complete(Unit)
                    }
                }
            }
        }
    }

    /** The extensions that load without converting first (in their order), then the others by size, smallest first. */
    internal fun loadOrder(installed: List<InstalledExtension>): List<InstalledExtension> {
        val (quick, slow) = installed.partition { runCatching { loader.isReady(fileOf(it)) }.getOrDefault(true) }
        return quick + slow.sortedBy { fileOf(it).length() }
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

        // The same version already on the device, intact: nothing to download (its converted jar is cached by hash).
        val existing = state.installed.firstOrNull { it.internalName == internalName }
            ?.takeIf { it.plugin.version == plugin.version && it.repoUrl == repo.url }
            ?.let { fileOf(it) }
            ?.takeIf { it.isFile && it.length() > 0 }
        val declaredHash = plugin.fileHash
        val reuse = existing != null && declaredHash != null && RepositoryParser.sameHash(declaredHash, sha256(existing))
        val file = if (reuse) existing!! else File(extensionsDir, "$internalName-${plugin.version}-${clock()}.cs3")
        val hash = if (reuse) declaredHash!! else doing("downloading", internalName) {
            fetcher.download(plugin.url, file, MAX_EXTENSION_BYTES)
        }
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

        val toLoad = lock.withLock {
            state.installed.firstOrNull { it.internalName == internalName }?.let { old ->
                if (reuse) {
                    live.remove(internalName)?.loaded?.let { runCatching { loader.unload(it) } }
                    state = state.copy(installed = state.installed.filter { it.internalName != internalName })
                } else {
                    remove(old)
                }
            }
            val installed = InstalledExtension(internalName, repo.url, file.name, plugin)
            state = state.copy(installed = state.installed + installed)
            store.save(state)
            installed
        }
        loadAndPublish(toLoad)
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

    /** Loads [installed] (waiting for its turn at the gate, outside the state lock) and makes it live. */
    private suspend fun loadAndPublish(installed: InstalledExtension) {
        val name = installed.internalName
        val result = loadGate.withLock { load(installed) }
        lock.withLock {
            // Removed or replaced while it converted: what was built is of no use.
            if (state.installed.none { it === installed || (it.internalName == name && it.file == installed.file) }) {
                result.loaded?.let { runCatching { loader.unload(it) } }
                return
            }
            live.put(name, result)?.loaded?.let { old -> if (old !== result.loaded) runCatching { loader.unload(old) } }
        }
    }

    private fun load(installed: InstalledExtension): Live {
        val name = installed.internalName
        val file = fileOf(installed)
        if (!file.exists()) return Live(null, null, "The extension file is missing; install it again.")
        try {
            val loaded = doing("loading", name) { loader.load(file) }
            if (loaded.apis.isEmpty()) {
                return Live(loaded, null, "This extension has no sources to browse: it only adds features to the CloudStream app (such as more repositories or settings).")
            }
            val addon = StremioAddon(
                internalName = name,
                displayName = installed.plugin.name,
                version = installed.plugin.version,
                description = installed.plugin.description,
                apis = loaded.apis,
            )
            return Live(loaded, addon, null)
        } catch (t: Throwable) {
            // Whatever the attempt held (a half-built class loader, a huge method's analysis) goes before the next.
            if (t is OutOfMemoryError || t is StackOverflowError) System.gc()
            return Live(null, null, shortMessage(t))
        }
    }

    private fun sha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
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
        // These two are about this device, not the extension: say so.
        val errors = generateSequence(t) { it.cause }
        if (errors.any { it is OutOfMemoryError }) return TOO_LARGE
        if (errors.any { it is StackOverflowError }) return TOO_DEEP
        val root = generateSequence(t) { it.cause }.last()
        val text = "${root.javaClass.simpleName}: ${root.message ?: ""}".trim().trimEnd(':')
        return text.lineSequence().first().take(300)
    }

    companion object {
        const val TOO_LARGE = "This extension is too large for this device's memory."
        const val TOO_DEEP = "This extension is too complex to run on this device."
        const val MAX_EXTENSION_BYTES = 50L * 1024 * 1024

        /** A file under this share of the repository's `fileSize` counts as truncated (a stale size may be a bit off). */
        const val TRUNCATED_BELOW = 0.9
        private const val STALE_MS = 15 * 60_000L
    }
}
