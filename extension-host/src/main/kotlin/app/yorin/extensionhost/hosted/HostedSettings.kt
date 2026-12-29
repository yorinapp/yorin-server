package app.yorin.extensionhost.hosted

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/** A hosted source with a settings screen: the host's `preferences` call answers it ([HostedSettingsStore.preferences]). */
interface HostedSettingsSource {
    fun preferences(set: JsonObject?): JsonElement
}

/**
 * The settings of a Kotatsu parser the app can offer (the `ConfigKey`s of the parser API: `domain`, `user_agent`,
 * `show_suspicious`), kept per source in [file] under `<source id>.<key>` and read back by the parser's
 * `MangaSourceConfig` ([value]). The same rules and screen as the Android hosts (yorinapp/yorin, `HostedSettingsStore`
 * in the Flutter plugin): the host's preference JSON, so the apps' shared settings rows draw it. A change is stored only
 * when valid, then [onChanged] loads the parsers again so a parser that read its domain at start-up sees the new one.
 */
class HostedSettingsStore(private val file: File, private val onChanged: () -> Unit) {

    private val values: MutableMap<String, JsonPrimitive> = read()

    private fun read(): MutableMap<String, JsonPrimitive> = try {
        if (!file.isFile) LinkedHashMap() else {
            (Json.parseToJsonElement(file.readText()) as JsonObject)
                .mapValues { it.value as JsonPrimitive }.toMutableMap()
        }
    } catch (_: Exception) {
        LinkedHashMap()
    }

    private fun write() {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(JsonObject(values).toString())
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    @Synchronized
    fun value(sourceId: Long, key: String): Any? = when (key) {
        DOMAIN, USER_AGENT -> values["$sourceId.$key"]?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        SUSPICIOUS -> values["$sourceId.$key"]?.takeIf { !it.isString }?.booleanOrNull
        else -> null
    }

    fun preferences(sourceId: Long, defaultDomain: String?, set: JsonObject?): JsonElement {
        val rejected = ArrayList<String>()
        var changed = false
        synchronized(this) {
            for ((key, raw) in set.orEmpty()) {
                val primitive = raw as? JsonPrimitive
                when (key) {
                    DOMAIN, USER_AGENT -> {
                        val text = primitive?.takeIf { it.isString }?.content?.trim()
                        // A domain is a host name, not an address.
                        if (text == null || (key == DOMAIN && (text.contains("://") || text.contains('/') || text.contains(' ')))) {
                            rejected += key
                        } else {
                            if (text.isEmpty()) values.remove("$sourceId.$key") else values["$sourceId.$key"] = JsonPrimitive(text)
                            changed = true
                        }
                    }
                    SUSPICIOUS -> {
                        val on = primitive?.takeIf { !it.isString }?.booleanOrNull
                        if (on == null) rejected += key else {
                            values["$sourceId.$key"] = JsonPrimitive(on)
                            changed = true
                        }
                    }
                    else -> rejected += key
                }
            }
            if (changed) write()
        }
        if (changed) onChanged()
        val domain = value(sourceId, DOMAIN) as? String
        val agent = value(sourceId, USER_AGENT) as? String
        val suspicious = value(sourceId, SUSPICIOUS) as? Boolean ?: false
        return buildJsonObject {
            put("preferences", buildJsonArray {
                add(text(DOMAIN, "Domain", domain ?: defaultDomain, "The site's host name, without https://. Empty uses the parser's own.", domain ?: defaultDomain))
                add(text(USER_AGENT, "User agent", agent, "Sent with the parser's requests. Empty uses the app's.", agent))
                add(buildJsonObject {
                    put("type", "switch")
                    put("key", SUSPICIOUS)
                    put("title", "Show suspicious content")
                    put("summary", "Lets the parser list content it marks as suspicious.")
                    put("enabled", true)
                    put("visible", true)
                    put("value", suspicious)
                })
            })
            put("rejected", JsonArray(rejected.map(::JsonPrimitive)))
        }
    }

    private fun text(key: String, title: String, summary: String?, message: String, value: String?) = buildJsonObject {
        put("type", "editText")
        put("key", key)
        put("title", title)
        put("summary", summary?.takeIf { it.isNotEmpty() } ?: message)
        put("enabled", true)
        put("visible", true)
        put("value", value.orEmpty())
        put("dialogTitle", title)
        put("dialogMessage", message)
    }

    companion object {
        const val DOMAIN = "domain"
        const val USER_AGENT = "user_agent"
        const val SUSPICIOUS = "show_suspicious"
    }
}

/** IReader's per-source preference store, kept in a JSON file. */
class FilePreferenceStore(private val file: File) : ireader.core.prefs.PreferenceStore {
    private val values: MutableMap<String, JsonPrimitive> = try {
        if (!file.isFile) LinkedHashMap() else (Json.parseToJsonElement(file.readText()) as JsonObject)
            .mapValues { it.value as JsonPrimitive }.toMutableMap()
    } catch (_: Exception) {
        LinkedHashMap()
    }

    @Synchronized
    override fun getString(key: String, defaultValue: String): String =
        values[key]?.takeIf { it.isString }?.content ?: defaultValue

    @Synchronized
    override fun getInt(key: String, defaultValue: Int): Int = values[key]?.content?.toIntOrNull() ?: defaultValue

    @Synchronized
    override fun getBoolean(key: String, defaultValue: Boolean): Boolean = values[key]?.booleanOrNull ?: defaultValue

    @Synchronized
    override fun putString(key: String, value: String) {
        values[key] = JsonPrimitive(value)
        file.parentFile?.mkdirs()
        file.writeText(JsonObject(values).toString())
    }
}
