package app.yorin.server.cloudstream

import app.yorin.extensionhost.Dex2JarConverter
import java.io.File
import java.security.MessageDigest

/**
 * Converts a `.cs3` (a ZIP with `classes*.dex` and `manifest.json`) to a JVM jar with dex2jar, as Suwayomi does for
 * Mihon APKs. Jars are cached by the SHA-256 of the `.cs3`, so each file is converted once.
 */
class DexConverter(private val jarsDir: File) {

    class ConversionException(message: String) : Exception(message)

    /** Where the converted jar of [cs3] is cached. */
    internal fun jarOf(cs3: File): File {
        val digest = MessageDigest.getInstance("SHA-256")
        cs3.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        return File(jarsDir, "${cs3.nameWithoutExtension.substringBefore('-')}-${hash.take(16)}-c${Dex2JarConverter.OUTPUT_VERSION}.jar")
    }

    /** Whether [cs3] has its converted jar already, so loading it needs no conversion. */
    fun isConverted(cs3: File): Boolean = cs3.isFile && jarOf(cs3).isFile

    /** The jar for [cs3], converting it when there is none yet. */
    fun jarFor(cs3: File): File {
        val jar = jarOf(cs3)
        if (jar.isFile) return jar
        jarsDir.mkdirs()
        // Jars of the same file from an older converter (some with stubbed methods) are of no use now.
        val stem = jar.name.substringBeforeLast("-c")
        jarsDir.listFiles { f -> f.name.startsWith("$stem.jar") || (f.name.startsWith("$stem-c") && f.name != jar.name && f.name.endsWith(".jar")) }?.forEach { it.delete() }
        // A conversion that ran out of memory at this heap or a bigger one would again: say so at once, not after
        // minutes of the same work. A bigger heap (another device, another setting) tries again.
        val failedAt = File(jarsDir, jar.name + ".oom")
        val heap = Runtime.getRuntime().maxMemory()
        if (failedAt.isFile && (failedAt.readText().trim().toLongOrNull() ?: 0L) >= heap) {
            throw OutOfMemoryError("${cs3.name} ran out of memory converting before")
        }
        val tmp = File(jarsDir, jar.name + ".tmp")
        tmp.delete()
        // The extension host's converter: no zip file system (the iPhone runtime has no jdk.zipfs), and the fixes
        // that make R8-shrunk code verify and load.
        try {
            Dex2JarConverter().convert(cs3, tmp)
        } catch (e: OutOfMemoryError) {
            tmp.delete()
            runCatching { failedAt.writeText(heap.toString()) }
            throw e
        } catch (e: Exception) {
            tmp.delete()
            throw ConversionException("dex2jar could not convert ${cs3.name}: ${e.message}")
        }
        failedAt.delete()
        if (!tmp.renameTo(jar)) throw ConversionException("cannot write ${jar.name}")
        return jar
    }
}
