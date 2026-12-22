package app.yorin.cloudstream.admin

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper

data class AdminReply(val status: Int, val body: String)

/**
 * The admin half of Bridge interface v1. Paths are relative to `/<token>/`.
 * `GET status`, `GET|POST|DELETE repos`, `POST extensions/install|update`, `DELETE extensions/<internalName>`,
 * `GET|POST extensions/<internalName>/settings` (`{"useForOtherTitles": true|false|null}`, null for the default),
 * `GET addons`.
 */
class AdminApi(
    private val service: ExtensionService,
    private val versionName: String,
    private val baseUrl: () -> String,
    private val mapper: ObjectMapper = jacksonObjectMapper(),
) {
    /** Null when [path] isn't an admin path. */
    suspend fun handle(method: String, path: String, query: Map<String, String>, body: String?): AdminReply? {
        val segments = path.trim('/').split('/')
        return try {
            when (segments.firstOrNull()) {
                "status" -> if (segments.size == 1) only(method, "GET") { ok(mapOf("apiVersion" to API_VERSION, "versionName" to versionName)) } else null
                "addons" -> if (segments.size == 1) only(method, "GET") { ok(addons()) } else null
                "repos" -> if (segments.size == 1) repos(method, query, body) else null
                "extensions" -> extensions(method, segments, body)
                else -> null
            }
        } catch (e: ApiException) {
            error(e.status, e.message ?: "error")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            error(500, e.message ?: e.javaClass.simpleName)
        }
    }

    private suspend fun repos(method: String, query: Map<String, String>, body: String?): AdminReply = when (method) {
        "GET" -> ok(service.repos(refresh = query["refresh"] == "1" || query["refresh"] == "true"))
        "POST" -> ok(service.addRepo(requiredString(body, "url")))
        "DELETE" -> {
            val url = query["url"]?.takeIf { it.isNotBlank() } ?: throw ApiException(400, "missing url")
            if (service.removeRepo(url)) ok(mapOf("removed" to true)) else error(404, "unknown repository")
        }
        else -> error(405, "method not allowed")
    }

    private suspend fun extensions(method: String, segments: List<String>, body: String?): AdminReply? {
        return when {
            segments.size == 2 && (segments[1] == "install" || segments[1] == "update") ->
                only(method, "POST") {
                    val node = readBody(body)
                    val repoUrl = node.text("repoUrl") ?: throw ApiException(400, "missing repoUrl")
                    val name = node.text("internalName") ?: throw ApiException(400, "missing internalName")
                    ok(if (segments[1] == "install") service.install(repoUrl, name) else service.update(repoUrl, name))
                }
            segments.size == 3 && segments[2] == "settings" -> settings(method, segments[1], body)
            segments.size == 2 -> only(method, "DELETE") {
                if (service.uninstall(segments[1])) ok(mapOf("removed" to true)) else error(404, "not installed")
            }
            else -> null
        }
    }

    private suspend fun settings(method: String, internalName: String, body: String?): AdminReply {
        val view = when (method) {
            "GET" -> service.extensionSettings(internalName)
            "POST" -> {
                val node = readBody(body)
                val field = node.get("useForOtherTitles") ?: throw ApiException(400, "missing useForOtherTitles")
                val value = when {
                    field.isNull -> null
                    field.isBoolean -> field.booleanValue()
                    else -> throw ApiException(400, "useForOtherTitles must be true, false or null")
                }
                service.updateExtensionSettings(internalName, value)
            }
            else -> return error(405, "method not allowed")
        }
        return view?.let { ok(it) } ?: error(404, "not installed")
    }

    private suspend fun addons(): List<Map<String, Any>> {
        val base = baseUrl().trimEnd('/')
        return service.addons().map {
            buildMap {
                put("internalName", it.internalName)
                put("name", it.name)
                put("manifestUrl", "$base/x/${it.internalName}/manifest.json")
                it.useForOtherTitles?.let { use -> put("useForOtherTitles", use) }
            }
        }
    }

    private suspend fun only(method: String, expected: String, block: suspend () -> AdminReply): AdminReply =
        if (method == expected) block() else error(405, "method not allowed")

    private fun requiredString(body: String?, field: String): String =
        readBody(body).text(field) ?: throw ApiException(400, "missing $field")

    private fun readBody(body: String?): JsonNode = try {
        mapper.readTree(body ?: "")?.takeIf { it.isObject } ?: throw ApiException(400, "expected a JSON object")
    } catch (e: ApiException) {
        throw e
    } catch (_: Exception) {
        throw ApiException(400, "invalid JSON")
    }

    private fun JsonNode.text(field: String): String? = get(field)?.takeIf { it.isTextual }?.asText()?.takeIf { it.isNotBlank() }

    private fun ok(value: Any?) = AdminReply(200, mapper.writeValueAsString(value))

    private fun error(status: Int, message: String) = AdminReply(status, mapper.writeValueAsString(mapOf("error" to message)))

    companion object {
        const val API_VERSION = 1
    }
}
