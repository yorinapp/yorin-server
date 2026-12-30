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
import app.yorin.sourcehosts.shosetsu.lib.Filter
import app.yorin.sourcehosts.shosetsu.lib.Novel
import app.yorin.sourcehosts.shosetsu.lib.ShosetsuKeys
import app.yorin.sourcehosts.shosetsu.lib.ShosetsuLuaLib
import app.yorin.sourcehosts.shosetsu.lib.mapify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.luaj.vm2.LuaError
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.lib.jse.CoerceJavaToLua

/**
 * Runs Shosetsu Lua extensions on luaj (MIT) with the app's OkHttp client and Jsoup, as Novels sources. The Lua
 * API (globals, constructors, filters, the extension table's keys) is Shosetsu's own, adapted from its kotlin-lib
 * in [app.yorin.sourcehosts.shosetsu.lib]. One Lua state per extension, used by one call at a time.
 */
object ShosetsuHost {
    const val FORMAT = "shosetsu"

    /** Lua's `data[QUERY]` and `data[PAGE]` keys. */
    const val QUERY = ShosetsuKeys.QUERY
    const val PAGE = ShosetsuKeys.PAGE

    /**
     * Loads one extension script. [libraries] answers `Require(name)` with a repository library's text (null when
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
        val id = table["id"].takeIf(LuaValue::isnumber)?.toint() ?: metadataId(script)
            ?: return Result(null, NotLoaded(name, "This Shosetsu extension has no id"))
        return try {
            Result(ShosetsuNovelSource(runtime, table as LuaTable, id, lang), null)
        } catch (e: LuaError) {
            Result(null, NotLoaded(name, "This Shosetsu extension failed to start: ${e.message}"))
        }
    }

    /** The id in the script's first line (`-- {"id": 1, ...}`), which newer scripts give instead of the table's. */
    private fun metadataId(script: String): Int? {
        val line = script.lineSequence().firstOrNull()?.trim()?.takeIf { it.startsWith("--") } ?: return null
        return Regex(""""id"\s*:\s*(-?\d+)""").find(line)?.groupValues?.get(1)?.toIntOrNull()
    }

    class Result(val source: HostedNovelSource?, val notLoaded: NotLoaded?)
}

/** The Lua state of one extension: Shosetsu's globals, and the repository libraries it requires, loaded once. */
internal class ShosetsuLua(client: OkHttpClient, private val libraries: (String) -> String?) {
    private val loadedLibs = HashMap<String, LuaValue>()
    private val lib = ShosetsuLuaLib(client, ::library)
    val globals = lib.globals()

    private fun library(name: String): LuaValue? {
        loadedLibs[name]?.let { return it }
        val text = libraries(name) ?: return null
        return globals.load(text, name).call().also { loadedLibs[name] = it }
    }

    /** Calls [body] for each value of a Lua array table or a Java list or array (Jsoup Elements). */
    fun each(value: LuaValue, body: (LuaValue) -> Unit) {
        when {
            value.istable() -> for (i in 1..value.length()) body(value[i])
            value.isuserdata() -> when (val o = value.touserdata()) {
                is Iterable<*> -> o.forEach { body(CoerceJavaToLua.coerce(it)) }
                is Array<*> -> o.forEach { body(CoerceJavaToLua.coerce(it)) }
                else -> Unit
            }
            else -> Unit
        }
    }
}

/** A novel or chapter as a script returns it: Shosetsu's Java object, or a plain Lua table with the same keys. */
private fun LuaValue.field(name: String): LuaValue = when {
    istable() -> get(name)
    isuserdata() -> when (val o = touserdata()) {
        is Novel.Info -> when (name) {
            "title" -> LuaValue.valueOf(o.title.orEmpty())
            "link" -> LuaValue.valueOf(o.link.orEmpty())
            "imageURL" -> LuaValue.valueOf(o.imageURL.orEmpty())
            "description" -> LuaValue.valueOf(o.description.orEmpty())
            "status" -> CoerceJavaToLua.coerce(o.status)
            "genres" -> CoerceJavaToLua.coerce(o.genres)
            "authors" -> CoerceJavaToLua.coerce(o.authors)
            "artists" -> CoerceJavaToLua.coerce(o.artists)
            "chapters" -> CoerceJavaToLua.coerce(o.chapters)
            else -> LuaValue.NIL
        }
        is Novel.Chapter -> when (name) {
            "title" -> LuaValue.valueOf(o.title.orEmpty())
            "link" -> LuaValue.valueOf(o.link.orEmpty())
            "release" -> LuaValue.valueOf(o.release.orEmpty())
            "order" -> LuaValue.valueOf(o.order)
            else -> LuaValue.NIL
        }
        is Novel.Listing -> when (name) {
            "name" -> LuaValue.valueOf(o.name)
            "isIncrementing" -> LuaValue.valueOf(o.isIncrementing)
            "getListing" -> o.getListing
            else -> LuaValue.NIL
        }
        else -> LuaValue.NIL
    }
    else -> LuaValue.NIL
}

/** A status as Shosetsu's `NovelStatus` (an enum) or a number: 0 publishing, 1 completed, 2 paused. */
private fun statusKey(value: LuaValue): Int = when {
    value.isnumber() -> value.toint()
    value.isuserdata() -> (value.touserdata() as? Novel.Status)?.key ?: -1
    else -> -1
}

internal class ShosetsuNovelSource(
    private val lua: ShosetsuLua,
    private val table: LuaTable,
    id: Int,
    lang: String,
) : HostedNovelSource {

    private val mutex = Mutex()
    private val listings = table["listings"]

    /** Shosetsu's default is STRING (plain text). */
    private val chapterType = table["chapterType"].let { v ->
        when {
            v.isnumber() -> v.toint()
            v.isuserdata() -> (v.touserdata() as? Novel.ChapterType)?.key ?: 0
            else -> 0
        }
    }

    /** The page number Shosetsu gives a script for the first page. */
    private val startIndex = table["startIndex"].optint(1)

    /** The script's search filters, whose values (their defaults) Shosetsu passes in every listing and search. */
    private val filters: List<Filter<*>> = ArrayList<Filter<*>>().also { out ->
        val declared = table["searchFilters"]
        if (declared.istable()) {
            var k = LuaValue.NIL
            while (true) {
                val next = declared.next(k)
                k = next.arg1()
                if (k.isnil()) break
                (next.arg(2).takeIf { it.isuserdata() }?.touserdata() as? Filter<*>)?.let(out::add)
            }
        }
    }

    override val info = HostedSourceInfo(
        id = SourceIds.of(ShosetsuHost.FORMAT, id.toString()),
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
        filters.mapify().forEach { (key, value) -> it[key] = CoerceJavaToLua.coerce(value) }
        if (query != null) it[ShosetsuHost.QUERY] = LuaValue.valueOf(query)
        it[ShosetsuHost.PAGE] = LuaValue.valueOf(startIndex + page - 1)
    }

    override suspend fun popular(page: Int): List<HostedNovelItem> = call {
        val listing = firstListing() ?: throw HostedSourceException("This source has no lists")
        if (page > 1 && !listing.field("isIncrementing").toboolean()) return@call emptyList()
        novels(listing.field("getListing").call(data(null, page)))
    }

    private fun firstListing(): LuaValue? = when {
        listings.istable() -> listings[1].takeUnless(LuaValue::isnil)
        listings.isuserdata() -> (listings.touserdata() as? Array<*>)?.firstOrNull()?.let(CoerceJavaToLua::coerce)
        else -> null
    }

    override suspend fun search(query: String, page: Int): List<HostedNovelItem> = call {
        if (!info.supportsSearch) throw HostedSourceException("This source has no search")
        if (page > 1 && !table["isSearchIncrementing"].optboolean(true)) return@call emptyList()
        novels(table["search"].call(data(query.trim(), page)))
    }

    override suspend fun details(path: String): HostedNovel = call {
        val novel = table["parseNovel"].call(LuaValue.valueOf(path), LuaValue.TRUE)
        val chapters = ArrayList<HostedNovelChapter>()
        lua.each(novel.field("chapters")) { c ->
            chapters += HostedNovelChapter(
                name = c.field("title").optjstring(""),
                path = c.field("link").checkjstring(),
                releaseTime = c.field("release").optjstring(null)?.ifEmpty { null },
                chapterNumber = c.field("order").takeIf(LuaValue::isnumber)?.todouble(),
            )
        }
        HostedNovel(
            path = path,
            name = novel.field("title").optjstring(""),
            cover = novel.field("imageURL").optjstring(null)?.ifEmpty { null },
            genres = strings(novel.field("genres")).joinToString(", ").ifEmpty { null },
            summary = novel.field("description").optjstring(null)?.ifEmpty { null },
            author = strings(novel.field("authors")).joinToString(", ").ifEmpty { null },
            artist = strings(novel.field("artists")).joinToString(", ").ifEmpty { null },
            status = when (statusKey(novel.field("status"))) {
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
                name = n.field("title").optjstring(""),
                path = n.field("link").checkjstring(),
                cover = n.field("imageURL").optjstring(null)?.ifEmpty { null },
            )
        }
        return out
    }

    private fun strings(value: LuaValue): List<String> = ArrayList<String>().also { out ->
        lua.each(value) { out += it.tojstring() }
    }
}
