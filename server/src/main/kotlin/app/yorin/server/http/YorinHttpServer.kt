package app.yorin.server.http

import app.yorin.cloudstream.server.HttpReply
import app.yorin.cloudstream.server.Router
import app.yorin.extensionhost.ExtensionHost
import app.yorin.server.aniyomi.AniyomiAddons
import fi.iki.elonen.NanoHTTPD
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.runBlocking
import java.net.URI
import java.security.MessageDigest

/**
 * The one port of Yorin Server. `GET /yorin.json` answers without a token; everything else is under `/<token>/`:
 * the CloudStream engine's Bridge v1 API and Stremio add-ons (through the engine's [Router]) and Suwayomi at
 * `/<token>/suwayomi/` (HTTP and WebSocket), and the Mihon extension host at `POST /<token>/mihon/call`
 * (`{"method": ..., "args": {...}}`, answered with the host's `{"result": ...}` or `{"error": ...}`), the host's
 * Aniyomi extensions as Stremio add-ons at `/<token>/aniyomi/<pkg>/...` ([AniyomiAddons]; `GET /<token>/addons` lists
 * them after the CloudStream ones), and the pairing payload at `GET /<token>/pair.json`. A wrong token is a plain
 * 404, the same as an unknown path.
 *
 * URLs handed out while answering a request ([publicBaseUrl], e.g. a Stremio add-on's `manifestUrl`) use the Host the
 * request came in on, so a server bound to a LAN address or `0.0.0.0` gives LAN clients URLs they can reach.
 */
class YorinHttpServer(
    private val host: String,
    port: Int,
    private val token: String,
    private val info: () -> Map<String, Any?>,
    private val router: Router?,
    private val suwayomi: () -> URI?,
    private val mihon: ExtensionHost? = null,
    /** The Aniyomi extensions of [mihon]'s host as Stremio add-ons. */
    private val aniyomi: AniyomiAddons? = null,
    /** `GET /<token>/pair.json`: the pairing payload ([app.yorin.server.net.Pairing]). */
    private val pair: (() -> Map<String, Any?>)? = null,
    /** Made on first use: Suwayomi's only, and it needs java.net.http, which the iPhone runtime leaves out. */
    private val proxyFactory: () -> ReverseProxy = { ReverseProxy() },
    private val webSockets: WebSocketRelay = WebSocketRelay(),
    private val json: (Any?) -> String,
) : NanoHTTPD(host, port) {
    private val proxy by lazy { proxyFactory() }

    init {
        // The accept thread starts each connection's thread; an OutOfMemoryError there would end the accept loop and
        // leave the port bound and dead. The connection is dropped instead and the loop goes on.
        val threads = DefaultAsyncRunner()
        setAsyncRunner(object : AsyncRunner {
            override fun closeAll() = threads.closeAll()

            override fun closed(clientHandler: ClientHandler) = threads.closed(clientHandler)

            override fun exec(clientHandler: ClientHandler) {
                try {
                    threads.exec(clientHandler)
                } catch (t: Throwable) {
                    runCatching { clientHandler.close() }
                    System.gc()
                }
            }
        })
    }


    /** `http://<host>[:port]` of the request being answered on this thread (or coroutine), else null. */
    private val requestOrigin = ThreadLocal<String?>()

    /**
     * `http://<host>:<port>/<token>` as the current request's client reached it; outside a request, the bind address
     * (`127.0.0.1` for a wildcard bind).
     */
    fun publicBaseUrl(): String = "${requestOrigin.get() ?: bindOrigin()}/$token"

    private fun bindOrigin(): String {
        val h = when (host) {
            "", "0.0.0.0", "::", "[::]", "0:0:0:0:0:0:0:0" -> "127.0.0.1"
            else -> if (':' in host && !host.startsWith("[")) "[$host]" else host
        }
        return "http://$h:$listeningPort"
    }

    override fun useGzipWhenAccepted(r: Response): Boolean = false

    /**
     * A request that runs out of memory (or stack) is answered with 503 and the heap it held is let go; the accept
     * loop and the other requests go on.
     */
    override fun serve(session: IHTTPSession): Response = try {
        serveRequest(session)
    } catch (t: Throwable) {
        if (t is VirtualMachineError && t !is OutOfMemoryError && t !is StackOverflowError) throw t
        System.gc()
        reply(HttpReply(503, """{"error":"${if (t is OutOfMemoryError) "the engine is out of memory" else "the request failed"}"}"""))
    }

    private fun serveRequest(session: IHTTPSession): Response {
        val method = session.method?.name ?: return reply(HttpReply(405, """{"error":"method not allowed"}"""))
        if (method == "OPTIONS") return reply(HttpReply(204, ""))
        val uri = session.uri
        if (uri == "/yorin.json") {
            return if (method == "GET") reply(HttpReply(200, json(info()))) else reply(HttpReply(405, """{"error":"method not allowed"}"""))
        }

        val trimmed = uri.trimStart('/')
        if (!tokenMatches(trimmed.substringBefore('/'))) return reply(NOT_FOUND)
        val rest = trimmed.substringAfter('/', "")

        if (rest == "suwayomi" || rest.startsWith("suwayomi/")) return proxied(session, method, rest.removePrefix("suwayomi"))

        if (rest == "mihon/call") return mihonCall(session, method)

        if (aniyomi != null && rest.startsWith("aniyomi/")) {
            if (method != "GET") {
                // Read the body anyway: left unread, it would be taken for the next request on this connection.
                runCatching { readBody(session, MAX_BODY_BYTES) }
                return reply(HttpReply(405, """{"error":"method not allowed"}"""))
            }
            @Suppress("DEPRECATION")
            val r = aniyomi.handle(rest.removePrefix("aniyomi/"), session.parms.orEmpty())
            return reply(HttpReply(r.status, r.body.toString()))
        }

        if (rest == "pair.json" && pair != null) {
            return if (method == "GET") reply(HttpReply(200, json(pair.invoke()))) else reply(HttpReply(405, """{"error":"method not allowed"}"""))
        }

        if (aniyomi != null && rest == "addons" && method == "GET") return addons(session, aniyomi)

        val router = router ?: return reply(NOT_FOUND)
        val body = try {
            readBody(session, MAX_BODY_BYTES)?.toString(Charsets.UTF_8)
        } catch (_: Exception) {
            return reply(HttpReply(400, """{"error":"bad request"}"""))
        }
        @Suppress("DEPRECATION")
        val query = session.parms.orEmpty()
        val origin = originOf(session.headers["host"]) ?: bindOrigin()
        val r = try {
            runBlocking(requestOrigin.asContextElement(origin)) { router.route(method, uri, query, body) }
        } catch (_: Throwable) {
            HttpReply(500, """{"error":"internal error"}""")
        }
        return reply(r)
    }

    /** `GET addons`: the CloudStream engine's add-ons (when it runs), then the Aniyomi extensions'. */
    private fun addons(session: IHTTPSession, aniyomi: AniyomiAddons): Response {
        val origin = originOf(session.headers["host"]) ?: bindOrigin()
        val cloudStream = router?.let { r ->
            val reply = try {
                runBlocking(requestOrigin.asContextElement(origin)) { r.route("GET", session.uri, emptyMap(), null) }
            } catch (_: Throwable) {
                return reply(HttpReply(500, """{"error":"internal error"}"""))
            }
            if (reply.status != 200) return reply(reply)
            Json.parseToJsonElement(reply.body) as? JsonArray ?: JsonArray(emptyList())
        }.orEmpty()
        val all = try {
            cloudStream + aniyomi.addons("$origin/$token")
        } catch (_: Throwable) {
            return reply(HttpReply(500, """{"error":"internal error"}"""))
        }
        return reply(HttpReply(200, JsonArray(all).toString()))
    }

    private fun mihonCall(session: IHTTPSession, method: String): Response {
        val host = mihon ?: return reply(HttpReply(503, """{"error":"the Mihon extension host is not running"}"""))
        if (method != "POST") return reply(HttpReply(405, """{"error":"method not allowed"}"""))
        val request = try {
            val text = readBody(session, MAX_BODY_BYTES)?.toString(Charsets.UTF_8) ?: throw IllegalArgumentException("no body")
            Json.parseToJsonElement(text) as? JsonObject ?: throw IllegalArgumentException("not an object")
        } catch (_: Exception) {
            return reply(HttpReply(400, """{"error":"bad request"}"""))
        }
        val name = (request["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return reply(HttpReply(400, """{"error":"missing method"}"""))
        val args = request["args"] ?: JsonObject(emptyMap())
        if (args !is JsonObject) return reply(HttpReply(400, """{"error":"args must be an object"}"""))
        return reply(HttpReply(200, host.call(name, args.toString())))
    }

    private fun proxied(session: IHTTPSession, method: String, path: String): Response {
        val upstream = suwayomi() ?: return reply(HttpReply(503, """{"error":"Suwayomi is not running"}"""))
        if (session.headers["upgrade"]?.equals("websocket", ignoreCase = true) == true) {
            if (method != "GET") return reply(HttpReply(400, """{"error":"bad request"}"""))
            return webSockets.relay(upstream, path.ifEmpty { "/" }, session.queryParameterString, session.headers, session.inputStream)
        }
        val body = try {
            readBody(session, MAX_PROXY_BODY_BYTES)
        } catch (_: Exception) {
            return reply(HttpReply(400, """{"error":"bad request"}"""))
        }
        val r = proxy.forward(upstream, method, path.ifEmpty { "/" }, session.queryParameterString, session.headers, body)
        val response = if (r.length >= 0) {
            newFixedLengthResponse(HttpStatus(r.status), r.contentType, r.body, r.length)
        } else {
            newChunkedResponse(HttpStatus(r.status), r.contentType, r.body)
        }
        for ((name, values) in r.headers) {
            if (name.equals("content-type", true)) continue
            values.forEach { response.addHeader(name, it) }
        }
        return response
    }

    /** The raw body of a request with a Content-Length, whatever its content type. */
    private fun readBody(session: IHTTPSession, max: Int): ByteArray? {
        val length = session.headers["content-length"]?.toLongOrNull() ?: return null
        if (length < 0 || length > max) throw IllegalArgumentException("body too large")
        val bytes = ByteArray(length.toInt())
        var read = 0
        while (read < bytes.size) {
            val n = session.inputStream.read(bytes, read, bytes.size - read)
            if (n < 0) break
            read += n
        }
        return if (read == bytes.size) bytes else bytes.copyOf(read)
    }

    private fun reply(r: HttpReply): Response =
        newFixedLengthResponse(HttpStatus(r.status), r.contentType, r.body).apply {
            // Stremio web clients need CORS; the token in the path is the access control.
            addHeader("Access-Control-Allow-Origin", "*")
            addHeader("Access-Control-Allow-Headers", "*")
            addHeader("Cache-Control", "no-store")
        }

    private fun tokenMatches(candidate: String): Boolean =
        MessageDigest.isEqual(candidate.toByteArray(), token.toByteArray())

    /** NanoHTTPD's own enum lacks some statuses (502, 503), so they are carried as plain codes. */
    private class HttpStatus(private val code: Int) : Response.IStatus {
        override fun getRequestStatus() = code
        override fun getDescription() = "$code ${REASONS[code] ?: "Status"}"
    }

    companion object {
        /** A Host header: a name, IPv4 or bracketed IPv6 address, and an optional port. Anything else is ignored. */
        private val HOST = Regex("""(?:\[[0-9A-Fa-f:.]+]|[A-Za-z0-9](?:[A-Za-z0-9.-]{0,252}))(?::\d{1,5})?""")

        /** `http://<Host header>` when the header is a plain host[:port], else null. */
        fun originOf(hostHeader: String?): String? =
            hostHeader?.trim()?.takeIf { HOST.matches(it) }?.let { "http://$it" }

        private val NOT_FOUND = HttpReply(404, """{"error":"not found"}""")
        private val REASONS = mapOf(
            200 to "OK", 201 to "Created", 204 to "No Content", 301 to "Moved Permanently", 302 to "Found",
            304 to "Not Modified", 400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found",
            405 to "Method Not Allowed", 500 to "Internal Server Error", 501 to "Not Implemented", 502 to "Bad Gateway",
            503 to "Service Unavailable",
        )
        private const val MAX_BODY_BYTES = 1024 * 1024
        private const val MAX_PROXY_BODY_BYTES = 64 * 1024 * 1024
    }
}
