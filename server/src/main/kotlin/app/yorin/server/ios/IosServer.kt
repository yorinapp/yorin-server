package app.yorin.server.ios

import android.util.Log
import app.yorin.extensionhost.HostHttpInterceptor
import app.yorin.extensionhost.ios.NativeHostHttp
import app.yorin.server.ServerConfig
import app.yorin.server.YorinServer
import org.json.JSONObject
import java.io.File

/**
 * Yorin Server's CloudStream engine inside the iPhone app's extension runtime (yorinapp/yorin
 * docs/ios-on-device-extensions.md): bound to 127.0.0.1 only, no Bonjour, no Mihon (the app's own host runs those)
 * and no Suwayomi. The app pairs with it like with any Yorin Server. CloudStream's HTTP goes through URLSession
 * ([NativeHostHttp]), as the Mihon host's does.
 *
 * Reached through `IosHost.call`:
 * - `server.start {"dataDir", "port"}` answers `{"result": {url, token, serverId}}`; a server that exists but whose
 *   listener is closed or dead (iOS closes sockets while the app is suspended) gets a new listener, same port if free;
 * - `server.stop {}` closes the listener and its threads (idempotent); the loaded extensions stay, so the next start
 *   is quick;
 * - `server.status {}` answers at once, never waiting for an install: `{"result": {"running", "listening", "busy",
 *   "phase", "extension", "url", "version", "runtime"}}`.
 */
object IosServer {
    private const val TAG = "IosServer"

    @Volatile
    private var server: YorinServer? = null

    @JvmStatic
    @Synchronized
    fun start(json: String): String {
        val running = server
        return try {
            if (running != null) return answer(if (running.isListening) running else running.rebind())
            val args = JSONObject(json)
            val config = ServerConfig(
                host = "127.0.0.1",
                port = args.optInt("port", 0),
                dataDir = File(args.getString("dataDir")),
                engines = setOf(ServerConfig.CLOUDSTREAM),
                name = args.optString("name", "This iPhone"),
                mdns = false,
            )
            // First, as in the Mihon host's client: it runs the interceptors after it, then URLSession.
            val native = HostHttpInterceptor(NativeHostHttp())
            val started = YorinServer(config, clientHook = { it.newBuilder().apply { interceptors().add(0, native) }.build() }, loadInBackground = true).start()
            server = started
            answer(started)
        } catch (t: Throwable) {
            Log.e(TAG, "could not start", t)
            JSONObject().put(
                "error",
                JSONObject().put("code", "failed").put("message", t.message ?: t.javaClass.simpleName),
            ).toString()
        }
    }

    @JvmStatic
    @Synchronized
    fun stop(@Suppress("UNUSED_PARAMETER") json: String): String {
        server?.stopListener()
        return JSONObject().put("result", JSONObject().put("stopped", true)).toString()
    }

    /** Not synchronized: a status call during a long start or install must not wait behind it. */
    @JvmStatic
    fun status(@Suppress("UNUSED_PARAMETER") json: String): String {
        val s = server
        val activity = s?.engine?.currentActivity()
        val result = JSONObject()
            .put("running", s != null)
            .put("listening", s?.isListening == true)
            .put("busy", activity != null)
            .put("phase", activity?.phase ?: JSONObject.NULL)
            .put("extension", activity?.extension ?: JSONObject.NULL)
            .put("url", if (s != null) "http://127.0.0.1:${s.port}" else JSONObject.NULL)
            .put("version", YorinServer.VERSION)
            .put("runtime", YorinServer.RUNTIME ?: JSONObject.NULL)
        return JSONObject().put("result", result).toString()
    }

    private fun answer(s: YorinServer): String = JSONObject()
        .put("result", JSONObject()
            .put("url", "http://127.0.0.1:${s.port}")
            .put("token", s.identity.token)
            .put("serverId", s.identity.serverId))
        .toString()
}
