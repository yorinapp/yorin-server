// Adapted from https://gitlab.com/shosetsuorg/kotlin-lib (app/shosetsu/lib/lua/ShosetsuLuaLib.kt, Globals.kt and the
// Lua helpers in src/main/resources/lua). Copyright (C) the Shosetsu developers. GNU General Public License v3.0 or
// later. Changed for Yorin: one library per extension (its HTTP client and its repository's libraries) instead of
// static state; no LuajavaLib, files or processes; `Request` reads the answer at once, so nothing is left open; HTTP
// errors name the address; `require` is the same function as `Require`.
@file:Suppress("FunctionName", "unused")

package app.yorin.sourcehosts.shosetsu.lib

import okhttp3.CacheControl
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Attribute
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.select.NodeVisitor
import org.luaj.vm2.Globals
import org.luaj.vm2.LoadState
import org.luaj.vm2.LuaError
import org.luaj.vm2.LuaFunction
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.compiler.LuaC
import org.luaj.vm2.lib.Bit32Lib
import org.luaj.vm2.lib.CoroutineLib
import org.luaj.vm2.lib.PackageLib
import org.luaj.vm2.lib.StringLib
import org.luaj.vm2.lib.TableLib
import org.luaj.vm2.lib.TwoArgFunction
import org.luaj.vm2.lib.ZeroArgFunction
import org.luaj.vm2.lib.jse.CoerceJavaToLua
import org.luaj.vm2.lib.jse.CoerceLuaToJava
import org.luaj.vm2.lib.jse.JseBaseLib
import org.luaj.vm2.lib.jse.JseMathLib
import org.luaj.vm2.lib.jse.JseOsLib
import java.util.concurrent.TimeUnit

/** Lua's `data[QUERY]` and `data[PAGE]` keys, and `expandURL`'s and `shrinkURL`'s types. */
object ShosetsuKeys {
    const val QUERY = 0
    const val PAGE = 1
    const val KEY_NOVEL_URL = 1
    const val KEY_CHAPTER_URL = 2
}

/**
 * Shosetsu's globals for one extension: what its scripts and libraries call, looked up through the globals'
 * `__index` as in Shosetsu, the Lua helpers first and then [LibFunctions].
 */
class ShosetsuLuaLib(
    private val client: OkHttpClient,
    private val libLoader: (name: String) -> LuaValue?,
    private val logger: (String) -> Unit = {},
) {
    val functions = LibFunctions()

    /** The globals a script runs in: Lua's base libraries (sandboxed), Shosetsu's functions, read-only. */
    fun globals(): Globals {
        val g = Globals().apply {
            load(JseBaseLib())
            load(PackageLib())
            load(Bit32Lib())
            load(TableLib())
            load(StringLib())
            load(CoroutineLib())
            load(JseMathLib())
            load(JseOsLib())
            LoadState.install(this)
            LuaC.install(this)
            // A script reads the network only through these functions: no files, processes or Java classes.
            listOf("dofile", "loadfile", "luajava", "io", "debug", "require").forEach { set(it, LuaValue.NIL) }
            set("QUERY", LuaValue.valueOf(ShosetsuKeys.QUERY))
            set("PAGE", LuaValue.valueOf(ShosetsuKeys.PAGE))
            set("KEY_CHAPTER_URL", LuaValue.valueOf(ShosetsuKeys.KEY_CHAPTER_URL))
            set("KEY_NOVEL_URL", LuaValue.valueOf(ShosetsuKeys.KEY_NOVEL_URL))
            freeze("package")
            freeze("bit32")
            freeze("table")
            freeze("coroutine")
            freeze("math")
            freeze("os", listOf("clock", "date", "difftime", "setlocale", "time"))
        }
        val index = Index(g["load"] as LuaFunction)
        g.setmetatable(LuaTable().also { it["__index"] = index })
        return g
    }

    private fun Globals.freeze(key: String, allowed: List<String>? = null) {
        val table = get(key) as? LuaTable ?: return
        val source = if (allowed == null) table else LuaTable().also { t -> allowed.forEach { t[it] = table[it] } }
        set(
            key,
            LuaTable().also { frozen ->
                frozen.setmetatable(
                    LuaTable().also { mt ->
                        mt["__index"] = source
                        mt["__newindex"] = object : ZeroArgFunction() {
                            override fun call(): LuaValue = throw LuaError("$key is read-only.")
                        }
                    },
                )
            },
        )
    }

    /** Shosetsu's `__index`: the Lua helpers, then [functions] bound to the library (`wrap`). */
    private inner class Index(private val load: LuaFunction) : TwoArgFunction() {
        private val lib: LuaValue = CoerceJavaToLua.coerce(functions)
        private val luaFuncs: Map<String, LuaValue> by lazy {
            LuaHelpers.ALL.mapValues { (name, text) -> load.call(LuaValue.valueOf(text), LuaValue.valueOf("luafunc($name)")).call() }
        }
        private val wrap by lazy { luaFuncs.getValue("wrap") as LuaFunction }

        override fun call(self: LuaValue, k: LuaValue): LuaValue {
            if (k.isstring()) {
                luaFuncs[k.tojstring()]?.let { return it }
                if (k.tojstring() == "require") return wrap.call(lib, lib["Require"])
                val o = lib[k.tostring()]
                if (o != null && !o.isnil()) return wrap.call(lib, o)
            }
            return LuaValue.NIL
        }
    }

    /** The functions Shosetsu gives scripts, called as `Name(...)` (Shosetsu's `LibFunctions`). */
    inner class LibFunctions {
        fun DEFAULT_CACHE_CONTROL(): CacheControl = CacheControl.Builder().maxAge(10, TimeUnit.MINUTES).build()
        fun DEFAULT_HEADERS(): Headers = Headers.Builder().build()
        fun DEFAULT_BODY(): RequestBody = FormBody.Builder().build()

        fun AsList(arr: Any?): Any? = arr
        fun <E> Reverse(arr: Array<E>) = arr.reverse()

        fun Listing(name: String, increments: Boolean, func: LuaFunction) = Novel.Listing(name, increments, func)

        fun _Novel(): Novel.Info = Novel.Info()
        fun _NovelInfo(): Novel.Info = Novel.Info()
        fun _NovelChapter(): Novel.Chapter = Novel.Chapter()
        fun _NovelStatus(type: Int): Novel.Status = Novel.Status.fromInt(type)
        fun _ChapterType(type: Int): Novel.ChapterType = Novel.ChapterType.valueOf(type)

        fun Require(name: String): LuaValue = libLoader(name)
            ?: throw LuaError("This extension needs the library \"$name\", which its repository doesn't have")

        fun HeaderFilter(name: String) = Filter.Header(name)
        fun SeparatorFilter() = Filter.Separator
        fun TextFilter(id: Int, name: String) = Filter.Text(id, name)
        fun PasswordFilter(id: Int, name: String) = Filter.Password(id, name)
        fun SwitchFilter(id: Int, name: String) = Filter.Switch(id, name)
        fun CheckboxFilter(id: Int, name: String) = Filter.Checkbox(id, name)
        fun TriStateFilter(id: Int, name: String) = Filter.TriState(id, name)
        fun DropdownFilter(id: Int, name: String, choices: Array<String>) = Filter.Dropdown(id, name, choices.toList())
        fun RadioGroupFilter(id: Int, name: String, choices: Array<String>) =
            Filter.RadioGroup(id, name, choices.toList())
        fun FilterList(name: String, filters: Array<Filter<*>>) = Filter.FList(name, filters.toList())
        fun <T> FilterGroup(name: String, filters: Array<Filter<T>>) = Filter.Group(name, filters.toList())

        fun _GET(url: String, headers: Headers, cacheControl: CacheControl): Request =
            Request.Builder().url(url).headers(headers).cacheControl(cacheControl).build()

        fun _POST(url: String, headers: Headers, body: RequestBody, cacheControl: CacheControl): Request =
            Request.Builder().url(url).post(body).headers(headers).cacheControl(cacheControl).build()

        fun _NodeVisitor(head: LuaFunction, tail: LuaFunction, elemsOnly: Boolean) = object : NodeVisitor {
            override fun head(node: Node, depth: Int) {
                if (!elemsOnly || node is Element) head.call(CoerceJavaToLua.coerce(node), LuaValue.valueOf(depth))
            }

            override fun tail(node: Node, depth: Int) {
                if (!elemsOnly || node is Element) tail.call(CoerceJavaToLua.coerce(node), LuaValue.valueOf(depth))
            }
        }

        fun _PageOfElem(elem: Element, removeStyleAttr: Boolean, customStyle: String, keepScripts: Boolean): String {
            val toRemove = mutableListOf<Element>()
            elem.traverse(
                object : NodeVisitor {
                    override fun head(node: Node, depth: Int) {
                        if (node !is Element) return
                        if ((!keepScripts && node.tagName() == "script") ||
                            (removeStyleAttr && node.tagName() == "style")
                        ) {
                            toRemove.add(node)
                            return
                        }
                        val attributes = arrayListOf<Attribute>()
                        node.attributes().forEach {
                            if ((removeStyleAttr && it.key == "style") || (!keepScripts && it.key.startsWith("on"))) {
                                attributes.add(it)
                            }
                        }
                        attributes.forEach { node.removeAttr(it.key) }
                    }

                    override fun tail(node: Node, depth: Int) {}
                },
            )
            toRemove.forEach { it.remove() }
            val head = if (customStyle != "") "<style type=\"text/css\">$customStyle</style>" else ""
            return "<!DOCTYPE html><html><head>$head</head><body>${elem.outerHtml()}</body></html>"
        }

        fun Document(str: String): Document = Jsoup.parse(str)

        /** The answer, read at once: its body is in memory and the connection is closed. */
        fun Request(req: Request): Response = client.newCall(req).execute().use { response ->
            val bytes = response.body.bytes()
            response.newBuilder().body(bytes.toResponseBody(response.body.contentType())).build()
        }

        fun RequestDocument(req: Request): Document {
            val response = Request(req)
            if (!response.isSuccessful) throw LuaError("HTTP ${response.code} for ${req.url}")
            return Jsoup.parse(response.body.string(), response.request.url.toString())
        }

        fun GETDocument(url: String): Document = RequestDocument(_GET(url, DEFAULT_HEADERS(), DEFAULT_CACHE_CONTROL()))

        fun HttpClient(): OkHttpClient = client
        fun HttpClientBuilder(): OkHttpClient.Builder = client.newBuilder()
        fun RequestBuilder(): Request.Builder = Request.Builder()
        fun HeadersBuilder(): Headers.Builder = Headers.Builder()
        fun FormBodyBuilder(): FormBody.Builder = FormBody.Builder()
        fun DefaultCacheControl(): CacheControl.Builder = CacheControl.Builder()
        fun MediaType(str: String): MediaType = str.toMediaType()
        fun RequestBody(data: String, type: MediaType): RequestBody = data.toRequestBody(type)
        fun CookieJar(): CookieJar = client.cookieJar
        fun CookieJar(saveFromResponse: LuaFunction, loadForRequest: LuaFunction) = object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                saveFromResponse.call(CoerceJavaToLua.coerce(url), CoerceJavaToLua.coerce(cookies))
            }

            @Suppress("UNCHECKED_CAST")
            override fun loadForRequest(url: HttpUrl): List<Cookie> =
                (CoerceLuaToJava.coerce(loadForRequest.call(CoerceJavaToLua.coerce(url)), Array<Cookie>::class.java)
                    as Array<Cookie>).toList()
        }
        fun CookieBuilder(): Cookie.Builder = Cookie.Builder()
        fun CookieParse(url: String, setCookie: String): Cookie? = Cookie.parse(url.toHttpUrl(), setCookie)
        fun CookieParseAll(url: String, headers: Headers): List<Cookie> = Cookie.parseAll(url.toHttpUrl(), headers)
        fun Interceptor(block: LuaFunction) = Interceptor { chain ->
            CoerceLuaToJava.coerce(block.call(CoerceJavaToLua.coerce(chain)), Response::class.java) as Response
        }
        fun HttpUrlBuilder(): HttpUrl.Builder = HttpUrl.Builder()
        fun HttpUrl(url: String): HttpUrl? = url.toHttpUrlOrNull()
        fun Log(name: String, arguments: String) = logger("$name: $arguments")

        /** Waits [milliseconds] (Shosetsu busy-waits; the host sleeps). */
        fun delay(milliseconds: Long) = Thread.sleep(milliseconds.coerceIn(0, 30_000))
    }
}
