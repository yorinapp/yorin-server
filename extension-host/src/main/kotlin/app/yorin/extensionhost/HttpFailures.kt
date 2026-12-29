package app.yorin.extensionhost

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.ArrayDeque

/**
 * The last HTTP answers that failed (status 400 and up), kept so an `error` answer of [ExtensionHost.call] can say what
 * the site answered: the apps' resilience gates (Cloudflare step, rate limits, a site that moved) need the status,
 * a few headers and the start of the body, not only "HTTP 403".
 *
 * [HostHttpInterceptor] records every failed answer of every extension client here. A call looks up the newest
 * failure recorded since it started ([since]), preferring one with the status its exception names. Calls running at
 * the same time can see each other's failures; the snippet is a hint for the app, never a decision of the host.
 */
object HttpFailures {

    class Failure(
        val atNanos: Long,
        val url: String,
        val status: Int,
        val headers: List<Pair<String, String>>,
        val snippet: String,
    )

    /** The headers an app needs to tell a challenge, a rate limit or a move apart. */
    val KEY_HEADERS = setOf(
        "server", "content-type", "location", "retry-after", "cf-ray", "cf-mitigated", "cf-chl-bypass",
        "x-ratelimit-remaining", "x-ratelimit-reset", "www-authenticate", "set-cookie",
    )

    const val SNIPPET_BYTES = 2048
    private const val KEEP = 32

    private val recent = ArrayDeque<Failure>()

    fun record(url: String, status: Int, headers: List<Pair<String, String>>, body: ByteArray) {
        if (status < 400) return
        val kept = headers.filter { (name, _) -> name.lowercase() in KEY_HEADERS }
            // A cookie's value is the site's secret for this client: only its name goes into an answer.
            .map { (name, value) -> if (name.equals("set-cookie", true)) name to value.substringBefore('=') + "=…" else name to value }
        val failure = Failure(System.nanoTime(), url, status, kept, snippet(body))
        synchronized(recent) {
            recent.addLast(failure)
            while (recent.size > KEEP) recent.removeFirst()
        }
    }

    /** The newest failure since [startNanos], with [status] when one has it. */
    fun since(startNanos: Long, status: Int? = null): Failure? = synchronized(recent) {
        val fresh = recent.filter { it.atNanos - startNanos >= 0 }
        (status?.let { s -> fresh.lastOrNull { it.status == s } }) ?: fresh.lastOrNull()
    }

    /** At most [SNIPPET_BYTES] of [body] as text, cut on a character, whitespace runs folded. */
    fun snippet(body: ByteArray): String {
        val head = if (body.size > SNIPPET_BYTES) body.copyOf(SNIPPET_BYTES) else body
        var text = String(head, Charsets.UTF_8)
        if (body.size > SNIPPET_BYTES) text = text.trimEnd('\uFFFD')
        return text.replace(Regex("\\s+"), " ").trim()
    }

    /** The `http` part of an error answer. */
    fun json(failure: Failure): JsonObject = buildJsonObject {
        put("status", failure.status)
        put("url", failure.url)
        putJsonObject("headers") {
            for ((name, value) in failure.headers) put(name.lowercase(), value)
        }
        put("snippet", failure.snippet)
        put("cloudflare", isCloudflare(failure))
    }

    /** A Cloudflare challenge: 403/503 from a Cloudflare server, or its `cf-mitigated: challenge`. */
    fun isCloudflare(failure: Failure): Boolean {
        val server = failure.headers.firstOrNull { it.first.equals("server", true) }?.second.orEmpty().lowercase()
        val mitigated = failure.headers.any { it.first.equals("cf-mitigated", true) && it.second.equals("challenge", true) }
        return mitigated || (failure.status in setOf(403, 503) && server.startsWith("cloudflare"))
    }

    /** The status an exception's message names ("HTTP 403", "HTTP error 503"), if any. */
    fun statusIn(e: Throwable): Int? {
        var t: Throwable? = e
        while (t != null) {
            Regex("""HTTP(?: error)? (\d{3})""").find(t.message.orEmpty())?.let { return it.groupValues[1].toInt() }
            t = t.cause
        }
        return null
    }
}
