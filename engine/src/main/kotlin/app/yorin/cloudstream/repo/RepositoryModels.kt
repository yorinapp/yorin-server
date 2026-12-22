package app.yorin.cloudstream.repo

/** `repo.json`: a name and the urls of the plugin lists. */
data class RepoManifest(
    val name: String,
    val description: String?,
    val iconUrl: String?,
    val manifestVersion: Int,
    val pluginLists: List<String>,
)

/**
 * One entry of a plugin list (`plugins.json`). [status]: 0 down, 1 ok, 2 slow, 3 beta only.
 * [fileHash] is `sha256-<hex>` (or plain hex) when the list has it.
 */
data class SitePlugin(
    val url: String,
    val status: Int,
    val version: Int,
    val apiVersion: Int,
    val name: String,
    val internalName: String,
    val authors: List<String>,
    val description: String?,
    val repositoryUrl: String?,
    val tvTypes: List<String>,
    val language: String?,
    val iconUrl: String?,
    val fileSize: Long?,
    val fileHash: String?,
)

/** A repository as stored: its manifest and the plugins of all its lists, as of [fetchedAt]. */
data class StoredRepo(
    val url: String,
    val name: String,
    val description: String?,
    val iconUrl: String?,
    val fetchedAt: Long,
    val plugins: List<SitePlugin>,
)

/** An installed extension: the file on disk and the list entry it was installed from. */
data class InstalledExtension(
    val internalName: String,
    val repoUrl: String,
    val file: String,
    val plugin: SitePlugin,
)

/** What the user set for an installed extension; null fields are the defaults. Kept across updates and reinstalls. */
data class ExtensionSettings(
    val useForOtherTitles: Boolean? = null,
)

data class CompanionState(
    val repos: List<StoredRepo> = emptyList(),
    val installed: List<InstalledExtension> = emptyList(),
    val extensionSettings: Map<String, ExtensionSettings> = emptyMap(),
)
