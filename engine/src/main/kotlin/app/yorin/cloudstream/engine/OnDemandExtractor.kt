package app.yorin.cloudstream.engine

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink

/**
 * Stands in, in CloudStream's `extractorApis`, for an extractor of an installed extension that is not loaded right
 * now. `loadExtractor(url)` matches it by [mainUrl] like the real one; when it does, the owning extension is loaded
 * (held while the call runs) and the call goes to its real extractor. Plain engine object: it holds no class of the
 * extension, so it stays registered while the extension is unloaded. Registered before the extractors of loaded
 * extensions, so a loaded one with the same [mainUrl] (the owner's own included) is matched first.
 */
internal class OnDemandExtractor(
    val owner: String,
    override val name: String,
    override val mainUrl: String,
    override val requiresReferer: Boolean,
    private val load: suspend (owner: String, block: suspend (pluginFile: String) -> Unit) -> Unit,
) : ExtractorApi() {

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        load(owner) { pluginFile ->
            val real = realExtractor(pluginFile) ?: return@load
            real.getUrl(url, referer, subtitleCallback, callback)
        }
    }

    private fun realExtractor(pluginFile: String): ExtractorApi? {
        val list = com.lagradost.cloudstream3.utils.extractorApis
        return list.withLock {
            list.lastOrNull { it.sourcePlugin == pluginFile && it.name == name && it.mainUrl == mainUrl }
                ?: list.lastOrNull { it.sourcePlugin == pluginFile && it.mainUrl == mainUrl }
        }
    }
}
