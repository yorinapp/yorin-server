package app.yorin.cloudstream.engine

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.plugins.BasePlugin
import java.io.File

/** A loaded `.cs3`: the plugin instance and the providers it registered. */
class LoadedPlugin(
    val plugin: BasePlugin,
    val apis: List<MainAPI>,
    val hasSettings: Boolean,
)

interface PluginLoader {
    /** @throws Throwable with a useful message when the file can't be loaded */
    fun load(file: File): LoadedPlugin

    /** True when [load] of [file] is quick (nothing to convert): the engine loads those first at start. */
    fun isReady(file: File): Boolean = true

    fun unload(loaded: LoadedPlugin)

    /** Lets the loader say which part of [load] it is in ("converting", "loading"); the engine shows it in its status. */
    fun onPhase(listener: (String) -> Unit) {}
}
