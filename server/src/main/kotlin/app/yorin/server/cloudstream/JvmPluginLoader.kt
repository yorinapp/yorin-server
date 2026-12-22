package app.yorin.server.cloudstream

import android.content.Context
import android.util.Log
import app.yorin.cloudstream.engine.LoadedPlugin
import app.yorin.cloudstream.engine.PluginLoader
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.APIHolder.removePluginMapping
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.extractorApis
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.deser.DeserializerCache
import com.fasterxml.jackson.databind.ser.DefaultSerializerProvider
import java.io.File
import java.net.URLClassLoader
import java.security.CodeSource
import java.security.ProtectionDomain
import java.security.cert.Certificate
import java.util.jar.JarFile
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/**
 * Loads a `.cs3` on the JVM the way CloudStream's PluginManager does on Android (and the Android add-on's
 * DexPluginLoader): the plugin class named in `manifest.json`, then `load(context)`. The dex code is converted to a
 * jar first ([DexConverter]) and loaded with a class loader whose parent holds CloudStream's library and the
 * Android stand-ins (android-compat).
 */
class JvmPluginLoader(
    private val context: Context,
    private val converter: DexConverter,
) : PluginLoader {

    private val loaders = ConcurrentHashMap<String, PluginClassLoader>()

    private val byPath = ConcurrentHashMap<String, LoadedPlugin>()

    init {
        // What an extension's PluginManager.unloadPlugin(path) reaches.
        PluginManager.unloader = { path -> byPath[path]?.let { unload(it) } }
    }

    @Volatile
    private var phase: (String) -> Unit = {}

    override fun onPhase(listener: (String) -> Unit) {
        phase = listener
    }

    override fun isReady(file: File): Boolean = converter.isConverted(file)

    override fun load(file: File): LoadedPlugin {
        val manifestText = ZipFile(file).use { zip ->
            val entry = zip.getEntry("manifest.json") ?: throw IllegalStateException("not a .cs3: no manifest.json")
            zip.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
        }
        val manifest = parseJson<BasePlugin.Manifest>(manifestText)
        val className = manifest.pluginClassName ?: throw IllegalStateException("manifest.json has no pluginClassName")
        // `requiresResources` is mostly for an extension's settings screen (Android layouts), which the server never
        // shows: load it anyway, and say why only if loading fails.

        phase("converting")
        val jar = converter.jarFor(file)
        phase("loading")
        val loader = PluginClassLoader("cs3:${file.name}", jar, javaClass.classLoader)
        val instance = try {
            loader.loadClass(className).getDeclaredConstructor().newInstance() as? BasePlugin
                ?: throw IllegalStateException("$className is not a CloudStream plugin")
        } catch (t: Throwable) {
            loader.close()
            throw t
        }
        instance.filename = file.absolutePath

        try {
            if (instance is Plugin) instance.load(context) else instance.load()
        } catch (t: Throwable) {
            unregister(instance)
            loader.close()
            if (manifest.requiresResources) {
                throw UnsupportedOperationException(
                    "This extension needs Android resources, which Yorin Server does not have (${t.javaClass.simpleName})",
                    t,
                )
            }
            throw t
        }
        loaders[file.absolutePath]?.close()
        loaders[file.absolutePath] = loader
        val apis = APIHolder.allProviders.filter { it.sourcePlugin == instance.filename }
        Log.i(TAG, "Loaded ${file.name}: ${apis.size} provider(s)")
        // Settings screens are Android UI: not offered on the server.
        val result = LoadedPlugin(instance, apis, hasSettings = false)
        byPath[file.absolutePath] = result
        PluginManager.registerLoaded(file.absolutePath, manifest.name ?: file.nameWithoutExtension)
        runCatching { MainActivity.afterPluginsLoadedEvent(false) }
            .onFailure { Log.w(TAG, "afterPluginsLoadedEvent observer failed: ${it.message}") }
        return result
    }

    override fun unload(loaded: LoadedPlugin) {
        loaded.plugin.filename?.let { byPath.remove(it); PluginManager.registerUnloaded(it) }
        try {
            loaded.plugin.beforeUnload()
        } catch (t: Throwable) {
            Log.w(TAG, "beforeUnload failed: ${t.message}")
        }
        unregister(loaded.plugin)
        val classLoader = loaded.plugin.javaClass.classLoader
        loaded.plugin.filename?.let { loaders.remove(it)?.close() }
        // Nothing global may keep the extension's classes, or its class loader (and every class it defined) stays.
        if (classLoader != null && classLoader !== javaClass.classLoader) forgetClassesOf(classLoader)
    }

    /**
     * Drops what CloudStream's shared objects hold of an unloaded extension's classes: its event observers, and the
     * JSON mappers' caches of its types (bounded, but they would keep the class loader until pushed out).
     */
    private fun forgetClassesOf(classLoader: ClassLoader) {
        for (event in listOf(MainActivity.afterPluginsLoadedEvent, MainActivity.mainPluginsLoadedEvent, MainActivity.afterRepositoryLoadedEvent)) {
            runCatching { event.removeObserversOf(classLoader) }
        }
        for (mapper in listOfNotNull(runCatching { com.lagradost.cloudstream3.mapper }.getOrNull())) {
            runCatching { mapper.typeFactory.clearCache() }
            runCatching { (mapper.serializerProviderInstance as? DefaultSerializerProvider)?.flushCachedSerializers() }
            runCatching { (mapper.serializerProvider as? DefaultSerializerProvider)?.flushCachedSerializers() }
            runCatching {
                val context = mapper.deserializationContext
                val field = DeserializationContext::class.java.getDeclaredField("_cache").apply { isAccessible = true }
                (field.get(context) as? DeserializerCache)?.flushCachedDeserializers()
            }
        }
    }

    private fun unregister(plugin: BasePlugin) {
        val filename = plugin.filename ?: return
        APIHolder.apis.filter { it.sourcePlugin == filename }.forEach { removePluginMapping(it) }
        APIHolder.allProviders.withLock {
            APIHolder.allProviders.removeAll { it.sourcePlugin == filename }
        }
        extractorApis.withLock {
            extractorApis.removeAll { it.sourcePlugin == filename }
        }
    }

    private companion object {
        const val TAG = "JvmPluginLoader"
    }
}

/**
 * The class loader of one extension. Its classes are defined with one shared [ProtectionDomain] that names no class
 * loader: a thread an extension's code starts (a pool's worker, a Looper) keeps the protection domains of the code
 * that started it for as long as it runs, and with URLClassLoader's own domains that kept the whole extension loaded
 * after it was unloaded. Classes are read from the jar opened once; [close] closes it.
 */
internal class PluginClassLoader(name: String, jar: File, parent: ClassLoader) :
    URLClassLoader(name, arrayOf(jar.toURI().toURL()), parent) {

    private val jarFile = JarFile(jar)

    override fun findClass(name: String): Class<*> {
        val entry = jarFile.getJarEntry(name.replace('.', '/') + ".class") ?: throw ClassNotFoundException(name)
        val bytes = jarFile.getInputStream(entry).use { it.readBytes() }
        val pkg = name.substringBeforeLast('.', "")
        if (pkg.isNotEmpty() && getDefinedPackage(pkg) == null) {
            runCatching { definePackage(pkg, null, null, null, null, null, null, null) }
        }
        return defineClass(name, bytes, 0, bytes.size, DOMAIN)
    }

    override fun close() {
        try {
            super.close()
        } finally {
            jarFile.close()
        }
    }

    private companion object {
        val DOMAIN = ProtectionDomain(CodeSource(null, null as Array<Certificate>?), null)
    }
}
