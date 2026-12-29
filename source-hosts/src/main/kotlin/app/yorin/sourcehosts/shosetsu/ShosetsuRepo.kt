package app.yorin.sourcehosts.shosetsu

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A Shosetsu repository: `index.json` with `scripts` and `libraries` (format-links.json rule 4). Scripts live at
 * `src/<lang>/<fileName>.lua` and libraries at `lib/<name>.lua` next to the index (layout `confirm`).
 */
@Serializable
data class ShosetsuRepoEntry(
    val id: Int,
    val name: String,
    val fileName: String,
    val lang: String,
    val version: String,
    val libVersion: String?,
    val imageUrl: String?,
    val md5: String?,
    val scriptUrl: String,
)

@Serializable
data class ShosetsuLibrary(val name: String, val version: String, val url: String)

@Serializable
data class ShosetsuRepo(val url: String, val scripts: List<ShosetsuRepoEntry>, val libraries: List<ShosetsuLibrary>)

object ShosetsuRepoParser {
    private val json = Json { ignoreUnknownKeys = true }

    fun parse(indexUrl: String, body: String): ShosetsuRepo {
        val root = json.parseToJsonElement(body).jsonObject
        val base = indexUrl.substringBeforeLast('/') + "/"
        val scripts = root["scripts"]?.jsonArray.orEmpty().mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            val id = o["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
            val fileName = o.text("fileName") ?: return@mapNotNull null
            val lang = o.text("lang") ?: "en"
            ShosetsuRepoEntry(
                id = id,
                name = o.text("name") ?: fileName,
                fileName = fileName,
                lang = lang,
                version = o.text("ver") ?: "0.0.0",
                libVersion = o.text("libVer"),
                imageUrl = o.text("imageURL"),
                md5 = o.text("md5")?.ifEmpty { null },
                scriptUrl = "${base}src/$lang/$fileName.lua",
            )
        }
        val libraries = root["libraries"]?.jsonArray.orEmpty().mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            val name = o.text("name") ?: return@mapNotNull null
            ShosetsuLibrary(name, o.text("ver") ?: "0.0.0", "${base}lib/$name.lua")
        }
        return ShosetsuRepo(indexUrl, scripts, libraries)
    }

    private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.contentOrNull
}
