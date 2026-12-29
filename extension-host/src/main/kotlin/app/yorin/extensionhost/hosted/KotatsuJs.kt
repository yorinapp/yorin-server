package app.yorin.extensionhost.hosted

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.mozilla.javascript.ClassShutter
import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.LambdaFunction
import org.mozilla.javascript.NativeJSON
import org.mozilla.javascript.RhinoException
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import org.mozilla.javascript.Undefined
import java.util.Base64

/**
 * `MangaLoaderContext.evaluateJs` for Kotatsu parsers on the JVM and the iPhone runtime, where there is no WebView:
 * Rhino, interpreted (no generated classes, so it runs on the iPhone's interpreter-only VM), in a fresh scope per call.
 *
 * The answer is what Android's `WebView.evaluateJavascript` gives the Kotatsu app: the script's last value as JSON
 * (a string comes back quoted), or null for `null`, `undefined`, a function, a script error or a timeout. The script
 * gets the standard objects plus `window`, `self`, `globalThis`, `atob`, `btoa` and a silent `console`; it has no
 * Java classes, no network and no files. A script that runs longer than [timeoutMillis] is stopped.
 */
class KotatsuJs(private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS) {

    suspend fun evaluate(script: String): String? = withContext(Dispatchers.IO) { evaluateBlocking(script) }

    fun evaluateBlocking(script: String): String? {
        val cx = factory.enterContext()
        try {
            cx.isInterpretedMode = true
            cx.languageVersion = Context.VERSION_ES6
            cx.maximumInterpreterStackDepth = MAX_STACK_DEPTH
            cx.instructionObserverThreshold = INSTRUCTION_CHECK
            // No Java class is visible to the script (initSafeStandardObjects already leaves out Packages and java).
            cx.setClassShutter(ClassShutter { false })
            cx.putThreadLocal(DEADLINE, System.nanoTime() + timeoutMillis * 1_000_000)
            val scope = cx.initSafeStandardObjects()
            browserGlobals(scope)
            val value = cx.evaluateString(scope, script, "evaluateJs", 1, null)
            return json(cx, scope, value)
        } catch (_: TimedOut) {
            return null
        } catch (_: RhinoException) {
            return null
        } catch (_: StackOverflowError) {
            return null
        } finally {
            Context.exit()
        }
    }

    private fun json(cx: Context, scope: Scriptable, value: Any?): String? {
        if (value == null || value is Undefined) return null
        val text = NativeJSON.stringify(cx, scope, value, null, null)
        return if (text is CharSequence) text.toString().takeUnless { it == "null" } else null
    }

    private fun browserGlobals(scope: ScriptableObject) {
        for (name in listOf("window", "self", "globalThis")) {
            if (!ScriptableObject.hasProperty(scope, name)) ScriptableObject.putProperty(scope, name, scope)
        }
        ScriptableObject.putProperty(scope, "atob", LambdaFunction(scope, "atob", 1) { _, _, _, args ->
            val text = Context.toString(args.getOrNull(0)).filterNot { it.isWhitespace() }
            val bytes = try {
                Base64.getDecoder().decode(text.padEnd((text.length + 3) / 4 * 4, '='))
            } catch (_: IllegalArgumentException) {
                throw Context.reportRuntimeError("atob: not Base64")
            }
            String(CharArray(bytes.size) { (bytes[it].toInt() and 0xFF).toChar() })
        })
        ScriptableObject.putProperty(scope, "btoa", LambdaFunction(scope, "btoa", 1) { _, _, _, args ->
            val text = Context.toString(args.getOrNull(0))
            if (text.any { it.code > 0xFF }) throw Context.reportRuntimeError("btoa: characters outside Latin-1")
            Base64.getEncoder().encodeToString(ByteArray(text.length) { text[it].code.toByte() })
        })
        val console = Context.getCurrentContext().newObject(scope)
        for (name in listOf("log", "info", "warn", "error", "debug")) {
            ScriptableObject.putProperty(console, name, LambdaFunction(scope, name, 0) { _, _, _, _ -> Undefined.instance })
        }
        ScriptableObject.putProperty(scope, "console", console)
    }

    /** Thrown from the instruction observer: an Error, so the script's own try/catch cannot swallow it. */
    private class TimedOut : Error("evaluateJs timed out")

    private companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 20_000L
        const val INSTRUCTION_CHECK = 10_000
        const val MAX_STACK_DEPTH = 2_000
        val DEADLINE = Any()

        val factory = object : ContextFactory() {
            override fun observeInstructionCount(cx: Context, instructionCount: Int) {
                val deadline = cx.getThreadLocal(DEADLINE) as? Long ?: return
                if (System.nanoTime() > deadline) throw TimedOut()
            }
        }
    }
}
