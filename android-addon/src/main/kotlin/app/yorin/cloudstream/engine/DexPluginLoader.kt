package app.yorin.cloudstream.engine

import android.content.Context
import android.content.res.AssetManager
import android.content.res.Resources
import android.util.Log
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.APIHolder.removePluginMapping
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.extractorApis
import dalvik.system.PathClassLoader
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Loads a `.cs3` the way CloudStream's PluginManager does: a PathClassLoader over the file (a ZIP with
 * `classes.dex` and `manifest.json`), the plugin class named in the manifest, then `load(context)`.
 */
class DexPluginLoader(private val context: Context) : PluginLoader {

    private val byPath = ConcurrentHashMap<String, LoadedPlugin>()

    init {
        // What an extension's PluginManager.unloadPlugin(path) reaches.
        PluginManager.unloader = { path -> byPath[path]?.let { unload(it) } }
    }

    override fun load(file: File): LoadedPlugin {
        // Android 14+ refuses to load writable dex files.
        runCatching { file.setReadOnly() }

        val loader = PathClassLoader(file.absolutePath, context.classLoader)
        val manifestText = loader.getResourceAsStream("manifest.json")?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: throw IllegalStateException("not a .cs3: no manifest.json")
        val manifest = parseJson<BasePlugin.Manifest>(manifestText)
        val className = manifest.pluginClassName ?: throw IllegalStateException("manifest.json has no pluginClassName")

        val instance = loader.loadClass(className).getDeclaredConstructor().newInstance() as? BasePlugin
            ?: throw IllegalStateException("$className is not a CloudStream plugin")
        instance.filename = file.absolutePath

        if (manifest.requiresResources) {
            // Based on https://stackoverflow.com/questions/7483568/dynamic-resource-loading-from-other-apk
            val assets = AssetManager::class.java.getDeclaredConstructor().newInstance()
            AssetManager::class.java.getMethod("addAssetPath", String::class.java).invoke(assets, file.absolutePath)
            @Suppress("DEPRECATION")
            (instance as? Plugin)?.resources = Resources(assets, context.resources.displayMetrics, context.resources.configuration)
        }

        try {
            if (instance is Plugin) instance.load(context) else instance.load()
        } catch (t: Throwable) {
            // Drop whatever the half-loaded plugin registered.
            unregister(instance)
            throw t
        }
        val apis = APIHolder.allProviders.filter { it.sourcePlugin == instance.filename }
        Log.i(TAG, "Loaded ${file.name}: ${apis.size} provider(s)")
        val result = LoadedPlugin(instance, apis, (instance as? Plugin)?.openSettings != null)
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
        // The engine unloads extensions it has not used for a while: their event observers must not keep them.
        val classLoader = loaded.plugin.javaClass.classLoader
        if (classLoader != null && classLoader !== javaClass.classLoader) {
            for (event in listOf(MainActivity.afterPluginsLoadedEvent, MainActivity.mainPluginsLoadedEvent, MainActivity.afterRepositoryLoadedEvent)) {
                runCatching { event.removeObserversOf(classLoader) }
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
        const val TAG = "DexPluginLoader"
    }
}
