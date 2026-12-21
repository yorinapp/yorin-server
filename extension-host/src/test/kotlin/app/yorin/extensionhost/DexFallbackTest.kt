package app.yorin.extensionhost

import com.android.tools.r8.CompilationMode
import com.android.tools.r8.D8
import com.android.tools.r8.D8Command
import com.android.tools.r8.JdkClassFileProvider
import com.android.tools.r8.OutputMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Method
import java.util.zip.ZipFile

/**
 * [DexFallback] translates a method register by register when dex2jar's analysis does not fit the heap. Here every
 * method of [FallbackSamples] is forced onto it (a budget of nothing), the result is loaded and verified by the JVM
 * like any class, and each method returns what the original returns for a range of inputs.
 */
class DexFallbackTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val samples = "app.yorin.extensionhost.FallbackSamples"

    private fun classFiles(): List<File> {
        val dir = tmp.newFolder("classes")
        val names = listOf(samples, "$samples\$Shape", "$samples\$Sq", "$samples\$Rect")
        return names.map { name ->
            val bytes = javaClass.classLoader.getResourceAsStream(name.replace('.', '/') + ".class")!!.use { it.readBytes() }
            File(dir, name.substringAfterLast('.') + ".class").also { it.writeBytes(bytes) }
        }
    }

    private fun convert(): Pair<Dex2JarConverter, File> {
        val dexDir = tmp.newFolder("dex")
        D8.run(
            D8Command.builder().addProgramFiles(classFiles().map { it.toPath() })
                .addLibraryResourceProvider(JdkClassFileProvider.fromSystemJdk())
                .setMinApiLevel(24).setMode(CompilationMode.RELEASE)
                .setOutput(dexDir.toPath(), OutputMode.DexIndexed).build(),
        )
        val converter = Dex2JarConverter().apply { cellBudgetOverride = 0 }
        val jar = File(tmp.newFolder("out"), "samples.jar")
        converter.convert(File(dexDir, "classes.dex"), jar)
        return converter to jar
    }

    /** Loads the converted classes alone (the JDK above them): HotSpot verifies them by their frames. */
    private fun loader(jar: File) = object : ClassLoader(ClassLoader.getPlatformClassLoader()) {
        override fun findClass(name: String): Class<*> {
            val bytes = ZipFile(jar).use { zip ->
                val entry = zip.getEntry("${name.replace('.', '/')}.class") ?: throw ClassNotFoundException(name)
                zip.getInputStream(entry).readBytes()
            }
            return defineClass(name, bytes, 0, bytes.size)
        }
    }

    private fun call(m: Method, vararg args: Any?): Any? = try {
        m.invoke(null, *args)
    } catch (e: java.lang.reflect.InvocationTargetException) {
        "threw ${e.targetException.javaClass.name}"
    }

    @Test
    fun everyShapeTranslatesToVerifiedCodeThatBehavesTheSame() {
        val (converter, jar) = convert()
        assertEquals(emptyList<String>(), converter.skipped)
        assertTrue("methods went the direct way: ${converter.translatedDirectly}", converter.translatedDirectly.size >= 9)

        val converted = loader(jar).loadClass(samples)
        val original = FallbackSamples::class.java
        // Linking verifies every method, not only the ones called.
        converted.declaredMethods.forEach { it.modifiers }
        val ints = listOf(-5, -1, 0, 1, 2, 3, 4, 7, 11, 100)
        val checked = mutableListOf<String>()

        fun same(name: String, argsList: List<Array<Any?>>) {
            val types = argsList.first().map { a ->
                when (a) {
                    is Int -> Int::class.javaPrimitiveType!!
                    is Long -> Long::class.javaPrimitiveType!!
                    is Double -> Double::class.javaPrimitiveType!!
                    is String -> String::class.java
                    is IntArray -> IntArray::class.java
                    else -> error("type")
                }
            }.toTypedArray()
            val want = original.getMethod(name, *types)
            val got = converted.getMethod(name, *types)
            for (args in argsList) {
                assertEquals("$name(${args.toList()})", call(want, *args), call(got, *args))
            }
            checked += name
        }

        same("typeConflict", ints.map { arrayOf<Any?>(it) })
        same("interfaces", ints.map { arrayOf<Any?>(it) })
        same("wide", ints.flatMap { n -> listOf(arrayOf<Any?>(3L, 0.5, n), arrayOf<Any?>(-7_000_000_000L, 1e5, n)) })
        same("switches", ((-1..6) + 100).map { arrayOf<Any?>(it) })
        same(
            "tryCatch",
            listOf("12", "x", "0", "7", "-3").flatMap { t -> listOf(0, 1, 5).map { arrayOf<Any?>(t, intArrayOf(9, 8, 7), it) } },
        )
        same("arrays", ints.map { arrayOf<Any?>(it.coerceAtLeast(0)) })
        same("fields", ints.map { arrayOf<Any?>(it) })
        same("arithmetic", ints.flatMap { a -> listOf(0, 3, -4, 9).map { b -> arrayOf<Any?>(a, b) } })
        same("loops", ints.map { arrayOf<Any?>(it.coerceAtLeast(0) * 3) })
        assertEquals(9, checked.size)
    }
}
