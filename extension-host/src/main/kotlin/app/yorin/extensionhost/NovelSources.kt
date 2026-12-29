package app.yorin.extensionhost

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import kotlinx.coroutines.runBlocking
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/**
 * Tsundoku sources (docs/sources-everywhere.md, contracts/source-shims/README.md "Tsundoku"): Mihon extensions whose
 * sources add `isNovelSource` and `fetchPageText(page)`. Nothing in the extension API knows them, so both are read by
 * reflection from the source's class, as an extension compiled against the stock API leaves them.
 *
 * `isNovelSource` true with `fetchPageText` (`(Page)` or the suspend form `(Page, Continuation)`) is a novel source:
 * the host lists it with `"novel": true`, so the app files it under Novels, and reads its pages' text with `pageText`.
 * True without `fetchPageText` is not loaded, with [NO_READER] as the reason. Absent or false is a manga source as
 * before. The cases are `contracts/fixtures/sources/tsundoku/cases.json`.
 */
object NovelSources {

    const val NO_READER = "This novel source has no text reader (fetchPageText), so Yorin cannot open its chapters"

    enum class Route { Manga, Novels, NotLoaded }

    /** What the host does with [source]: its [route], and the [reason] when it is not loaded. */
    data class Classification(val route: Route, val reason: String? = null)

    fun classify(source: Source): Classification = when {
        !isNovelSource(source) -> Classification(Route.Manga)
        textReader(source) == null -> Classification(Route.NotLoaded, NO_READER)
        else -> Classification(Route.Novels)
    }

    /** The Kotlin getter `isNovelSource()` (or Java-style `getIsNovelSource()`); absent is false. */
    fun isNovelSource(source: Source): Boolean {
        val getter = source.javaClass.methods.firstOrNull {
            (it.name == "isNovelSource" || it.name == "getIsNovelSource") && it.parameterCount == 0
        } ?: return false
        return try {
            getter.invoke(source) == true
        } catch (_: Exception) {
            false
        }
    }

    private fun textReader(source: Source): Method? = source.javaClass.methods.firstOrNull { method ->
        method.name == "fetchPageText" && when (method.parameterCount) {
            1 -> method.parameterTypes[0] == Page::class.java
            2 -> method.parameterTypes[0] == Page::class.java && method.parameterTypes[1] == Continuation::class.java
            else -> false
        }
    }

    /** One page's text from [source]'s `fetchPageText`; blocks until it is there (call it off the main thread). */
    fun pageText(source: Source, page: Page): String {
        val method = textReader(source) ?: throw ExtensionHost.HostException("unsupported", NO_READER)
        val result: Any? = try {
            if (method.parameterCount == 1) {
                method.invoke(source, page)
            } else {
                runBlocking { suspendCoroutineUninterceptedOrReturn<Any?> { continuation -> method.invoke(source, page, continuation) } }
            }
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
        return result as? String ?: throw ExtensionHost.HostException("failed", "fetchPageText did not answer text")
    }
}
