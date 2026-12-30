package app.yorin.sourcehosts.shosetsu

import app.yorin.sourcehosts.HostedNovel
import app.yorin.sourcehosts.HostedNovelChapter
import app.yorin.sourcehosts.HostedNovelItem
import app.yorin.sourcehosts.HostedNovelSource
import app.yorin.sourcehosts.HostedSourceException
import app.yorin.sourcehosts.HostedSourceInfo
import app.yorin.sourcehosts.NotLoaded
import app.yorin.sourcehosts.NovelText
import app.yorin.sourcehosts.SourceIds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import org.luaj.vm2.Globals
import org.luaj.vm2.LoadState
import org.luaj.vm2.LuaError
import org.luaj.vm2.LuaFunction
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.Varargs
import org.luaj.vm2.compiler.LuaC
import org.luaj.vm2.lib.Bit32Lib
import org.luaj.vm2.lib.CoroutineLib
import org.luaj.vm2.lib.OneArgFunction
import org.luaj.vm2.lib.PackageLib
import org.luaj.vm2.lib.StringLib
import org.luaj.vm2.lib.TableLib
import org.luaj.vm2.lib.VarArgFunction
import org.luaj.vm2.lib.jse.CoerceJavaToLua
import org.luaj.vm2.lib.jse.CoerceLuaToJava
import org.luaj.vm2.lib.jse.JseBaseLib
import org.luaj.vm2.lib.jse.JseMathLib
import org.luaj.vm2.lib.jse.JseOsLib

/**
 * Runs Shosetsu Lua extensions on luaj (MIT) with the app's OkHttp client and Jsoup, as Novels sources. The Lua
 * API (globals, constructors, the extension table's fields) is written fresh from Shosetsu's published extension
 * docs; Shosetsu's kotlin-lib (GPL-3.0) is not used or copied. One Lua state per extension, used by one call at
 * a time.
 */
object ShosetsuHost {
    const val FORMAT = "shosetsu"

    /** Lua's `data[QUERY]` and `data[PAGE]` keys (`confirm`). */
    const val QUERY = 0
    const val PAGE = 1

    /**
     * Loads one extension script. [libraries] answers `require(name)` with a repository library's text (null when
     * the repository has none of that name). Returns the source, or why it cannot run.
     */
    fun load(
        script: String,
        httpClient: OkHttpClient,
        libraries: (name: String) -> String? = { null },
        lang: String = "en",
    ): Result {
        val runtime = ShosetsuLua(httpClient, libraries)
        val table = try {
            runtime.globals.load(script, "extension").call()
        } catch (e: LuaError) {
            return Result(
                null,
                NotLoaded("Shosetsu extension", "This Shosetsu extension failed to start: ${e.message}"),
            )
        }
        if (!table.istable()) {
            return Result(
                null,
                NotLoaded("Shosetsu extension", "This Shosetsu extension has no source table"),
            )
        }
        val name = table["name"].optjstring("Shosetsu extension")
        if (!table["parseNovel"].isfunction() || !table["getPassage"].isfunction()) {
            return Result(
                null,
                NotLoaded(
                    name,
                    "This Shosetsu extension can't open novels (no parseNovel or getPassage), so Yorin cannot add it",
                ),
            )
        }
        if (!table["id"].isnumber()) return Result(null, NotLoaded(name, "This Shosetsu extension has no id"))
        return Result(ShosetsuNovelSource(runtime, table, lang), null)
    }

    class Result(val source: HostedNovelSource?, val notLoaded: NotLoaded?)
}

/** The Lua state and the globals Shosetsu extensions expect. */
internal class ShosetsuLua(private val client: OkHttpClient, private val libraries: (String) -> String?) {
    val globals = Globals()
    private val loadedLibs = HashMap<String, LuaValue>()

    init {
        globals.load(JseBaseLib())
        globals.load(PackageLib())
        globals.load(TableLib())
        globals.load(StringLib())
        globals.load(Bit32Lib())
        globals.load(CoroutineLib())
        globals.load(JseMathLib())
        globals.load(JseOsLib())
        LoadState.install(globals)
        LuaC.install(globals)
        // A source script reads the network only through the host: no files, processes or Java classes.
        val os = globals["os"]
        globals["os"] =
            LuaTable().also { safe -> listOf("time", "date", "clock", "difftime").forEach { safe[it] = os[it] } }
        listOf("dofile", "loadfile", "luajava", "io", "debug", "package").forEach { globals[it] = LuaValue.NIL }
        install()
    }

    private fun fn(name: String, body: (Varargs) -> LuaValue) {
        globals[name] = object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs = body(args)
        }
    }

    private fun java(value: Any?): LuaValue = if (value == null) LuaValue.NIL else CoerceJavaToLua.coerce(value)

    private fun headersOf(value: LuaValue): Headers = when {
        value.isnil() -> Headers.Builder().build()
        value.isuserdata(Headers::class.java) -> value.touserdata(Headers::class.java) as Headers
        value.istable() -> Headers.Builder().apply {
            var k = LuaValue.NIL
            while (true) {
                val next = value.next(k)
                k = next.arg1()
                if (k.isnil()) break
                add(k.tojstring(), next.arg(2).tojstring())
            }
        }.build()
        else -> Headers.Builder().build()
    }

    private fun execute(request: Request): ShosetsuResponse = client.newCall(request).execute().use { response ->
        if (!response.isSuccessful) throw LuaError("HTTP ${response.code} for ${request.url}")
        ShosetsuResponse(response.code, response.body.string(), response.request.url.toString())
    }

    private fun install() {
        globals["QUERY"] = LuaValue.valueOf(ShosetsuHost.QUERY)
        globals["PAGE"] = LuaValue.valueOf(ShosetsuHost.PAGE)
        globals["ChapterType"] = LuaTable().also { t ->
            listOf("STRING", "HTML", "EPUB", "PDF", "MARKDOWN").forEachIndexed { i, n -> t[n] = LuaValue.valueOf(i) }
        }
        globals["NovelStatus"] = LuaTable().also { t ->
            listOf("PUBLISHING", "COMPLETED", "PAUSED", "UNKNOWN").forEachIndexed { i, n -> t[n] = LuaValue.valueOf(i) }
        }
        globals["require"] = object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                val name = arg.checkjstring()
                loadedLibs[name]?.let { return it }
                val text =
                    libraries(name)
                        ?: throw LuaError(
                            "This extension needs the library \"$name\", which its repository doesn't have",
                        )
                return globals.load(text, name).call().also { loadedLibs[name] = it }
            }
        }
        // Shosetsu's own name for it.
        globals["Require"] = globals["require"]

        // Network
        fn("GET") { a -> java(Request.Builder().url(a.checkjstring(1)).headers(headersOf(a.arg(2))).get().build()) }
        fn("POST") { a ->
            val body = a.arg(3).takeUnless(LuaValue::isnil)?.touserdata(RequestBody::class.java) as RequestBody?
            java(
                Request.Builder().url(
                    a.checkjstring(1),
                ).headers(headersOf(a.arg(2))).post(body ?: FormBody.Builder().build()).build(),
            )
        }
        fn("Request") { a -> java(execute(a.checkuserdata(1, Request::class.java) as Request)) }
        fn("RequestDocument") { a ->
            val r = execute(a.checkuserdata(1, Request::class.java) as Request)
            java(Jsoup.parse(r.text, r.url))
        }
        fn("GETDocument") { a ->
            val r = execute(Request.Builder().url(a.checkjstring(1)).headers(headersOf(a.arg(2))).get().build())
            java(Jsoup.parse(r.text, r.url))
        }
        fn("Document") { a -> java(Jsoup.parse(a.checkjstring(1))) }
        fn("HeadersBuilder") { java(Headers.Builder()) }
        fn("FormBodyBuilder") { java(FormBody.Builder()) }
        fn("DEFAULT_HEADERS") { java(Headers.Builder().build()) }
        fn("MediaType") { a -> java(a.checkjstring(1).toMediaType()) }
        fn("RequestBody") { a ->
            val type = a.arg(2).takeUnless(LuaValue::isnil)?.let {
                CoerceLuaToJava.coerce(it, okhttp3.MediaType::class.java) as okhttp3.MediaType?
            }
            java(a.checkjstring(1).toRequestBody(type))
        }

        // Shosetsu's value constructors: tables the host reads back (`confirm`: older scripts call setters).
        listOf("Novel", "NovelInfo", "NovelChapter").forEach { kind ->
            fn(kind) { a ->
                (if (a.arg1().istable()) a.arg1() else LuaTable()).also {
                    it["__kind"] =
                        LuaValue.valueOf(kind)
                }
            }
        }
        fn("Listing") { a ->
            LuaTable().also {
                it["name"] = a.arg(1)
                it["isIncrementing"] = a.arg(2)
                it["getListing"] = a.arg(3)
            }
        }

        // List helpers over Lua tables and Java lists (Jsoup Elements)
        fn("map") { a -> LuaTable().also { out -> each(a.arg(1)) { v -> out.insert(0, a.checkfunction(2).call(v)) } } }
        fn("filter") { a ->
            LuaTable().also { out ->
                each(a.arg(1)) { v -> if (a.checkfunction(2).call(v).toboolean()) out.insert(0, v) }
            }
        }
        fn("first") { a ->
            var found: LuaValue = LuaValue.NIL
            each(a.arg(1)) { v -> if (found.isnil() && a.checkfunction(2).call(v).toboolean()) found = v }
            found
        }
        fn("flatten") { a -> LuaTable().also { out -> each(a.arg(1)) { inner -> each(inner) { out.insert(0, it) } } } }
        fn("map2flat") { a ->
            LuaTable().also { out ->
                each(a.arg(1)) { v ->
                    each(a.checkfunction(2).call(v)) { w -> out.insert(0, a.checkfunction(3).call(w)) }
                }
            }
        }
    }

    /** Calls [body] for each value of a Lua array table or a Java Iterable. */
    fun each(value: LuaValue, body: (LuaValue) -> Unit) {
        when {
            value.istable() -> for (i in 1..value.length()) body(value[i])
            value.isuserdata() -> (value.touserdata() as? Iterable<*>)?.forEach { body(java(it)) }
            else -> Unit
        }
    }
}

/** What `Request(req)` gives a script: `:code()`, `:body():string()`. Read eagerly so nothing is left open. */
class ShosetsuResponse(private val status: Int, val text: String, val url: String) {
    fun code(): Int = status
    fun body(): Body = Body(text)

    class Body(private val text: String) {
        fun string(): String = text
    }
}

internal class ShosetsuNovelSource(
    private val lua: ShosetsuLua,
    private val table: LuaValue,
    lang: String,
) : HostedNovelSource {

    private val mutex = Mutex()
    private val listings = table["listings"]
    private val chapterType = table["chapterType"].optint(1)

    override val info = HostedSourceInfo(
        id = SourceIds.of(ShosetsuHost.FORMAT, table["id"].checkint().toString()),
        name = table["name"].optjstring("Shosetsu extension"),
        lang = lang,
        format = ShosetsuHost.FORMAT,
        section = "novels",
        supportsLatest = false,
        supportsSearch = table["hasSearch"].optboolean(true) && table["search"].isfunction(),
        baseUrl = table["baseURL"].optjstring(null),
    )

    private suspend fun <T> call(block: () -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                block()
            } catch (e: LuaError) {
                throw HostedSourceException(
                    "The Shosetsu extension failed: ${e.message?.substringAfterLast(": ") ?: e}",
                    e,
                )
            }
        }
    }

    private fun data(query: String?, page: Int) = LuaTable().also {
        if (query != null) it[ShosetsuHost.QUERY] = LuaValue.valueOf(query)
        it[ShosetsuHost.PAGE] = LuaValue.valueOf(page)
    }

    override suspend fun popular(page: Int): List<HostedNovelItem> = call {
        val listing = if (listings.istable()) listings[1] else LuaValue.NIL
        if (listing.isnil()) throw HostedSourceException("This source has no lists")
        if (page > 1 && !listing["isIncrementing"].toboolean()) return@call emptyList()
        novels((listing["getListing"] as LuaFunction).call(data(null, page)))
    }

    override suspend fun search(query: String, page: Int): List<HostedNovelItem> = call {
        if (!info.supportsSearch) throw HostedSourceException("This source has no search")
        if (page > 1 && !table["isSearchIncrementing"].optboolean(true)) return@call emptyList()
        novels(table["search"].call(data(query.trim(), page)))
    }

    override suspend fun details(path: String): HostedNovel = call {
        val novel = table["parseNovel"].call(LuaValue.valueOf(path), LuaValue.TRUE)
        val chapters = ArrayList<HostedNovelChapter>()
        lua.each(novel["chapters"]) { c ->
            chapters += HostedNovelChapter(
                name = c["title"].optjstring(""),
                path = c["link"].checkjstring(),
                releaseTime = c["release"].optjstring(null)?.ifEmpty { null },
                chapterNumber = c["order"].takeIf(LuaValue::isnumber)?.todouble(),
            )
        }
        HostedNovel(
            path = path,
            name = novel["title"].optjstring(""),
            cover = novel["imageURL"].optjstring(null)?.ifEmpty { null },
            genres = strings(novel["genres"]).joinToString(", ").ifEmpty { null },
            summary = novel["description"].optjstring(null)?.ifEmpty { null },
            author = strings(novel["authors"]).joinToString(", ").ifEmpty { null },
            artist = strings(novel["artists"]).joinToString(", ").ifEmpty { null },
            status = when (novel["status"].optint(3)) {
                0 -> "Ongoing"
                1 -> "Completed"
                2 -> "On Hiatus"
                else -> "Unknown"
            },
            chapters = chapters.sortedBy { it.chapterNumber ?: Double.MAX_VALUE },
        )
    }

    override suspend fun chapterText(path: String): String = call {
        val text = table["getPassage"].call(LuaValue.valueOf(path)).checkjstring()
        when (chapterType) {
            1 -> text // HTML
            0 -> NovelText.plainToHtml(text) // STRING
            else -> throw HostedSourceException("This chapter format (EPUB, PDF or Markdown) doesn't open in Yorin yet")
        }
    }

    private fun novels(list: LuaValue): List<HostedNovelItem> {
        val out = ArrayList<HostedNovelItem>()
        lua.each(list) { n ->
            out += HostedNovelItem(
                name = n["title"].optjstring(""),
                path = n["link"].checkjstring(),
                cover = n["imageURL"].optjstring(null)?.ifEmpty { null },
            )
        }
        return out
    }

    private fun strings(value: LuaValue): List<String> = ArrayList<String>().also { out ->
        lua.each(value) { out += it.tojstring() }
    }
}
