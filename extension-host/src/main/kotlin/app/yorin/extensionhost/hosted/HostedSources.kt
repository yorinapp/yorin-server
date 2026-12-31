package app.yorin.extensionhost.hosted

import app.yorin.extensionhost.ApkSignatures
import app.yorin.extensionhost.BinaryXml
import app.yorin.extensionhost.DexConverter
import app.yorin.extensionhost.ExtensionHost.HostException
import app.yorin.extensionhost.string
import app.yorin.extensionhost.stringOrNull
import app.yorin.sourcehosts.ExtensionClassLoader
import app.yorin.sourcehosts.HostedMangaSource
import app.yorin.sourcehosts.NotLoaded
import app.yorin.sourcehosts.SourceIds
import app.yorin.sourcehosts.ireader.IReaderEnvironment
import app.yorin.sourcehosts.ireader.IReaderHost
import app.yorin.sourcehosts.kotatsu.KotatsuEnvironment
import app.yorin.sourcehosts.kotatsu.KotatsuHost
import app.yorin.sourcehosts.shosetsu.ShosetsuHost
import app.yorin.sourcehosts.shosetsu.ShosetsuRepo
import app.yorin.sourcehosts.shosetsu.ShosetsuRepoParser
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.Source
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.Request
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.jar.JarFile
import java.util.zip.ZipFile

/**
 * Kotatsu parser files, Shosetsu Lua extensions and IReader extensions on the JVM (yorinapp/yorin
 * docs/sources-everywhere.md, step 4), through the `source-hosts` module: the same calls, files and answers as the
 * Android hosts (`HostedSources` of the Flutter plugin), so every app reads them with one client.
 *
 * They join the extension host as extensions with the package names `kotatsu:<file>`, `shosetsu:<id>` and the IReader
 * extension's own package: Kotatsu parsers as manga sources ([HostedCatalogue]), Shosetsu and IReader sources as
 * Tsundoku-shaped novel sources ([HostedNovelCatalogue], `"novel": true`, read with `pageText`).
 *
 * Calls ([call]):
 * - `hosted.repo` `{format: "shosetsu" | "ireader", url}`: `{name, entries: [{id, pkg, name, lang, version, iconUrl,
 *   apkUrl?, jarUrl?, installed, installedVersion?}]}`; Shosetsu's id is its repository id, IReader's its package.
 * - `hosted.install` `{format: "kotatsu", url | path, name?}`, `{format: "shosetsu", repoUrl, id}` or
 *   `{format: "ireader", jarUrl | apkUrl | path}`: the installed extension, as `install` answers.
 *
 * On the JVM a Kotatsu file may be a plain parsers JAR (loaded as is, [KotatsuHost.loadJar]) or one with dex code
 * (`classes.dex`, an APK or a dexed JAR: converted with the host's dex2jar first). An IReader APK is converted the same
 * way; an IReader JAR is loaded as is. Files live under `<dataDir>/hosted`.
 */
class HostedSources(
    dataDir: File,
    private val network: NetworkHelper,
    private val converter: DexConverter,
    private val hostLoader: ClassLoader = HostedSources::class.java.classLoader,
) {
    private val root = File(dataDir, "hosted")
    private val json = Json { ignoreUnknownKeys = true }
    private val kotatsuJs = KotatsuJs()
    // Files dexed for Android before 7.0 call D8's interface companions (`Interface$-CC`), which the JVM host lacks.
    private val extensionParent: ClassLoader = DesugarCompanions(hostLoader)

    /** One hosted extension as the host lists it. */
    class Loaded(
        val pkgName: String,
        val name: String,
        val format: String,
        val versionName: String,
        val sources: List<Source>,
        val closeables: List<Closeable> = emptyList(),
    )

    /** One that did not load, with why in words. */
    class Failed(val pkgName: String, val name: String, val format: String, val versionName: String, val message: String)

    private var loaded: List<Loaded>? = null
    private var failed: List<Failed> = emptyList()

    /** Warnings of the last load: sources in an extension that cannot run (`NotLoaded`). */
    var skipped: List<String> = emptyList()
        private set

    @Synchronized
    fun installed(): List<Loaded> = loaded ?: reload()

    @Synchronized
    fun notLoaded(): List<Failed> {
        if (loaded == null) reload()
        return failed
    }

    fun owns(pkgName: String): Boolean = pkgName.startsWith(KOTATSU_PREFIX) || pkgName.startsWith(SHOSETSU_PREFIX) ||
        installed().any { it.pkgName == pkgName } || notLoaded().any { it.pkgName == pkgName }

    fun call(method: String, args: JsonObject): JsonElement = when (method) {
        "hosted.repo" -> repo(args)
        "hosted.install" -> synchronized(installLock) { install(args) }
        else -> throw HostException("unknownMethod", "unknown method $method")
    }

    private val installLock = Any()

    @Synchronized
    fun uninstall(pkgName: String): Boolean {
        val found = installed().any { it.pkgName == pkgName } || failed.any { it.pkgName == pkgName }
        when {
            pkgName.startsWith(KOTATSU_PREFIX) -> {
                val stem = pkgName.removePrefix(KOTATSU_PREFIX)
                File(root, "kotatsu/$stem.jar").delete()
                File(root, "kotatsu/converted/$stem.jar").delete()
                File(root, "settings/kotatsu-$stem.json").delete()
            }
            pkgName.startsWith(SHOSETSU_PREFIX) -> {
                val id = pkgName.removePrefix(SHOSETSU_PREFIX)
                writeShosetsu(readShosetsu().filterNot { it.id == id })
                File(root, "shosetsu/$id.lua").delete()
            }
            else -> {
                File(root, "ireader/$pkgName.apk").delete()
                File(root, "ireader/$pkgName.jar").delete()
                File(root, "ireader/converted/$pkgName.jar").delete()
            }
        }
        unload()
        return found
    }

    /** Drops what is loaded, so the next call loads the files again. */
    @Synchronized
    fun unload() {
        loaded?.forEach { l -> l.closeables.forEach { runCatching { it.close() } } }
        loaded = null
    }

    // ---- loading ----

    private fun reload(): List<Loaded> {
        val extensions = ArrayList<Loaded>()
        val broken = ArrayList<Failed>()
        val warnings = ArrayList<String>()
        File(root, "kotatsu").listFiles { f -> f.isFile && f.extension == "jar" }?.sortedBy { it.name }?.forEach { file ->
            val stem = file.nameWithoutExtension
            attempt(KOTATSU_PREFIX + stem, prettify(stem), KotatsuHost.FORMAT, "1", extensions, broken) { loadKotatsu(file, stem, warnings) }
        }
        readShosetsu().forEach { entry ->
            attempt(SHOSETSU_PREFIX + entry.id, entry.name, ShosetsuHost.FORMAT, entry.version, extensions, broken) { loadShosetsu(entry) }
        }
        File(root, "ireader").listFiles { f -> f.isFile && (f.extension == "apk" || f.extension == "jar") }
            ?.sortedBy { it.name }?.forEach { file ->
                val meta = runCatching { readMeta(file) }.getOrNull()
                attempt(file.nameWithoutExtension, meta?.label ?: file.nameWithoutExtension, IReaderHost.FORMAT, meta?.version ?: "1", extensions, broken) {
                    loadIReader(file, warnings)
                }
            }
        loaded = extensions
        failed = broken
        skipped = warnings
        return extensions
    }

    private class Attempt(val label: String, val sources: List<Source>, val closeables: List<Closeable>)

    private fun attempt(
        pkgName: String,
        name: String,
        format: String,
        version: String,
        into: MutableList<Loaded>,
        broken: MutableList<Failed>,
        load: () -> Attempt,
    ) {
        try {
            val result = load()
            if (result.sources.isEmpty()) {
                result.closeables.forEach { runCatching { it.close() } }
                broken += Failed(pkgName, result.label.ifEmpty { name }, format, version, "This $format extension has no source Yorin can run")
            } else {
                into += Loaded(pkgName, result.label.ifEmpty { name }, format, version, result.sources, result.closeables)
            }
        } catch (e: Throwable) {
            broken += Failed(pkgName, name, format, version, reasonOf(e))
        }
    }

    private fun reasonOf(e: Throwable): String = when (e) {
        is HostException, is IllegalStateException -> e.message.orEmpty()
        else -> "${(e.cause ?: e).javaClass.simpleName}: ${(e.cause ?: e).message}"
    }

    private fun headers(): Headers = Headers.Builder().add("User-Agent", network.defaultUserAgentProvider()).build()

    private fun loadKotatsu(file: File, stem: String, warnings: MutableList<String>): Attempt {
        val jar = if (hasDex(file)) converted(file, File(root, "kotatsu/converted/$stem.jar")) else file
        val settings = HostedSettingsStore(File(root, "settings/kotatsu-$stem.json")) {
            // A parser reads its domain when it starts: load the file again.
            unload()
        }
        val environment = KotatsuEnvironment(
            httpClient = network.client,
            userAgent = network.defaultUserAgentProvider(),
            locales = listOf(Locale.getDefault(), Locale.ENGLISH).distinct(),
            // The parser asks by its name; the screen keeps values by source id (SourceIds' rule).
            setting = { name, key -> settings.value(SourceIds.of(KotatsuHost.FORMAT, name), key) },
            // No WebView here: Rhino, interpreted, answers as WebView.evaluateJavascript does.
            evaluateJs = { script -> kotatsuJs.evaluate(script) },
        )
        val result = KotatsuHost.loadJar(jar, environment, extensionParent)
        warnings += result.notLoaded.map { "$stem: ${it.name}: ${it.reason}" }
        val sources = result.sources.map { HostedCatalogue(it, network.client, headers(), settings) }
        val loader = result.sources.firstOrNull()?.javaClass?.classLoader as? Closeable
        return Attempt(prettify(stem), sources, listOfNotNull(loader))
    }

    private fun loadShosetsu(entry: InstalledScript): Attempt {
        val script = File(root, "shosetsu/${entry.id}.lua").readText()
        val result = ShosetsuHost.load(
            script,
            network.client,
            { lib -> File(root, "shosetsu/lib/${safe(lib)}.lua").takeIf { it.isFile }?.readText() },
            entry.lang,
        )
        val source = result.source ?: throw IllegalStateException(result.notLoaded?.reason ?: "This Shosetsu extension did not load")
        return Attempt(entry.name, listOf(HostedNovelCatalogue(source, network.client, headers())), emptyList())
    }

    private fun loadIReader(file: File, warnings: MutableList<String>): Attempt {
        val meta = readMeta(file)
        val jar = if (file.extension == "apk") converted(file, File(root, "ireader/converted/${file.nameWithoutExtension}.jar")) else file
        val loader = ExtensionClassLoader(jar, extensionParent, hostPrefixes = listOf("ireader.core."))
        val classes = meta.sourceClasses.ifEmpty { sourceClassesIn(loader) }
        if (classes.isEmpty()) {
            loader.close()
            throw IllegalStateException("This IReader extension names no source, so Yorin cannot add it")
        }
        val environment = IReaderEnvironment(network.client) { sourceClass ->
            FilePreferenceStore(File(root, "ireader-prefs/${safe(sourceClass)}.json"))
        }
        val result = IReaderHost.load(loader, classes, environment)
        warnings += result.notLoaded.map { "${meta.pkg}: ${it.name}: ${it.reason}" }
        return Attempt(meta.label, result.sources.map { HostedNovelCatalogue(it, network.client, headers()) }, listOf(loader))
    }

    /** A JAR without metadata: its public classes that implement IReader's `Source` (none abstract). */
    private fun sourceClassesIn(loader: ExtensionClassLoader): List<String> {
        val api = runCatching { Class.forName("ireader.core.source.Source", false, loader) }.getOrNull() ?: return emptyList()
        return loader.classNames.filterNot { it.startsWith("ireader.core.") }.filter { name ->
            val cls = runCatching { Class.forName(name, false, loader) }.getOrNull() ?: return@filter false
            api.isAssignableFrom(cls) && !cls.isInterface && !java.lang.reflect.Modifier.isAbstract(cls.modifiers)
        }
    }

    /** [file]'s dex code as a JAR, converted once and kept while [file] stays the same. */
    private fun converted(file: File, target: File): File {
        val stamp = File(target.path + ".sha256")
        val hash = ApkSignatures.sha256(file.readBytes())
        if (target.isFile && stamp.isFile && stamp.readText() == hash) return target
        target.parentFile?.mkdirs()
        try {
            converter.convert(file, target)
        } catch (e: Exception) {
            target.delete()
            throw IllegalStateException("Yorin could not convert this file's dex code: ${e.message}")
        }
        stamp.writeText(hash)
        return target
    }

    private fun hasDex(file: File): Boolean = try {
        ZipFile(file).use { it.getEntry("classes.dex") != null }
    } catch (_: IOException) {
        false
    }

    private class IReaderMeta(val pkg: String, val label: String, val version: String, val sourceClasses: List<String>)

    /**
     * An IReader extension's package, label, version and source classes: from an APK's manifest (the `ireader`
     * feature and the `source.class` metadata, `confirm` against a user's extension), or for a JAR from its file name.
     */
    private fun readMeta(file: File): IReaderMeta {
        if (file.extension != "apk") return IReaderMeta(file.nameWithoutExtension, prettify(file.nameWithoutExtension.substringAfterLast('.')), "1", emptyList())
        val manifest = try {
            val bytes = ZipFile(file).use { zip ->
                val entry = zip.getEntry("AndroidManifest.xml") ?: throw IllegalStateException("no manifest")
                zip.getInputStream(entry).use { it.readBytes() }
            }
            BinaryXml.parse(bytes)
        } catch (e: Exception) {
            throw IllegalStateException("This file is not an Android app, so Yorin cannot add it")
        }
        val pkg = manifest.string("package") ?: throw IllegalStateException("This file is not an Android app, so Yorin cannot add it")
        val isIReader = manifest.children("uses-feature").any { it.string("name")?.startsWith("ireader") == true }
        if (!isIReader) throw IllegalStateException("This app is not an IReader extension, so Yorin cannot add it")
        val application = manifest.child("application")
        val declared = application?.children("meta-data")
            ?.firstOrNull { it.string("name") == "source.class" }?.string("value").orEmpty()
        val classes = declared.split(';', ',').map { it.trim() }.filter { it.isNotEmpty() }
            .map { if (it.startsWith(".")) pkg + it else it }
        val label = (application?.string("label") ?: pkg).removePrefix("IReader: ")
        return IReaderMeta(pkg, label, manifest.string("versionName") ?: "1", classes)
    }

    // ---- install ----

    private fun install(args: JsonObject): JsonElement {
        val pkg = when (args.string("format")) {
            KotatsuHost.FORMAT -> installKotatsu(args)
            ShosetsuHost.FORMAT -> installShosetsu(args)
            IReaderHost.FORMAT -> installIReader(args)
            else -> throw HostException("unsupported", "this host does not run that format")
        }
        val extension = synchronized(this) {
            unload()
            installed().firstOrNull { it.pkgName == pkg }
        }
        if (extension == null) {
            val why = notLoaded().firstOrNull { it.pkgName == pkg }?.message ?: "it has no source Yorin can run"
            uninstall(pkg)
            throw HostException("unsupported", why)
        }
        return extension(extension)
    }

    private fun installKotatsu(args: JsonObject): String {
        val tmp = download(args, "kotatsu", ".jar")
        try {
            val isJar = try {
                JarFile(tmp).use { true }
            } catch (_: IOException) {
                false
            }
            if (!isJar) throw HostException("malformed", "This is not a JAR file, so Yorin cannot add it as Kotatsu parsers")
            val stem = safe(args.stringOrNull("name") ?: nameOf(args, "kotatsu-parsers").removeSuffix(".jar").removeSuffix(".apk"))
            place(tmp, File(root, "kotatsu/$stem.jar"))
            File(root, "kotatsu/converted/$stem.jar").delete()
            return KOTATSU_PREFIX + stem
        } finally {
            tmp.delete()
        }
    }

    private fun installIReader(args: JsonObject): String {
        val jarUrl = args.stringOrNull("jarUrl")
        val isApk = jarUrl == null && (args.stringOrNull("apkUrl") != null || nameOf(args, "").substringBefore('?').endsWith(".apk"))
        val tmp = download(args, "ireader", if (isApk) ".apk" else ".jar", preferred = jarUrl)
        try {
            val meta = try {
                readMeta(if (isApk) tmp else File(tmp.parentFile, safe(args.stringOrNull("pkg") ?: nameOf(args, "ireader-extension").removeSuffix(".jar")) + ".jar"))
            } catch (e: IllegalStateException) {
                throw HostException("unsupported", e.message.orEmpty())
            }
            val pkg = safe(args.stringOrNull("pkg") ?: meta.pkg)
            File(root, "ireader/$pkg.apk").delete()
            File(root, "ireader/$pkg.jar").delete()
            File(root, "ireader/converted/$pkg.jar").delete()
            place(tmp, File(root, "ireader/$pkg.${if (isApk) "apk" else "jar"}"))
            return pkg
        } finally {
            tmp.delete()
        }
    }

    private fun installShosetsu(args: JsonObject): String {
        val repoUrl = args.string("repoUrl")
        val id = args.string("id")
        val repo = fetchShosetsu(repoUrl)
        val entry = repo.scripts.firstOrNull { it.id.toString() == id }
            ?: throw HostException("notFound", "the repository has no extension $id")
        val script = fetchText(entry.scriptUrl)
        // The index's `md5` (an MD5, or in some repositories a SHA-256) is not checked: Shosetsu itself only keeps it to
        // see updates, and repositories often publish it stale, so checking it turned away extensions Shosetsu installs.
        val libs = LinkedHashMap<String, String>()
        var pending = requiredLibraries(script)
        while (pending.isNotEmpty()) {
            val next = ArrayList<String>()
            for (name in pending) {
                if (name in libs) continue
                val library = repo.libraries.firstOrNull { it.name == name } ?: continue
                val text = fetchText(library.url)
                libs[name] = text
                next += requiredLibraries(text)
            }
            pending = next
        }
        synchronized(this) {
            val dir = File(root, "shosetsu/lib").apply { mkdirs() }.parentFile
            for ((name, text) in libs) File(dir, "lib/${safe(name)}.lua").writeText(text)
            File(dir, "${safe(id)}.lua").writeText(script)
            val keep = readShosetsu().filterNot { it.id == id }
            writeShosetsu(keep + InstalledScript(id, entry.name, entry.lang, entry.version, repoUrl, entry.imageUrl))
        }
        return SHOSETSU_PREFIX + id
    }

    private fun requiredLibraries(script: String): List<String> =
        Regex("""[Rr]equire\s*\(?\s*["']([^"']+)["']""").findAll(script).map { it.groupValues[1] }.distinct().toList()

    private fun repo(args: JsonObject): JsonElement = when (val format = args.string("format")) {
        ShosetsuHost.FORMAT -> {
            val url = repoAddress(args.string("url"))
            val repo = fetchShosetsu(url)
            val installed = synchronized(this) { readShosetsu() }.associateBy { it.id }
            buildJsonObject {
                put("name", url.substringBeforeLast('/').substringAfterLast('/'))
                put("url", repo.url)
                put("entries", buildJsonArray {
                    for (e in repo.scripts) add(buildJsonObject {
                        put("id", e.id.toString())
                        put("pkg", SHOSETSU_PREFIX + e.id)
                        put("name", e.name)
                        put("lang", e.lang)
                        put("version", e.version)
                        put("iconUrl", e.imageUrl)
                        put("installed", installed.containsKey(e.id.toString()))
                        put("installedVersion", installed[e.id.toString()]?.version)
                    })
                })
            }
        }
        IReaderHost.FORMAT -> {
            val url = args.string("url")
            val body = try {
                json.parseToJsonElement(fetchText(url))
            } catch (e: kotlinx.serialization.SerializationException) {
                throw HostException("malformed", "this is not an IReader repository")
            }
            val base = url.substringBefore('#').substringBefore('?').substringBeforeLast('/')
            val installed = installed().associateBy { it.pkgName }
            buildJsonObject {
                put("name", base.substringAfterLast('/'))
                put("url", url)
                put("entries", buildJsonArray {
                    for (element in (body as? JsonArray).orEmpty()) {
                        val o = element as? JsonObject ?: continue
                        val pkg = o["pkg"]?.text() ?: continue
                        val apk = o["apk"]?.text()
                        val jar = o["jar"]?.text()
                        if (apk == null && jar == null) continue
                        val label = o["name"]?.text() ?: pkg
                        add(buildJsonObject {
                            put("id", pkg)
                            put("pkg", pkg)
                            put("name", label.removePrefix("IReader: "))
                            put("lang", o["lang"]?.text() ?: "all")
                            put("version", o["version"]?.text() ?: o["ver"]?.text() ?: "")
                            apk?.let { put("apkUrl", if (it.startsWith("http")) it else "$base/apk/$it") }
                            // The JAR is the desktop build of the same extension: the JVM host runs it without dex2jar.
                            jar?.let { put("jarUrl", if (it.startsWith("http")) it else "$base/jar/$it") }
                            put("iconUrl", "$base/icon/$pkg.png")
                            put("installed", pkg in installed)
                            installed[pkg]?.let { put("installedVersion", it.versionName) }
                        })
                    }
                })
            }
        }
        else -> throw HostException("unsupported", "this host does not run $format repositories")
    }

    private fun JsonElement.text(): String? = (this as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    /** A `shosetsu://` link's repository, a folder's `index.json`, or the address itself. */
    private fun repoAddress(url: String): String {
        if (url.startsWith("shosetsu://")) {
            val query = url.substringAfter('?', "")
            val inner = query.split('&').firstOrNull { it.startsWith("url=") }?.removePrefix("url=")
                ?: throw HostException("badRequest", "this Shosetsu link names no repository")
            return java.net.URLDecoder.decode(inner, Charsets.UTF_8)
        }
        return url
    }

    private fun fetchShosetsu(url: String): ShosetsuRepo {
        val address = repoAddress(url)
        val index = if (address.substringBefore('?').endsWith(".json")) address else address.trimEnd('/') + "/index.json"
        return try {
            ShosetsuRepoParser.parse(index, fetchText(index))
        } catch (e: kotlinx.serialization.SerializationException) {
            throw HostException("malformed", "this is not a Shosetsu repository")
        } catch (e: IllegalArgumentException) {
            throw HostException("malformed", "this is not a Shosetsu repository")
        }
    }

    // ---- files and network ----

    private fun fetchText(url: String): String = try {
        network.client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) throw HostException("http", "HTTP ${response.code}")
            response.body.string()
        }
    } catch (e: IOException) {
        throw HostException("network", e.message ?: e.javaClass.simpleName)
    } catch (e: IllegalArgumentException) {
        throw HostException("badRequest", "that is not a web address")
    }

    private fun download(args: JsonObject, folder: String, suffix: String, preferred: String? = null): File {
        root.mkdirs()
        val tmp = File.createTempFile("hosted_$folder", suffix, root)
        try {
            val path = args.stringOrNull("path")
            if (path != null && preferred == null) {
                val from = File(path)
                if (!from.isFile) throw HostException("notFound", "there is no file at $path")
                from.copyTo(tmp, overwrite = true)
            } else {
                val url = preferred ?: args.stringOrNull("url") ?: args.string("apkUrl")
                try {
                    network.client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                        if (!response.isSuccessful) throw HostException("http", "HTTP ${response.code}")
                        tmp.outputStream().use { out -> response.body.byteStream().copyTo(out) }
                    }
                } catch (e: IOException) {
                    throw HostException("network", e.message ?: e.javaClass.simpleName)
                } catch (e: IllegalArgumentException) {
                    throw HostException("badRequest", "that is not a web address")
                }
            }
            return tmp
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
    }

    private fun nameOf(args: JsonObject, fallback: String): String {
        val source = args.stringOrNull("path") ?: args.stringOrNull("jarUrl") ?: args.stringOrNull("url") ?: args.stringOrNull("apkUrl")
            ?: return fallback
        return source.substringBefore('#').substringBefore('?').substringAfterLast('/').ifEmpty { fallback }
    }

    private fun safe(name: String): String = name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "extension" }

    private fun prettify(stem: String): String = stem.replace('_', ' ').replace('-', ' ').trim()

    /** Moves [from] into [to], replacing the file there. */
    private fun place(from: File, to: File) {
        synchronized(this) {
            to.parentFile?.mkdirs()
            to.delete()
            if (!from.renameTo(to)) from.copyTo(to, overwrite = true)
            unload()
        }
    }

    // ---- Shosetsu's installed list ----

    private class InstalledScript(
        val id: String,
        val name: String,
        val lang: String,
        val version: String,
        val repoUrl: String,
        val imageUrl: String?,
    )

    private fun readShosetsu(): List<InstalledScript> {
        val file = File(root, "shosetsu/installed.json")
        if (!file.isFile) return emptyList()
        return try {
            json.parseToJsonElement(file.readText()).jsonArray.mapNotNull { e ->
                val o = e.jsonObject
                InstalledScript(
                    id = o["id"]?.text() ?: return@mapNotNull null,
                    name = o["name"]?.text() ?: "",
                    lang = o["lang"]?.text() ?: "en",
                    version = o["version"]?.text() ?: "0.0.0",
                    repoUrl = o["repoUrl"]?.text() ?: "",
                    imageUrl = o["imageUrl"]?.text(),
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun writeShosetsu(list: List<InstalledScript>) {
        val file = File(root, "shosetsu/installed.json").also { it.parentFile?.mkdirs() }
        file.writeText(
            buildJsonArray {
                for (s in list) add(buildJsonObject {
                    put("id", s.id); put("name", s.name); put("lang", s.lang); put("version", s.version)
                    put("repoUrl", s.repoUrl); put("imageUrl", s.imageUrl)
                })
            }.toString(),
        )
    }

    // ---- JSON forms (the host's `installed` and `sources` shapes) ----

    /** [l] as `installed` lists it, without the sources in [hidden] (their id is taken by an earlier source). */
    fun extension(l: Loaded, hidden: Set<Any> = emptySet()) = buildJsonObject {
        put("pkgName", l.pkgName)
        put("family", "manga")
        put("format", l.format)
        put("name", l.name)
        put("versionName", l.versionName)
        put("versionCode", l.versionName.filter { it.isDigit() }.toLongOrNull() ?: 1L)
        put("libVersion", 1.0)
        put("contentWarning", "SAFE")
        put("signatures", JsonArray(emptyList()))
        val shown = l.sources.filter { it !in hidden }
        val langs = shown.map { it.lang }.toSet()
        put("lang", when (langs.size) { 0 -> ""; 1 -> langs.first(); else -> "all" })
        put("sources", JsonArray(shown.map { source(it, l.pkgName) }))
    }

    fun failure(f: Failed) = buildJsonObject {
        put("pkgName", f.pkgName)
        put("name", f.name)
        put("format", f.format)
        put("versionName", f.versionName)
        put("reason", "failed")
        put("message", f.message)
    }

    fun source(source: Source, pkgName: String) = buildJsonObject {
        put("id", source.id.toString())
        put("name", source.name)
        put("lang", source.lang)
        put("supportsLatest", source.supportsLatest)
        put("pkgName", pkgName)
        put("family", "manga")
        put("configurable", source is HostedSettingsSource)
        (source as? HostedImages)?.let {
            put("format", it.format)
            put("baseUrl", it.baseUrl)
        }
        // Shosetsu and IReader: Tsundoku-shaped, listed under Novels and read with `pageText`.
        if (source is HostedNovelCatalogue) {
            put("novel", true)
            // The ids it had before (an IReader source's own id, 0.1.12 and 0.1.13): a client moves saved novels over.
            if (source.legacyIds.isNotEmpty()) put("legacyIds", JsonArray(source.legacyIds.map { JsonPrimitive(it.toString()) }))
        }
    }

    companion object {
        const val KOTATSU_PREFIX = "kotatsu:"
        const val SHOSETSU_PREFIX = "shosetsu:"
    }
}
