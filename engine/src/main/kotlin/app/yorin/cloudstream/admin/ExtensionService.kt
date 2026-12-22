package app.yorin.cloudstream.admin

import app.yorin.cloudstream.stremio.AddonResponse
import app.yorin.cloudstream.stremio.StremioAddon

/** The `Extension` object of Bridge interface v1. */
data class ExtensionView(
    val internalName: String,
    val name: String,
    val version: Int,
    val installedVersion: Int?,
    val tvTypes: List<String>,
    val language: String?,
    val iconUrl: String?,
    val description: String?,
    val status: Int,
    val hasSettings: Boolean,
    val error: String?,
    /** Installed only: whether it answers streams of regular titles (IMDb ids) too. */
    val useForOtherTitles: Boolean? = null,
)

data class RepoView(
    val url: String,
    val name: String,
    val description: String?,
    val extensions: List<ExtensionView>,
)

/** An entry of `GET addons` before the manifest url is known. */
data class AddonInfo(val internalName: String, val name: String, val useForOtherTitles: Boolean? = null)

/**
 * An installed extension's settings kept by the engine. [useForOtherTitles]: it answers streams of regular titles
 * (IMDb ids, `tt…`) by searching itself for them; [useForOtherTitlesDefault] is what it is when never set.
 */
data class ExtensionSettingsView(
    val internalName: String,
    val useForOtherTitles: Boolean,
    val useForOtherTitlesDefault: Boolean,
)

/** A request the service can't fulfil; [status] is the HTTP status the admin API answers with. */
class ApiException(val status: Int, message: String) : Exception(message)

/** What the admin API and the add-on routes need from the engine. Implemented by [app.yorin.cloudstream.engine.Engine]. */
interface ExtensionService {
    suspend fun repos(refresh: Boolean): List<RepoView>

    /** @throws ApiException 400 when [url] isn't a CloudStream repository */
    suspend fun addRepo(url: String): RepoView

    suspend fun removeRepo(url: String): Boolean

    suspend fun install(repoUrl: String, internalName: String): ExtensionView

    suspend fun update(repoUrl: String, internalName: String): ExtensionView

    suspend fun uninstall(internalName: String): Boolean

    /** Installed extensions that can be used (loaded, or known from the index to load). */
    suspend fun addons(): List<AddonInfo>

    suspend fun addon(internalName: String): StremioAddon?

    /** The add-on's Stremio manifest; an engine that loads on demand answers it without loading the extension. */
    suspend fun manifest(internalName: String): Map<String, Any?>? = addon(internalName)?.manifest()

    /** Runs [block] with the add-on, which stays loaded until it returns. Null when there is no such add-on. */
    suspend fun <T> withAddon(internalName: String, block: suspend (StremioAddon) -> T): T? =
        addon(internalName)?.let { block(it) }

    /**
     * Streams of a regular title (`tt…` for a movie, `tt…:<season>:<episode>` for an episode) from [internalName]:
     * the extension is searched for the title. `{"streams": []}` when it has none (or is not used for other titles);
     * null when there is no such add-on.
     */
    suspend fun otherTitleStreams(internalName: String, type: String, id: String): AddonResponse? =
        AddonResponse.ok(mapOf("streams" to emptyList<Any>()))

    /** The settings of an installed extension; null when it is not installed. */
    suspend fun extensionSettings(internalName: String): ExtensionSettingsView? = null

    /** Sets [useForOtherTitles] (null: back to the default). Null when it is not installed. */
    suspend fun updateExtensionSettings(internalName: String, useForOtherTitles: Boolean?): ExtensionSettingsView? = null
}
