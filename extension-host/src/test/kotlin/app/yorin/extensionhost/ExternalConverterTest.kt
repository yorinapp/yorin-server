package app.yorin.extensionhost

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The external (WebAssembly) converter is tried first; anything but a jar with classes falls back to dex2jar. */
class ExternalConverterTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @After
    fun reset() {
        ExternalConverter.override = null
    }

    private fun zip(vararg names: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> names.forEach { z.putNextEntry(ZipEntry(it)); z.write(1); z.closeEntry() } }
        return out.toByteArray()
    }

    private fun apk() = File(tmp.root, "ext.cs3").apply { writeBytes(byteArrayOf(1, 2, 3)) }

    @Test
    fun aJarWithClassesIsUsed() {
        val jar = zip("a/B.class", "assets/x")
        ExternalConverter.override = { jar }
        val target = File(tmp.root, "out/ext.jar")
        assertTrue(ExternalConverter.tryConvert(apk(), target))
        assertArrayEquals(jar, target.readBytes())
    }

    @Test
    fun noResultFallsBack() {
        ExternalConverter.override = { null }
        val target = File(tmp.root, "ext.jar")
        assertFalse(ExternalConverter.tryConvert(apk(), target))
        assertFalse(target.exists())
    }

    @Test
    fun garbageAndEmptyJarsFallBack() {
        val target = File(tmp.root, "ext.jar")
        ExternalConverter.override = { byteArrayOf(9, 9, 9, 9, 9) }
        assertFalse(ExternalConverter.tryConvert(apk(), target))
        ExternalConverter.override = { zip("assets/x") }
        assertFalse(ExternalConverter.tryConvert(apk(), target))
        assertFalse(target.exists())
    }

    @Test
    fun anExceptionFallsBack() {
        ExternalConverter.override = { throw IllegalStateException("boom") }
        assertFalse(ExternalConverter.tryConvert(apk(), File(tmp.root, "ext.jar")))
    }

    @Test
    fun withoutTheAppsNativeMethodNothingRuns() {
        assertFalse(ExternalConverter.enabled)
        assertFalse(ExternalConverter.tryConvert(apk(), File(tmp.root, "ext.jar")))
        System.setProperty("yorin.externalConverter", "true")
        try {
            assertEquals(false, ExternalConverter.tryConvert(apk(), File(tmp.root, "ext.jar"))) // UnsatisfiedLinkError
        } finally {
            System.clearProperty("yorin.externalConverter")
        }
    }
}
