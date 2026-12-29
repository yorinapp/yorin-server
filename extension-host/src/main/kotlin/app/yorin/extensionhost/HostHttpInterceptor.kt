@file:OptIn(okhttp3.internal.OkHttpInternalApi::class)

package app.yorin.extensionhost

import okhttp3.Connection
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.internal.connection.RealCall
import okio.Buffer
import java.io.IOException
import java.net.ProtocolException

/**
 * Sends an extension client's requests through [HostHttp] instead of OkHttp's own connections.
 *
 * It is the first application interceptor of the host's client (`NetworkHelper.client`), so every client an extension
 * derives with `newBuilder()` keeps it in front. When called, it runs the interceptors the client has after it (the
 * extension's own, rate limits, user agent) and the network interceptors itself, and ends the chain with [HostHttp]
 * instead of OkHttp's connection: cookies from the client's cookie jar, redirects followed here. OkHttp's cache is not
 * used. A client an extension builds from scratch (`OkHttpClient()`) does not have it and uses OkHttp directly.
 */
class HostHttpInterceptor(private val http: HostHttp) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val client = (chain.call() as? RealCall)?.client ?: return chain.proceed(chain.request())
        val position = client.interceptors.indexOfFirst { it === this }
        if (position < 0) return chain.proceed(chain.request())
        val rest = client.interceptors.drop(position + 1) + client.networkInterceptors
        return HostChain(chain, client, rest, 0, chain.request(), chain.callTimeoutMillis(client)).proceed(chain.request())
    }

    private fun Interceptor.Chain.callTimeoutMillis(client: OkHttpClient): Long {
        val call = client.callTimeoutMillis.toLong()
        return if (call > 0) call else (connectTimeoutMillis() + readTimeoutMillis()).toLong().coerceAtLeast(1)
    }

    /** The rest of the chain, run here; everything but the request and proceeding is the outer chain's. */
    private inner class HostChain(
        private val outer: Interceptor.Chain,
        private val client: OkHttpClient,
        private val interceptors: List<Interceptor>,
        private val index: Int,
        private val request: Request,
        private val timeoutMillis: Long,
    ) : Interceptor.Chain by outer {
        override fun request(): Request = request
        override fun connection(): Connection? = null

        override fun proceed(request: Request): Response {
            if (outer.call().isCanceled()) throw IOException("Canceled")
            if (index < interceptors.size) {
                val next = HostChain(outer, client, interceptors, index + 1, request, timeoutMillis)
                return interceptors[index].intercept(next)
            }
            return send(client, request, timeoutMillis)
        }
    }

    /** The end of the chain: [request] through [http], following redirects as OkHttp would. */
    private fun send(client: OkHttpClient, original: Request, timeoutMillis: Long): Response {
        var request = original
        var redirects = 0
        while (true) {
            val response = exchange(client, request, timeoutMillis)
            val next = redirect(client, response, request) ?: return response
            if (++redirects > MAX_REDIRECTS) {
                response.close()
                throw ProtocolException("Too many follow-up requests: $redirects")
            }
            response.close()
            request = next
        }
    }

    private fun exchange(client: OkHttpClient, request: Request, timeoutMillis: Long): Response {
        val headers = ArrayList<Pair<String, String>>()
        for ((name, value) in request.headers) {
            // The transport negotiates and undoes compression itself.
            if (name.equals("Accept-Encoding", true)) continue
            headers += name to value
        }
        val body = request.body
        val bytes = body?.let { Buffer().also(it::writeTo).readByteArray() }
        if (body != null && request.header("Content-Type") == null) {
            body.contentType()?.let { headers += "Content-Type" to it.toString() }
        }
        if (request.header("Cookie") == null) {
            val cookies = client.cookieJar.loadForRequest(request.url)
            if (cookies.isNotEmpty()) headers += "Cookie" to cookies.joinToString("; ") { "${it.name}=${it.value}" }
        }
        val sentAt = System.currentTimeMillis()
        val answer = http.execute(HostRequest(request.method, request.url.toString(), headers, bytes, timeoutMillis))
        val receivedAt = System.currentTimeMillis()
        if (answer.code >= 400) HttpFailures.record(request.url.toString(), answer.code, answer.headers, answer.body)

        val responseHeaders = Headers.Builder().apply { answer.headers.forEach { (n, v) -> addUnsafeNonAscii(n, v) } }.build()
        val cookies = okhttp3.Cookie.parseAll(request.url, responseHeaders)
        if (cookies.isNotEmpty()) client.cookieJar.saveFromResponse(request.url, cookies)

        val contentType = responseHeaders["Content-Type"]?.toMediaTypeOrNull()
        fun builder() = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(answer.code)
            .message(answer.message.ifEmpty { "HTTP ${answer.code}" })
            .headers(responseHeaders)
            .sentRequestAtMillis(sentAt)
            .receivedResponseAtMillis(receivedAt)
        // A network response marks it as not from a cache (the rate limiters look at it).
        return builder()
            .body(answer.body.toResponseBody(contentType))
            .networkResponse(builder().build())
            .build()
    }

    /** The follow-up request for a redirect, or null; OkHttp's RetryAndFollowUpInterceptor rules. */
    private fun redirect(client: OkHttpClient, response: Response, request: Request): Request? {
        if (!client.followRedirects) return null
        val code = response.code
        if (code !in setOf(300, 301, 302, 303, 307, 308)) return null
        val location = response.header("Location") ?: return null
        val url: HttpUrl = request.url.resolve(location) ?: return null
        if (url.scheme != request.url.scheme && !client.followSslRedirects) return null
        val builder = request.newBuilder()
        val method = request.method
        if (method != "GET" && method != "HEAD") {
            val keepsMethod = code == 307 || code == 308 || method == "PROPFIND"
            if (keepsMethod) {
                builder.method(method, request.body)
            } else {
                builder.method("GET", null)
                builder.removeHeader("Transfer-Encoding")
                builder.removeHeader("Content-Length")
                builder.removeHeader("Content-Type")
            }
        }
        if (url.host != request.url.host || url.port != request.url.port || url.scheme != request.url.scheme) {
            builder.removeHeader("Authorization")
        }
        return builder.url(url).build()
    }

    private companion object {
        const val MAX_REDIRECTS = 20
    }
}
