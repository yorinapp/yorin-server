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
import java.io.File
import java.net.URLClassLoader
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

    private val loaders = ConcurrentHashMap<String, URLClassLoader>()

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
        val loader = URLClassLoader("cs3:${file.name}", arrayOf(jar.toURI().toURL()), javaClass.classLoader)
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
        loaded.plugin.filename?.let { loaders.remove(it)?.close() }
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
