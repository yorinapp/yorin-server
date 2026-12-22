package app.yorin.cloudstream.engine

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import java.io.File

/** A provider (MainAPI) an extension registers, as recorded in the index. */
data class IndexedApi(
    val name: String,
    val mainUrl: String,
    val lang: String,
    val tvTypes: List<String>,
    val hasMainPage: Boolean,
    val className: String,
    /** It has its own search (indexed by engines before this field: null, read as yes). */
    val hasSearch: Boolean? = null,
)

/** An extractor an extension registers: [mainUrl] is what `loadExtractor(url)` matches a link against. */
data class IndexedExtractor(
    val name: String,
    val mainUrl: String,
    val requiresReferer: Boolean,
    val className: String,
)

/**
 * What the engine needs to know about an installed extension without loading it, read once when it was first loaded:
 * the add-on's Stremio [manifest] (null when it has no sources), its providers and the extractors it registers (so a
 * link of another extension that needs one of them can load it). [file] and [version] say which install it was read
 * from; a reinstall or update makes it stale. [error] is a lasting load failure (no sources, a class that is missing),
 * not retried until the extension is installed again.
 */
data class IndexEntry(
    val internalName: String,
    val file: String,
    val version: Int,
    val name: String,
    val language: String? = null,
    val tvTypes: List<String> = emptyList(),
    val iconUrl: String? = null,
    val hasSettings: Boolean = false,
    val apis: List<IndexedApi> = emptyList(),
    val extractors: List<IndexedExtractor> = emptyList(),
    val manifest: Map<String, Any?>? = null,
    val error: String? = null,
    val indexedAt: Long = 0,
)

data class ExtensionIndexFile(val version: Int = FORMAT_VERSION, val entries: List<IndexEntry> = emptyList()) {
    companion object {
        /** Bumped when what an entry holds changes, so every extension is read again. */
        const val FORMAT_VERSION = 1
    }
}

/** The index as one JSON file next to the extensions, written atomically. A damaged or older file reads as empty. */
class ExtensionIndexStore(private val file: File) {
    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    @Synchronized
    fun load(): Map<String, IndexEntry> {
        if (!file.isFile) return emptyMap()
        return try {
            val stored = mapper.readValue<ExtensionIndexFile>(file)
            if (stored.version != ExtensionIndexFile.FORMAT_VERSION) emptyMap() else stored.entries.associateBy { it.internalName }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    @Synchronized
    fun save(entries: Collection<IndexEntry>) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(mapper.writeValueAsBytes(ExtensionIndexFile(entries = entries.sortedBy { it.internalName })))
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }
}
