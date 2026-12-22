package app.yorin.server

import app.yorin.server.cloudstream.NewPipeDownloader
import android.util.Log
import app.yorin.cloudstream.admin.AdminApi
import app.yorin.cloudstream.engine.Engine
import app.yorin.cloudstream.engine.OkHttpFetcher
import app.yorin.cloudstream.repo.StateStore
import app.yorin.cloudstream.server.Router
import app.yorin.extensionhost.ExtensionHost
import app.yorin.extensionhost.OkHttpHostHttp
import app.yorin.server.android.JvmContext
import app.yorin.server.aniyomi.AniyomiAddons
import app.yorin.server.cloudstream.DexConverter
import app.yorin.server.cloudstream.JvmPluginLoader
import app.yorin.server.http.YorinHttpServer
import app.yorin.server.net.LanAddress
import app.yorin.server.net.MdnsAdvertiser
import app.yorin.server.net.Pairing
import app.yorin.server.suwayomi.SuwayomiEngine
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.initClient
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.InetAddress
import java.util.Properties

/** Wires the engines and the HTTP server together. */
class YorinServer(
    private val config: ServerConfig,
    private val suwayomiFactory: (File) -> SuwayomiEngine = { SuwayomiEngine(it, localJar = config.suwayomiJar) },
    /** Changes CloudStream's HTTP client once it is built (the iPhone sends its requests through URLSession). */
    private val clientHook: ((okhttp3.OkHttpClient) -> okhttp3.OkHttpClient)? = null,
    /** Answer at once and load installed CloudStream extensions after (the iPhone: a large one takes minutes). */
    private val loadInBackground: Boolean = false,
) {
    val identity = ServerIdentity.loadOrCreate(File(config.dataDir, "server.json"), config.resetToken)
    private val mapper = jacksonObjectMapper()

    var engine: Engine? = null
        private set
    var suwayomi: SuwayomiEngine? = null
        private set
    var mihon: ExtensionHost? = null
        private set
    private var cloudStreamError: String? = null
    private var http: YorinHttpServer? = null
    var mdns: MdnsAdvertiser? = null
        private set

    /**
     * The address other devices use: the bind address, or for `0.0.0.0` this computer's LAN address at the time of
     * asking (it may change while the server runs).
     */
    val advertisedAddress: InetAddress get() = LanAddress.advertised(config.host)

    val port: Int get() = http?.listeningPort ?: config.port
    /**
     * `http://<host>:<port>/<token>`. While a request is answered, the host is the one the client used (so a server
     * bound to the LAN or `0.0.0.0` hands out URLs the client can reach); otherwise the bind address.
     */
    val baseUrl: String get() = http?.publicBaseUrl() ?: "http://${config.host}:$port/${identity.token}"

    /** Starts the HTTP server; the CloudStream engine is ready when this returns, Suwayomi starts in the background. */
    fun start(): YorinServer {
        if (ServerConfig.CLOUDSTREAM in config.engines) startCloudStream()
        if (ServerConfig.MIHON in config.engines) {
            mihon = ExtensionHost(File(config.dataDir, "mihon"), OkHttpHostHttp(), persistCookies = true)
        }
        if (ServerConfig.SUWAYOMI in config.engines) {
            suwayomi = suwayomiFactory(File(config.dataDir, "suwayomi")).also { it.startAsync() }
        }
        bind(config.port)
        if (config.mdns && MdnsAdvertiser.shouldAdvertise(advertisedAddress)) {
            mdns = MdnsAdvertiser(advertisedAddress, port, config.name, identity.serverId, AdminApi.API_VERSION)
                .also { it.startAsync() }
        }
        return this
    }

    /** Builds and starts the HTTP listener on [port] (0 picks one). */
    private fun bind(port: Int) {
        val router = engine?.let { e -> Router(identity.token, e, AdminApi(e, VERSION, { baseUrl }, mapper), mapper) }
        http = YorinHttpServer(
            host = config.host,
            port = port,
            token = identity.token,
            info = ::info,
            router = router,
            suwayomi = { suwayomi?.upstream() },
            mihon = mihon,
            aniyomi = mihon?.let(::AniyomiAddons),
            pair = { pairing().json() },
            json = { mapper.writeValueAsString(it) },
        ).also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
    }

    /** Whether the HTTP listener is bound and its accept thread runs. */
    val isListening: Boolean get() = http?.isAlive == true

    /** Closes the listener and its threads; the engines stay loaded. Does nothing when it is closed already. */
    @Synchronized
    fun stopListener() {
        http?.stop()
    }

    /**
     * Replaces a closed or dead listener with a new one, on the same port when it is free, else on any. The engines,
     * their loaded extensions and the token stay.
     */
    @Synchronized
    fun rebind(): YorinServer {
        if (isListening) return this
        val previous = http?.listeningPort?.takeIf { it > 0 } ?: config.port
        http?.stop()
        try {
            bind(previous)
        } catch (e: java.io.IOException) {
            bind(0)
        }
        return this
    }

    /** What the QR code holds (`yorin://server?url=…&token=…&id=…`) and `/<token>/pair.json` answers. */
    fun pairing(): Pairing =
        Pairing(LanAddress.origin(advertisedAddress, port), identity.token, identity.serverId, config.name)

    private fun startCloudStream() {
        try {
            val dir = File(config.dataDir, "cloudstream")
            val context = JvmContext(dir)
            CloudStreamApp().attach(context)
            app.initClient(context)
            clientHook?.let { app.baseClient = it(app.baseClient) }
            NewPipeDownloader.install()
            val e = Engine(
                store = StateStore(File(dir, "state.json")),
                fetcher = OkHttpFetcher(),
                loader = JvmPluginLoader(context, DexConverter(File(dir, "jars"))),
                extensionsDir = File(dir, "extensions"),
            )
            runBlocking { e.start(inBackground = loadInBackground) }
            engine = e
        } catch (t: Throwable) {
            cloudStreamError = t.message ?: t.javaClass.simpleName
            Log.e(TAG, "CloudStream engine failed", t)
        }
    }

    fun info(): Map<String, Any?> = mapOf(
        "serverId" to identity.serverId,
        "name" to config.name,
        "version" to VERSION,
        // The runtime package the iPhone app shipped this engine in (-Pyorin.iosRuntime at build time), else null.
        "runtime" to RUNTIME,
        "apiVersion" to AdminApi.API_VERSION,
        "engines" to buildList {
            if (ServerConfig.CLOUDSTREAM in config.engines) {
                add(buildMap {
                    put("id", ServerConfig.CLOUDSTREAM)
                    put("status", if (engine != null) "running" else "failed")
                    cloudStreamError?.let { put("error", it) }
                    engine?.let {
                        put("extensions", runBlocking { it.addons().size })
                        // Extensions load on demand: how many are loaded now, and how many may be at most.
                        put("loadedExtensions", it.loadedCount())
                        if (it.maxLoaded != Int.MAX_VALUE) put("maxLoadedExtensions", it.maxLoaded)
                    }
                })
            }
            if (mihon != null) add(mapOf("id" to ServerConfig.MIHON, "status" to "running"))
            suwayomi?.let { add(it.info()) }
        },
    )

    fun stop() {
        mdns?.stop()
        http?.stop()
        suwayomi?.stop()
    }

    companion object {
        private const val TAG = "YorinServer"

        val RUNTIME: Int? by lazy {
            val props = Properties()
            YorinServer::class.java.getResourceAsStream("/app/yorin/server/version.properties")?.use { props.load(it) }
            props.getProperty("runtime")?.toIntOrNull()
        }

        val VERSION: String by lazy {
            val props = Properties()
            YorinServer::class.java.getResourceAsStream("/app/yorin/server/version.properties")?.use { props.load(it) }
            props.getProperty("version", "dev")
        }
    }
}
