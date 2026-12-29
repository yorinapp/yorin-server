package app.yorin.extensionhost

import app.yorin.extensionhost.hosted.KotatsuJs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Kotatsu's `evaluateJs` without a WebView: answers as `WebView.evaluateJavascript`, sandboxed, with a timeout. */
class KotatsuJsTest {
    private val js = KotatsuJs()

    @Test
    fun answersTheLastValueAsJson() = runBlocking {
        assertEquals("\"abc\"", js.evaluate("'a' + 'b' + 'c'"))
        assertEquals("3", js.evaluate("1 + 2"))
        assertEquals("true", js.evaluate("[1, 2].includes(2)"))
        assertEquals("{\"pages\":[\"/p/1.jpg\",\"/p/2.jpg\"]}", js.evaluate("({pages: [1, 2].map(n => '/p/' + n + '.jpg')})"))
        assertNull(js.evaluate("undefined"))
        assertNull(js.evaluate("null"))
        assertNull(js.evaluate("(function () {})"))
    }

    @Test
    fun unpacksAnEvalPackedScript() = runBlocking {
        // The usual reason a parser asks: a page hides its image list in a script that builds it with eval.
        val packed = "var out; eval(\"out = ['a', 'b'].map(function (x) { return x.toUpperCase(); }).join(',')\"); out"
        assertEquals("\"A,B\"", js.evaluate(packed))
    }

    @Test
    fun hasTheBrowserGlobalsParsersUse() = runBlocking {
        assertEquals("\"aGVsbG8=\"", js.evaluate("btoa('hello')"))
        assertEquals("\"hello\"", js.evaluate("atob('aGVsbG8=')"))
        assertEquals("\"hi\"", js.evaluate("window.x = 'hi'; console.log('ignored'); self.x"))
    }

    @Test
    fun eachCallStartsClean() = runBlocking {
        js.evaluate("var leftover = 1")
        assertEquals("\"undefined\"", js.evaluate("typeof leftover"))
    }

    @Test
    fun errorsAnswerNull() = runBlocking {
        assertNull(js.evaluate("throw new Error('no')"))
        assertNull(js.evaluate("this is not javascript"))
        assertNull(js.evaluate("(function f() { return f(); })()"))
    }

    @Test
    fun hasNoJavaNetworkOrFiles() = runBlocking {
        assertEquals("\"undefined\"", js.evaluate("typeof Packages"))
        assertEquals("\"undefined\"", js.evaluate("typeof java"))
        assertEquals("\"undefined\"", js.evaluate("typeof XMLHttpRequest"))
        assertEquals("\"undefined\"", js.evaluate("typeof fetch"))
        assertNull(js.evaluate("java.lang.System.exit(1)"))
    }

    @Test
    fun aScriptThatNeverEndsIsStopped() = runBlocking {
        val quick = KotatsuJs(timeoutMillis = 300)
        val started = System.nanoTime()
        assertNull(quick.evaluate("try { while (true) {} } catch (e) { 'caught' }"))
        val millis = (System.nanoTime() - started) / 1_000_000
        assertTrue("stopped after $millis ms", millis < 5_000)
        // The thread is usable again afterwards.
        assertEquals("2", quick.evaluate("1 + 1"))
    }
}
