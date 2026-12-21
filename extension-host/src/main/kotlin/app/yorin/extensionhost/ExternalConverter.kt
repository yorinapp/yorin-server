package app.yorin.extensionhost

import java.io.File
import java.util.zip.ZipInputStream

/**
 * A converter outside the JVM: the iOS app registers a native method (a WebAssembly build of the same converter in a
 * web view) and starts the VM with `-Dyorin.externalConverter=true`. Without that property nothing here runs.
 */
object ExternalConverter {
    /** Native, registered by the app with RegisterNatives; returns the jar, or null when it cannot convert. */
    @JvmStatic
    external fun convert(cs3: ByteArray): ByteArray?

    /** Tests: replaces the native call. */
    @Volatile
    internal var override: ((ByteArray) -> ByteArray?)? = null

    val enabled: Boolean get() = override != null || System.getProperty("yorin.externalConverter") == "true"

    /** What an external jar must be: a zip with at least one class. */
    internal fun validate(jar: ByteArray): String? {
        if (jar.size < 4 || jar[0] != 'P'.code.toByte() || jar[1] != 'K'.code.toByte()) return "not a zip"
        var classes = 0
        try {
            ZipInputStream(jar.inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.name.endsWith(".class")) classes++
                }
            }
        } catch (e: Exception) {
            return "unreadable zip: ${e.message}"
        }
        return if (classes == 0) "no classes" else null
    }

    /** Writes the external jar for [apk] to [jar] and answers true; answers false (logging why) to use the built-in converter. */
    fun tryConvert(apk: File, jar: File): Boolean {
        if (!enabled) return false
        val began = System.nanoTime()
        var why: String
        try {
            val out = (override ?: { b: ByteArray -> convert(b) })(apk.readBytes())
            why = if (out == null) "no result" else validate(out) ?: ""
            if (why.isEmpty() && out != null) {
                jar.parentFile?.mkdirs()
                jar.delete()
                jar.writeBytes(out)
                System.err.println("Converted ${apk.name} with WebAssembly in ${(System.nanoTime() - began) / 1_000_000} ms")
                return true
            }
        } catch (e: UnsatisfiedLinkError) {
            why = "not available"
        } catch (e: Exception) {
            why = e.javaClass.simpleName + ": " + e.message
        }
        jar.delete()
        System.err.println("WebAssembly conversion failed ($why), using the built-in converter")
        return false
    }
}
