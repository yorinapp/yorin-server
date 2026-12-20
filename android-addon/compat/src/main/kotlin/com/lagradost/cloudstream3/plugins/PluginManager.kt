// Derived from recloudstream/cloudstream (GPL-3.0), commit 2c2029a1a7, app/src/main/java/com/lagradost/cloudstream3/plugins/PluginManager.kt
// Only what extensions call: the list of loaded plugins and unloading one. The loaders (JvmPluginLoader, the add-on's
// DexPluginLoader) record what they load here and install the unloader; downloading and repositories are the engine's.
package com.lagradost.cloudstream3.plugins

import com.fasterxml.jackson.annotation.JsonProperty

// Data class for internal storage
data class PluginData(
    @JsonProperty("internalName") val internalName: String,
    @JsonProperty("url") val url: String?,
    @JsonProperty("isOnline") val isOnline: Boolean,
    @JsonProperty("filePath") val filePath: String,
    @JsonProperty("version") val version: Int,
)

object PluginManager {
    const val TAG = "PluginManager"

    private val loaded = LinkedHashMap<String, PluginData>()

    /** Set by the loader: unloads the plugin loaded from this file. */
    @Volatile
    var unloader: ((String) -> Unit)? = null

    /** The loader calls this after a plugin loaded from [filePath]. */
    fun registerLoaded(filePath: String, internalName: String) {
        synchronized(loaded) {
            loaded[filePath] = PluginData(internalName, null, true, filePath, 1)
        }
    }

    /** The loader calls this after a plugin was unloaded. */
    fun registerUnloaded(filePath: String) {
        synchronized(loaded) { loaded.remove(filePath) }
    }

    fun getPluginsOnline(): Array<PluginData> = synchronized(loaded) { loaded.values.toTypedArray() }

    fun getPluginsLocal(): Array<PluginData> = emptyArray()

    fun unloadPlugin(absolutePath: String) {
        runCatching { unloader?.invoke(absolutePath) }
    }
}
