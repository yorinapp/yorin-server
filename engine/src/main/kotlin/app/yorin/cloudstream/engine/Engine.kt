package app.yorin.cloudstream.engine

import app.yorin.cloudstream.admin.AddonInfo
import app.yorin.cloudstream.admin.ApiException
import app.yorin.cloudstream.admin.ExtensionService
import app.yorin.cloudstream.admin.ExtensionSettingsView
import app.yorin.cloudstream.admin.ExtensionView
import app.yorin.cloudstream.admin.RepoView
import app.yorin.cloudstream.repo.CompanionState
import app.yorin.cloudstream.repo.ExtensionSettings
import app.yorin.cloudstream.repo.InstalledExtension
import app.yorin.cloudstream.repo.RepositoryParser
import app.yorin.cloudstream.repo.SitePlugin
import app.yorin.cloudstream.repo.StateStore
import app.yorin.cloudstream.repo.StoredRepo
import app.yorin.cloudstream.stremio.AddonResponse
import app.yorin.cloudstream.stremio.StremioAddon
import app.yorin.cloudstream.stremio.StremioTypes
import com.lagradost.cloudstream3.utils.extractorApis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Repositories, installed extensions and the add-ons built from them. Everything that changes state runs under
 * one lock; reads are served from memory.
 *
 * Extensions load on demand: at start the engine reads only the index ([ExtensionIndexStore]: each installed
 * extension's add-on manifest, providers and extractors, recorded the first time it loaded), so the add-on list and
 * the manifests are there without loading anything. A catalog, meta, stream or subtitles request loads its extension
 * (concurrent requests join one load); at most [maxLoaded] stay loaded, the least recently used unloaded first, never
 * one in use (a request running, a loadLinks job still going). An extractor of an extension that is not loaded stands
 * in CloudStream's `extractorApis` as an [OnDemandExtractor], which loads its extension when another extension's
 * links need it. With `-Dyorin.eagerLoad=true` (or [eagerLoad]) every extension loads at start and stays, as before.
 */
class Engine(
    private val store: StateStore,
    private val fetcher: Fetcher,
    private val loader: PluginLoader,
    private val extensionsDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    maxLoaded: Int? = null,
    private val eagerLoad: Boolean = System.getProperty(EAGER_LOAD_PROPERTY) == "true",
    private val indexStore: ExtensionIndexStore =
        ExtensionIndexStore(File(extensionsDir.absoluteFile.parentFile ?: extensionsDir, INDEX_FILE)),
    otherTitlesFile: File = File(extensionsDir.absoluteFile.parentFile ?: extensionsDir, OTHER_TITLES_FILE),
    cinemetaUrl: String = Cinemeta.DEFAULT_URL,
    otherTitleTimings: OtherTitleTimings = OtherTitleTimings(),
) : ExtensionService {

    /** How many extensions stay loaded at most (more only while an extractor call needs one more). */
    val maxLoaded: Int = if (eagerLoad) Int.MAX_VALUE else (maxLoaded ?: defaultMaxLoaded()).coerceAtLeast(1)

    /** Streams of regular titles (IMDb ids) from the extensions used for them; at most 3 (or [maxLoaded]) search at once. */
    private val otherTitles = OtherTitles(
        service = this,
        cinemeta = Cinemeta(fetcher, clock, cinemetaUrl),
        cache = MatchCache(otherTitlesFile, clock),
        permits = minOf(MAX_OTHER_TITLE_SEARCHES, this.maxLoaded),
        timings = otherTitleTimings,
    )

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

    /** A loaded extension; [addon] is null when it has no sources (it may still register extractors). */
    private class Live(val installed: InstalledExtension, val loaded: LoadedPlugin, val addon: StremioAddon?)

    private val lock = Mutex()
    @Volatile private var state: CompanionState = CompanionState()
    private val ready = CompletableDeferred<Unit>()
    private val indexed = CompletableDeferred<Unit>()

    /** Loaded extensions. Changed only under [slots]. */
    private val live = ConcurrentHashMap<String, Live>()

    /** The index entries of the installed extensions (only entries that match the install). */
    private val index = ConcurrentHashMap<String, IndexEntry>()

    /** Load failures of this run that are about this device (memory, a missing file): shown, not written down. */
    private val errors = ConcurrentHashMap<String, String>()

    /** Loads in progress; a second request for the same extension joins the first. */
    private val loads = ConcurrentHashMap<String, CompletableDeferred<Live?>>()

    /** The stand-ins registered in `extractorApis` for each indexed extension's extractors. */
    private val proxies = ConcurrentHashMap<String, List<OnDemandExtractor>>()

    /** Guards [live], [lru] and [pins]. */
    private val slots = Any()

    /** Loaded extensions, least recently used first. */
    private val lru = LinkedHashMap<String, Unit>(16, 0.75f, true)

    /** Extensions in use right now (requests, extractor calls) and how many uses each. */
    private val pins = HashMap<String, Int>()

    /** Completed (and replaced) whenever a slot may have come free: an extension unpinned or unloaded. */
    @Volatile private var slotSignal = CompletableDeferred<Unit>()

    /** Load and unload of one extension never overlap (both name the same file to the loader). */
    private val nameLocks = ConcurrentHashMap<String, Mutex>()

    private fun nameLock(name: String) = nameLocks.computeIfAbsent(name) { Mutex() }

    init {
        loader.onPhase { phase -> activity?.let { activity = Activity(phase, it.extension) } }
    }

    /**
     * Loads one extension at a time: a conversion takes most of the device's memory, so two never run together. It
     * is not the state lock, so installs, removals and repository calls go on while one converts, and an install
     * waits for its turn only when it has to convert too. Unloading to make room happens under it too.
     */
    private val loadGate = Mutex()

    /**
     * Reads the state and the index. Called once at process start; requests wait for it. Installed extensions not in
     * the index yet (installed by an older engine, or the index was lost) are loaded once each to index them, one at
     * a time and unloading as they go: before this returns, or with [inBackground] (the iPhone, where a large
     * extension takes minutes to convert) in the background, the ones whose converted jar is already there first,
     * then the ones that need a conversion, the smallest first. The add-on list names them all meanwhile, and a
     * request for one loads it at once. With [eagerLoad] every installed extension is loaded and stays.
     */
    suspend fun start(inBackground: Boolean = false) {
        lock.withLock {
            state = store.load()
            val stored = indexStore.load()
            for (installed in state.installed) {
                stored[installed.internalName]?.takeIf { it.matches(installed) }?.let { index[installed.internalName] = it }
                if (!fileOf(installed).exists()) errors[installed.internalName] = MISSING_FILE
            }
        }
        if (!eagerLoad) for (entry in index.values) registerProxies(entry)
        val pending = state.installed.filter {
            eagerLoad || (validIndex(it) == null && errors[it.internalName] == null)
        }
        if (!inBackground) {
            for (installed in pending) withLoaded(installed.internalName, nested = false) {}
            ready.complete(Unit)
            indexed.complete(Unit)
            return
        }
        ready.complete(Unit)
        thread(name = "cloudstream-index", isDaemon = true) {
            runBlocking {
                try {
                    for (installed in loadOrder(pending)) {
                        val name = installed.internalName
                        val current = state.installed.firstOrNull { it.internalName == name } ?: continue
                        if (!eagerLoad && (validIndex(current) != null || errors[name] != null)) continue
                        runCatching { withLoaded(name, nested = false) {} }
                    }
                } finally {
                    indexed.complete(Unit)
                }
            }
        }
    }

    /** The extensions that load without converting first (in their order), then the others by size, smallest first. */
    internal fun loadOrder(installed: List<InstalledExtension>): List<InstalledExtension> {
        val (quick, slow) = installed.partition { runCatching { loader.isReady(fileOf(it)) }.getOrDefault(true) }
        return quick + slow.sortedBy { fileOf(it).length() }
    }

    private suspend fun awaitReady() = ready.await()

    /** Waits until every installed extension is in the index (or failed): the end of [start]'s background pass. */
    suspend fun awaitIndexed() = indexed.await()

    /** How many extensions are loaded right now. */
    fun loadedCount(): Int = live.size

    /** The loaded extensions, least recently used first. */
    fun loadedNames(): List<String> = synchronized(slots) { lru.keys.toList() }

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
        val removed = lock.withLock {
            val repo = state.repos.firstOrNull { it.url == normalized } ?: return@withLock null
            val gone = state.installed.filter { it.repoUrl == repo.url }
            for (installed in gone) remove(installed)
            state = state.copy(repos = state.repos - repo)
            store.save(state)
            gone
        } ?: return false
        for (installed in removed) dropLoaded(installed.internalName)
        return true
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
                    state = state.copy(installed = state.installed.filter { it.internalName != internalName })
                    forget(internalName)
                } else {
                    remove(old)
                }
            }
            val installed = InstalledExtension(internalName, repo.url, file.name, plugin)
            state = state.copy(installed = state.installed + installed)
            store.save(state)
            installed
        }
        // The previous version goes first; then the new one loads once, which indexes it (it stays loaded, as the
        // most recently used).
        dropLoaded(internalName)
        withLoaded(toLoad.internalName, nested = false) {}
        return extensionView(plugin, repo.url)
    }

    override suspend fun uninstall(internalName: String): Boolean {
        awaitReady()
        lock.withLock {
            val installed = state.installed.firstOrNull { it.internalName == internalName } ?: return false
            remove(installed)
        }
        dropLoaded(internalName)
        return true
    }

    /**
     * Deletes the file and forgets [installed] and its index entry. The caller holds the lock and unloads it after
     * ([dropLoaded]), outside the lock.
     */
    private fun remove(installed: InstalledExtension) {
        fileOf(installed).delete()
        state = state.copy(installed = state.installed.filter { it.internalName != installed.internalName })
        store.save(state)
        forget(installed.internalName)
    }

    /** Drops what the engine knows from loading [name] before: its index entry, its stand-in extractors, its error. */
    private fun forget(name: String) {
        errors.remove(name)
        unregisterProxies(name)
        if (index.remove(name) != null) saveIndex()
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

    // ---- loading on demand --------------------------------------------------------------------------------

    /**
     * Runs [block] with [name] loaded, loading it first if needed, and keeps it loaded (pinned) until [block] returns.
     * Null when it is not installed or does not load. A [nested] use (an extractor another extension's links need)
     * never waits for a free slot: it may go over [maxLoaded] for the time of the call.
     */
    private suspend fun <T> withLoaded(name: String, nested: Boolean, block: suspend (Live) -> T): T? {
        pin(name)
        try {
            val loaded = ensureLoaded(name, nested) ?: return null
            return block(loaded)
        } finally {
            unpin(name)
            trimSoon()
        }
    }

    private suspend fun ensureLoaded(name: String, nested: Boolean): Live? {
        while (true) {
            live[name]?.let { touch(name); return it }
            val installed = state.installed.firstOrNull { it.internalName == name } ?: return null
            if (errors[name] != null) return null
            val mine = CompletableDeferred<Live?>()
            val running = loads.putIfAbsent(name, mine)
            if (running != null) {
                try {
                    return running.await()
                } catch (e: CancellationException) {
                    // The request that ran the load went away: this one loads it, unless it went away too.
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            try {
                return loadWithRoom(installed, nested).also { mine.complete(it) }
            } catch (e: CancellationException) {
                mine.cancel(e)
                throw e
            } catch (t: Throwable) {
                mine.completeExceptionally(t)
                throw t
            } finally {
                loads.remove(name, mine)
            }
        }
    }

    /** Loads [installed] once a slot is free (unloading the least recently used one not in use to make one). */
    private suspend fun loadWithRoom(installed: InstalledExtension, nested: Boolean): Live? {
        val name = installed.internalName
        while (true) {
            val signal = slotSignal
            val done: Attempt? = loadGate.withLock {
                live[name]?.let { return@withLock Attempt(it) }
                if (!makeRoom(nested)) return@withLock null
                Attempt(nameLock(name).withLock { loadAndPublish(installed) })
            }
            if (done != null) return done.live
            // Every loaded extension is in use: wait for one to finish (or check again soon: a loadLinks job that
            // ends signals nothing).
            withTimeoutOrNull(SLOT_POLL_MS) { signal.await() }
        }
    }

    private class Attempt(val live: Live?)

    /** Unloads unused extensions until one more fits. The caller holds [loadGate]. False when none can go. */
    private fun makeRoom(nested: Boolean): Boolean {
        val victims = ArrayList<Live>()
        val fits = synchronized(slots) {
            while (live.size >= maxLoaded) {
                val victim = lru.keys.firstOrNull { evictable(it) } ?: break
                lru.remove(victim)
                live.remove(victim)?.let { victims += it }
            }
            live.size < maxLoaded || nested
        }
        for (victim in victims) unloadQuietly(victim.loaded)
        return fits
    }

    /** After a use: unloads what is over [maxLoaded] and no longer in use, unless a load holds the gate now. */
    private fun trimSoon() {
        if (live.size <= maxLoaded || !loadGate.tryLock()) return
        try {
            val victims = ArrayList<Live>()
            synchronized(slots) {
                while (live.size > maxLoaded) {
                    val victim = lru.keys.firstOrNull { evictable(it) } ?: break
                    lru.remove(victim)
                    live.remove(victim)?.let { victims += it }
                }
            }
            for (victim in victims) unloadQuietly(victim.loaded)
        } finally {
            loadGate.unlock()
        }
    }

    /** Caller holds [slots]. */
    private fun evictable(name: String): Boolean = (pins[name] ?: 0) == 0 && live[name]?.addon?.isBusy != true

    private fun pin(name: String) = synchronized(slots) { pins[name] = (pins[name] ?: 0) + 1 }

    private fun unpin(name: String) {
        synchronized(slots) {
            val left = (pins[name] ?: 1) - 1
            if (left <= 0) pins.remove(name) else pins[name] = left
        }
        signalSlots()
    }

    private fun touch(name: String) = synchronized(slots) { if (live.containsKey(name)) lru[name] = Unit }

    private fun signalSlots() {
        val signal = synchronized(slots) { slotSignal.also { slotSignal = CompletableDeferred() } }
        signal.complete(Unit)
    }

    /** Unloads [name] if it is loaded (uninstall, update). */
    private suspend fun dropLoaded(name: String) {
        nameLock(name).withLock {
            val gone = synchronized(slots) {
                lru.remove(name)
                live.remove(name)
            }
            gone?.let { unloadQuietly(it.loaded) }
        }
        signalSlots()
    }

    private fun unloadQuietly(loaded: LoadedPlugin) {
        runCatching { loader.unload(loaded) }
    }

    /** Loads [installed] and makes it live; indexes it the first time. The caller holds [loadGate] and its name lock. */
    private fun loadAndPublish(installed: InstalledExtension): Live? {
        val name = installed.internalName
        val result = load(installed) ?: return null
        // Removed or replaced while it converted: what was built is of no use.
        val current = state.installed.firstOrNull { it.internalName == name }
        if (current == null || current.file != installed.file) {
            unloadQuietly(result.loaded)
            return null
        }
        val previous = synchronized(slots) {
            lru[name] = Unit
            live.put(name, result)
        }
        previous?.let { if (it.loaded !== result.loaded) unloadQuietly(it.loaded) }
        return result
    }

    private fun load(installed: InstalledExtension): Live? {
        val name = installed.internalName
        val file = fileOf(installed)
        if (!file.exists()) {
            errors[name] = MISSING_FILE
            return null
        }
        val loaded = try {
            doing("loading", name) { loader.load(file) }
        } catch (t: Throwable) {
            // Whatever the attempt held (a half-built class loader, a huge method's analysis) goes before the next.
            val device = generateSequence(t) { it.cause }.any { it is OutOfMemoryError || it is StackOverflowError }
            if (device) System.gc()
            val message = shortMessage(t)
            if (device) {
                errors[name] = message
            } else {
                // The same file fails the same way next time: written down, not tried again until reinstalled.
                putIndex(IndexEntry(name, File(installed.file).name, installed.plugin.version, installed.plugin.name,
                    error = message, indexedAt = clock()))
            }
            return null
        }
        errors.remove(name)
        val addon = if (loaded.apis.isEmpty()) {
            null
        } else {
            StremioAddon(
                internalName = name,
                displayName = installed.plugin.name,
                version = installed.plugin.version,
                description = installed.plugin.description,
                apis = loaded.apis,
            )
        }
        if (validIndex(installed) == null) {
            val entry = indexEntryOf(installed, loaded, addon)
            putIndex(entry)
            registerProxies(entry)
        }
        return Live(installed, loaded, addon)
    }

    private fun indexEntryOf(installed: InstalledExtension, loaded: LoadedPlugin, addon: StremioAddon?): IndexEntry {
        val filename = loaded.plugin.filename
        val extractors = if (filename == null) emptyList() else extractorApis.withLock {
            extractorApis.filter { it.sourcePlugin == filename && it !is OnDemandExtractor }.toList()
        }
        return IndexEntry(
            internalName = installed.internalName,
            file = File(installed.file).name,
            version = installed.plugin.version,
            name = installed.plugin.name,
            language = installed.plugin.language,
            tvTypes = installed.plugin.tvTypes,
            iconUrl = installed.plugin.iconUrl,
            hasSettings = loaded.hasSettings,
            apis = loaded.apis.map { api ->
                IndexedApi(
                    name = api.name,
                    mainUrl = api.mainUrl,
                    lang = api.lang,
                    tvTypes = runCatching { api.supportedTypes.map { it.name } }.getOrDefault(emptyList()),
                    hasMainPage = api.hasMainPage,
                    className = api.javaClass.name,
                    hasSearch = TitleMatch.hasOwnSearch(api),
                )
            },
            extractors = extractors.map {
                IndexedExtractor(it.name, it.mainUrl, it.requiresReferer, it.javaClass.name)
            },
            manifest = addon?.manifest(),
            error = if (addon == null) NO_SOURCES else null,
            indexedAt = clock(),
        )
    }

    private fun IndexEntry.matches(installed: InstalledExtension) =
        file == File(installed.file).name && version == installed.plugin.version

    private fun validIndex(installed: InstalledExtension): IndexEntry? =
        index[installed.internalName]?.takeIf { it.matches(installed) }

    private fun putIndex(entry: IndexEntry) {
        index[entry.internalName] = entry
        saveIndex()
    }

    private fun saveIndex() {
        runCatching { indexStore.save(index.values.toList()) }
    }

    /** Registers stand-ins for [entry]'s extractors, after CloudStream's own and before those of loaded extensions. */
    private fun registerProxies(entry: IndexEntry) {
        unregisterProxies(entry.internalName)
        if (eagerLoad || entry.extractors.isEmpty()) return
        val list = entry.extractors.map {
            OnDemandExtractor(entry.internalName, it.name, it.mainUrl, it.requiresReferer, ::runForExtractor)
        }
        proxies[entry.internalName] = list
        extractorApis.withLock {
            val at = extractorApis.indexOfFirst { it.sourcePlugin != null }.takeIf { it >= 0 } ?: extractorApis.size
            extractorApis.addAll(at, list)
        }
    }

    private fun unregisterProxies(name: String) {
        val list = proxies.remove(name) ?: return
        extractorApis.withLock { extractorApis.removeAll { candidate -> list.any { it === candidate } } }
    }

    /** What an [OnDemandExtractor] runs: [block] with [owner] loaded, given its plugin file. */
    private suspend fun runForExtractor(owner: String, block: suspend (String) -> Unit) {
        withLoaded(owner, nested = true) { loaded -> loaded.loaded.plugin.filename?.let { block(it) } }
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

    /** Installed and usable: not failed, with sources (or not indexed yet, so not known to have none). */
    private fun servable(installed: InstalledExtension): Boolean {
        if (errors[installed.internalName] != null) return false
        val entry = validIndex(installed) ?: return true
        return entry.error == null && entry.manifest != null
    }

    private fun servable(name: String): Boolean =
        state.installed.firstOrNull { it.internalName == name }?.let { servable(it) } ?: false

    override suspend fun addons(): List<AddonInfo> {
        awaitReady()
        return state.installed.filter { servable(it) }
            .map { AddonInfo(it.internalName, it.plugin.name, useForOtherTitles(it)) }
    }

    /** The add-on of [internalName], loaded. It may be unloaded again once it is not in use: prefer [withAddon]. */
    override suspend fun addon(internalName: String): StremioAddon? {
        awaitReady()
        if (!servable(internalName)) return null
        return withLoaded(internalName, nested = false) { it.addon }
    }

    /** The add-on's manifest, from the index when it has one (nothing loads). */
    override suspend fun manifest(internalName: String): Map<String, Any?>? {
        awaitReady()
        val installed = state.installed.firstOrNull { it.internalName == internalName } ?: return null
        if (!servable(installed)) return null
        val manifest = validIndex(installed)?.manifest
            ?: withLoaded(internalName, nested = false) { it.addon?.manifest() }
            ?: return null
        return withOtherTitles(manifest, useForOtherTitles(installed))
    }

    // ---- regular titles (IMDb ids) ------------------------------------------------------------------------

    /**
     * Whether [installed] answers streams of regular titles: what the user set, else yes when it lists movies, series,
     * anime or Asian dramas and has a search.
     */
    private fun useForOtherTitles(installed: InstalledExtension): Boolean =
        state.extensionSettings[installed.internalName]?.useForOtherTitles ?: useForOtherTitlesDefault(installed)

    private fun useForOtherTitlesDefault(installed: InstalledExtension): Boolean {
        val entry = validIndex(installed)
        val types = installed.plugin.tvTypes + entry?.apis.orEmpty().flatMap { it.tvTypes }
        if (types.none { it in TitleMatch.FILM_TYPES }) return false
        // Not indexed yet: not known to lack a search. Indexed before hasSearch was recorded (null): yes.
        val apis = entry?.apis ?: return true
        return apis.any { it.hasSearch != false }
    }

    /**
     * [manifest] with its `stream` resource taking `tt` ids too (types movie and series) when [enabled], and
     * `yorin.useForOtherTitles` saying which.
     */
    private fun withOtherTitles(manifest: Map<String, Any?>, enabled: Boolean): Map<String, Any?> {
        val out = LinkedHashMap(manifest)
        out["yorin"] = mapOf("useForOtherTitles" to enabled)
        if (!enabled) return out
        val prefixes = (manifest["idPrefixes"] as? List<*>).orEmpty().filterIsInstance<String>()
        val types = (manifest["types"] as? List<*>).orEmpty().filterIsInstance<String>()
        out["resources"] = (manifest["resources"] as? List<*>).orEmpty().map { resource ->
            if (resource != "stream") {
                resource
            } else {
                mapOf(
                    "name" to "stream",
                    "types" to (types + listOf(StremioTypes.MOVIE, StremioTypes.SERIES)).distinct(),
                    "idPrefixes" to (prefixes + IMDB_PREFIX).distinct(),
                )
            }
        }
        return out
    }

    override suspend fun otherTitleStreams(internalName: String, type: String, id: String): AddonResponse? {
        awaitReady()
        val installed = state.installed.firstOrNull { it.internalName == internalName } ?: return null
        if (!servable(installed)) return null
        // Not used for other titles: answered at once, nothing loads.
        if (!useForOtherTitles(installed)) return AddonResponse.ok(mapOf("streams" to emptyList<Any>()))
        return otherTitles.streams(internalName, installed.plugin.version, type, id)
    }

    override suspend fun extensionSettings(internalName: String): ExtensionSettingsView? {
        awaitReady()
        val installed = state.installed.firstOrNull { it.internalName == internalName } ?: return null
        return settingsView(installed)
    }

    override suspend fun updateExtensionSettings(internalName: String, useForOtherTitles: Boolean?): ExtensionSettingsView? {
        awaitReady()
        return lock.withLock {
            val installed = state.installed.firstOrNull { it.internalName == internalName } ?: return@withLock null
            val settings = state.extensionSettings.toMutableMap()
            val updated = (settings[internalName] ?: ExtensionSettings()).copy(useForOtherTitles = useForOtherTitles)
            if (updated == ExtensionSettings()) settings.remove(internalName) else settings[internalName] = updated
            state = state.copy(extensionSettings = settings)
            store.save(state)
            settingsView(installed)
        }
    }

    private fun settingsView(installed: InstalledExtension) = ExtensionSettingsView(
        internalName = installed.internalName,
        useForOtherTitles = useForOtherTitles(installed),
        useForOtherTitlesDefault = useForOtherTitlesDefault(installed),
    )

    override suspend fun <T> withAddon(internalName: String, block: suspend (StremioAddon) -> T): T? {
        awaitReady()
        if (!servable(internalName)) return null
        return withLoaded(internalName, nested = false) { loaded -> loaded.addon?.let { block(it) } }
    }

    /** The loaded plugin of [internalName], for its settings screen. */
    suspend fun loadedPlugin(internalName: String): LoadedPlugin? {
        awaitReady()
        return withLoaded(internalName, nested = false) { it.loaded }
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
        val loaded = installed?.let { live[it.internalName] }
        val entry = installed?.let { validIndex(it) }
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
            hasSettings = loaded?.loaded?.hasSettings ?: entry?.hasSettings ?: false,
            error = installed?.let { errors[it.internalName] ?: entry?.error },
            useForOtherTitles = installed?.let { useForOtherTitles(it) },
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
        const val NO_SOURCES = "This extension has no sources to browse: it only adds features to the CloudStream app (such as more repositories or settings)."
        const val MISSING_FILE = "The extension file is missing; install it again."

        /** `-Dyorin.eagerLoad=true`: load every installed extension at start and keep them all, as engines before 0.1.11. */
        const val EAGER_LOAD_PROPERTY = "yorin.eagerLoad"

        /** `-Dyorin.maxLoadedExtensions=<n>`: how many extensions stay loaded at most. */
        const val MAX_LOADED_PROPERTY = "yorin.maxLoadedExtensions"

        const val INDEX_FILE = "extensions-index.json"

        /** Which title of each extension a regular title (IMDb id) is, kept for days (see [MatchCache]). */
        const val OTHER_TITLES_FILE = "other-titles-cache.json"
        private const val MAX_OTHER_TITLE_SEARCHES = 3
        private const val IMDB_PREFIX = "tt"
        private const val SLOT_POLL_MS = 500L

        /** From the property, else one per 64 MB of maximum heap, at least 3 (768 MB: 12; 256 MB: 4). */
        fun defaultMaxLoaded(): Int {
            System.getProperty(MAX_LOADED_PROPERTY)?.trim()?.toIntOrNull()?.let { return it.coerceAtLeast(1) }
            val heapMb = Runtime.getRuntime().maxMemory() / (1024 * 1024)
            return (heapMb / 64).toInt().coerceAtLeast(3)
        }
        const val MAX_EXTENSION_BYTES = 50L * 1024 * 1024

        /** A file under this share of the repository's `fileSize` counts as truncated (a stale size may be a bit off). */
        const val TRUNCATED_BELOW = 0.9
        private const val STALE_MS = 15 * 60_000L
    }
}
