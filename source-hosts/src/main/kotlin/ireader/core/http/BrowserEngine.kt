// Adapted from https://github.com/IReaderorg/IReader (source-api 1.4.0, the API IReader extensions are built
// against). Copyright IReader contributors, Apache License 2.0; files that carry the Tachiyomi notice below are
// MPL-2.0. Changed for Yorin: no Android annotations, the platform parts are the host's.

package ireader.core.http

import okhttp3.Cookie
import okhttp3.Headers

interface  BrowserEngineInterface {
    suspend fun fetch(
        url: String,
        selector: String? = null,
        headers: Headers? = null,
        timeout: Long = 50000L,
        userAgent: String = DEFAULT_USER_AGENT
    ): Result
}




/**
 * IReader's hidden browser. The host has no browser here: it loads the page over HTTP with [client] (the app's
 * client, so its cookies and Cloudflare handling apply) and does not run the page's scripts or wait for [selector].
 */
open class BrowserEngine(private val client: okhttp3.OkHttpClient? = null) : BrowserEngineInterface {
    override suspend fun fetch(
        url: String,
        selector: String?,
        headers: Headers?,
        timeout: Long,
        userAgent: String,
    ): Result {
        val http = client ?: throw UnsupportedOperationException("IReader's browser is not available here")
        val request = okhttp3.Request.Builder().url(url).apply {
            headers?.let(::headers)
            header("User-Agent", userAgent)
        }.build()
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            http.newCall(request).execute().use { response ->
                Result(response.body.string(), okhttp3.Cookie.parseAll(request.url, response.headers))
            }
        }
    }
}

/**
 * This object is representing the result of an request
 * @param responseBody - the response responseBody
 * @param responseStatus - the http responses status code and message
 * @param contentType - the http responses content type
 * @param responseHeader - the http responses headers
 * @param cookies - the http response's cookies
 */
@Suppress("LongParameterList")
class Result(
    val responseBody: String,
    val cookies: List<Cookie> = emptyList(),
)
