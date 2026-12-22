package app.yorin.cloudstream.server

import app.yorin.cloudstream.admin.AdminApi
import app.yorin.cloudstream.admin.ExtensionService
import app.yorin.cloudstream.stremio.AddonResponse
import app.yorin.cloudstream.stremio.StremioAddon
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.security.MessageDigest

data class HttpReply(val status: Int, val body: String, val contentType: String = "application/json; charset=utf-8")

/**
 * Everything under `/<token>/`: the admin API and the Stremio add-on of each extension (`x/<internalName>/...`).
 * A wrong or missing token is a plain 404, the same as an unknown path.
 */
class Router(
    private val token: String,
    private val service: ExtensionService,
    private val admin: AdminApi,
    private val mapper: ObjectMapper = jacksonObjectMapper(),
) {
    suspend fun route(method: String, path: String, query: Map<String, String>, body: String?): HttpReply {
        val trimmed = path.trimStart('/')
        val first = trimmed.substringBefore('/')
        if (!tokenMatches(first)) return notFound()
        val rest = trimmed.substringAfter('/', "")

        if (rest.startsWith("x/")) return addon(method, rest.removePrefix("x/"), query)
        val reply = admin.handle(method, rest, query, body) ?: return notFound()
        return HttpReply(reply.status, reply.body)
    }

    private suspend fun addon(method: String, path: String, query: Map<String, String>): HttpReply {
        if (method != "GET") return HttpReply(405, """{"error":"method not allowed"}""")
        val internalName = path.substringBefore('/')
        val resource = path.substringAfter('/', "")
        if (resource == "manifest.json") {
            val manifest = service.manifest(internalName) ?: return notFound()
            return json(AddonResponse.ok(manifest))
        }
        val match = RESOURCE.matchEntire(resource) ?: return notFound()
        val (kind, type, id, extraPart) = match.destructured
        if (kind !in KINDS) return notFound()
        // A regular title's id (IMDb, as the apps' search gives): the extension is searched for it.
        if (kind == "stream" && id.startsWith("tt")) {
            return service.otherTitleStreams(internalName, type, id)?.let { json(it) } ?: notFound()
        }
        // The extension stays loaded while the call runs (an engine that loads on demand may unload it after).
        val response = service.withAddon(internalName) { addon ->
            when (kind) {
                "catalog" -> addon.catalog(type, id, parseExtra(extraPart, query))
                "meta" -> addon.meta(type, id)
                "stream" -> addon.streams(type, id)
                else -> addon.subtitles(type, id)
            }
        } ?: return notFound()
        return json(response)
    }

    private fun json(response: AddonResponse) = HttpReply(response.status, mapper.writeValueAsString(response.body))

    private fun notFound() = HttpReply(404, """{"error":"not found"}""")

    private fun tokenMatches(candidate: String): Boolean =
        MessageDigest.isEqual(candidate.toByteArray(), token.toByteArray())

    companion object {
        // catalog/<type>/<id>.json, catalog/<type>/<id>/<extra>.json, and the same for meta, stream, subtitles.
        private val KINDS = setOf("catalog", "meta", "stream", "subtitles")
        private val RESOURCE = Regex("(catalog|meta|stream|subtitles)/([^/]+)/([^/]+?)(?:/(.*))?\\.json")

        /** `search=a b&skip=20` from the path's extra segment, or from the query string. */
        fun parseExtra(extra: String, query: Map<String, String>): Map<String, String> {
            val result = LinkedHashMap<String, String>()
            result.putAll(query)
            if (extra.isNotEmpty()) {
                // The search text may hold an '&' (the server already percent-decoded the path), so cut at known keys.
                val search = Regex("(?:^|&)search=(.*?)(?=&(?:skip|genre|limit)=|$)").find(extra)
                search?.let { result["search"] = it.groupValues[1] }
                for (pair in extra.split('&')) {
                    val key = pair.substringBefore('=')
                    if (key == "search" || !pair.contains('=')) continue
                    result[key] = pair.substringAfter('=')
                }
            }
            return result
        }
    }
}
