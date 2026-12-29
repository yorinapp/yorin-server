package app.yorin.sourcehosts.kotatsu

import app.yorin.sourcehosts.ExtensionClassLoader
import app.yorin.sourcehosts.HostedMangaSource
import app.yorin.sourcehosts.NotLoaded
import okhttp3.OkHttpClient
import java.io.File
import java.util.Locale

/** What the app gives Kotatsu parsers through the `MangaLoaderContext` shim. */
class KotatsuEnvironment(
    /** The app's client (cookies, Cloudflare, the network guard); each parser adds itself as an interceptor. */
    val httpClient: OkHttpClient,
    val userAgent: String,
    val locales: List<Locale> = listOf(Locale.ENGLISH),
    /** A parser setting the user changed (`domain`, …), or null for the parser's default. */
    val setting: (sourceName: String, key: String) -> Any? = { _, _ -> null },
    /** The hidden WebView's JS, or null when the app has none here. */
    val evaluateJs: suspend (script: String) -> String? = { null },
)

class KotatsuLoadResult(val sources: List<HostedMangaSource>, val notLoaded: List<NotLoaded>)

/** Implemented by the bridge, which is defined inside each JAR's class loader (see [KotatsuHost]). */
interface KotatsuBridgeFactory {
    /**
     * [loader] is where the parser classes are looked up; null means the bridge's own loader (the JVM host defines
     * the bridge inside the JAR's loader). Android passes the DexClassLoader of the user's file, whose parent is the
     * app, so the parsers link against the host's API declaration.
     */
    fun create(
        environment: KotatsuEnvironment,
        classNames: List<String>,
        classLoader: ClassLoader? = null,
    ): KotatsuLoadResult
}

/**
 * Loads the parsers of a user-added Kotatsu JAR. The bridge (`bridge.YorinKotatsuBridge`, Yorin's
 * `MangaLoaderContext` and the mapping to [HostedMangaSource]) is defined again inside the JAR's loader, so it
 * links against the JAR's own `org.koitharu.kotatsu.parsers` classes when the JAR brings them, and against the
 * host's fresh declarations when it brings only parsers.
 */
object KotatsuHost {
    const val FORMAT = "kotatsu"
    const val BRIDGE_PACKAGE = "app.yorin.sourcehosts.kotatsu.bridge."
    private const val API_PACKAGE = "org.koitharu.kotatsu.parsers."

    fun loadJar(
        jar: File,
        environment: KotatsuEnvironment,
        parent: ClassLoader = KotatsuHost::class.java.classLoader,
    ): KotatsuLoadResult {
        val loader = ExtensionClassLoader(jar, parent, listOf(BRIDGE_PACKAGE))
        val bridge = loader.loadClass("${BRIDGE_PACKAGE}YorinKotatsuBridge")
            .getDeclaredConstructor()
            .newInstance() as KotatsuBridgeFactory
        // The API classes a parsers JAR brings are not parsers; skipping them saves loading the whole library.
        val candidates = loader.classNames.filterNot { it.startsWith(API_PACKAGE) && !it.contains(".site.") }
        return bridge.create(environment, candidates)
    }

    /** Whether a JAR brings its own Kotatsu API (a whole parsers library) rather than only parsers. */
    fun bringsOwnApi(jar: File): Boolean = ExtensionClassLoader(jar, KotatsuHost::class.java.classLoader).use {
        it.contains("${API_PACKAGE}MangaLoaderContext")
    }
}
