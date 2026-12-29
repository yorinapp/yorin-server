package app.yorin.sourcehosts

import java.io.File
import java.net.URLClassLoader
import java.util.jar.JarFile

/**
 * Loads a user-added JAR on the JVM (the shared extension host; Android uses a DexClassLoader, see
 * contracts/source-shims/README.md).
 *
 * - A class the JAR contains is defined from the JAR, even when the host has a class of that name: a Kotatsu
 *   parsers JAR brings its own `org.koitharu.kotatsu.parsers` API, and that one must win.
 * - Classes under [rebindPrefixes] are defined again in this loader from the host's own bytes, so a host bridge
 *   (Kotatsu's `MangaLoaderContext` subclass) links against the JAR's API instead of the host's copy.
 * - Classes under [hostPrefixes] always come from the host, even when the JAR has a copy (IReader's API, which
 *   the app provides like Mihon's extensions-lib).
 * - Everything else (Kotlin, coroutines, OkHttp, Jsoup, Ktor, Ksoup, luaj, the hosted models) comes from [parent].
 */
class ExtensionClassLoader(
    val jar: File,
    parent: ClassLoader,
    private val rebindPrefixes: List<String> = emptyList(),
    private val hostPrefixes: List<String> = emptyList(),
) : URLClassLoader(arrayOf(jar.toURI().toURL()), parent) {

    /** Every class name in the JAR, without inner classes. */
    val classNames: List<String> = JarFile(jar).use { file ->
        file.entries().asSequence()
            .map { it.name }
            .filter { it.endsWith(".class") && !it.contains('$') && !it.startsWith("META-INF/") }
            .map { it.removeSuffix(".class").replace('/', '.') }
            .sorted()
            .toList()
    }

    private val inJar: Set<String> = JarFile(jar).use { file ->
        file.entries().asSequence().map { it.name }.filter { it.endsWith(".class") }.toSet()
    }

    /** Whether the JAR brings a class itself (e.g. its own Kotatsu API). */
    fun contains(className: String): Boolean = "${className.replace('.', '/')}.class" in inJar

    override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(getClassLoadingLock(name)) {
        findLoadedClass(name)?.let { return it }
        val path = "${name.replace('.', '/')}.class"
        val own = when {
            hostPrefixes.any(name::startsWith) -> null
            path in inJar -> findClass(name)
            rebindPrefixes.any(name::startsWith) -> {
                val bytes = parent.getResourceAsStream(path)?.use { it.readBytes() }
                bytes?.let { defineClass(name, it, 0, it.size) }
            }
            else -> null
        }
        val loaded = own ?: parent.loadClass(name)
        if (resolve) resolveClass(loaded)
        loaded
    }
}
