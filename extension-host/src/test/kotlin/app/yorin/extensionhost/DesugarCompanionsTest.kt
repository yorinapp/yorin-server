package app.yorin.extensionhost

import app.yorin.extensionhost.hosted.DesugarCompanions
import org.junit.Assert.assertEquals
import org.junit.Test

/** The `Interface$-CC` classes D8 makes for Android before 7.0, written on the JVM from the host's interfaces. */
class DesugarCompanionsTest {

    interface Shape {
        val sides: Int
        fun describe(prefix: String, times: Long, scale: Double): String = "$prefix:$sides:$times:$scale"
        fun area(): Double = sides * 1.5
        fun touch() {}

        companion object {
            @JvmStatic fun unit(): Int = 1
        }
    }

    class Square : Shape {
        override val sides = 4
        // An override must not be what $default$… runs: it calls the interface's own body.
        override fun describe(prefix: String, times: Long, scale: Double) = "overridden"
    }

    private val companion = DesugarCompanions(javaClass.classLoader).loadClass(Shape::class.java.name + "\$-CC")

    @Test
    fun runsTheInterfacesOwnDefaultBodies() {
        val describe = companion.getMethod(
            "\$default\$describe", Shape::class.java, String::class.java, Long::class.javaPrimitiveType, Double::class.javaPrimitiveType,
        )
        assertEquals("p:4:7:2.5", describe.invoke(null, Square(), "p", 7L, 2.5))
        assertEquals(6.0, companion.getMethod("\$default\$area", Shape::class.java).invoke(null, Square()))
        companion.getMethod("\$default\$touch", Shape::class.java).invoke(null, Square())
    }
}
