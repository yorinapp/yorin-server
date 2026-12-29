package org.koitharu.kotatsu.parsers

// Yorin's fresh declaration of the Kotatsu parser API surface, written from the published API description (names
// and signatures only, no code taken from kotatsu-parsers, which is GPL-3.0). A user-added parsers JAR that brings
// its own copy of this package wins over it (app.yorin.sourcehosts.ExtensionClassLoader); a JAR that brings only
// parser classes links against these. Signatures are marked `confirm` in contracts/source-shims/README.md.

import okhttp3.CookieJar
import okhttp3.OkHttpClient
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.model.MangaSource
import java.util.Locale

/** What a parser gets from the app: the HTTP client, cookies, settings, JS and Base64. */
abstract class MangaLoaderContext {
    abstract val httpClient: OkHttpClient
    abstract val cookieJar: CookieJar

    /** Runs [script] in a WebView-like JS context; null when the app has none. */
    abstract suspend fun evaluateJs(script: String): String?

    abstract fun getConfig(source: MangaSource): MangaSourceConfig
    abstract fun getDefaultUserAgent(): String
    abstract fun encodeBase64(data: ByteArray): String
    abstract fun decodeBase64(data: String): ByteArray
    abstract fun getPreferredLocales(): List<Locale>
}
