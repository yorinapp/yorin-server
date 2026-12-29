package ireader.core.source.model

// Fresh declaration of the IReader extension API (see ../Source.kt).

data class MangaInfo(
    val key: String,
    val title: String,
    val artist: String = "",
    val author: String = "",
    val description: String = "",
    val genres: List<String> = emptyList(),
    val status: Long = UNKNOWN,
    val cover: String = "",
) {
    companion object {
        const val UNKNOWN = 0L
        const val ONGOING = 1L
        const val COMPLETED = 2L
        const val LICENSED = 3L
        const val PUBLISHING_FINISHED = 4L
        const val CANCELLED = 5L
        const val ON_HIATUS = 6L
    }
}

data class ChapterInfo(
    val key: String,
    val name: String,
    val dateUpload: Long = 0,
    val number: Float = -1f,
    val scanlator: String = "",
    val type: Long = NOVEL,
) {
    companion object {
        const val MIX = 0L
        const val NOVEL = 1L
        const val MUSIC = 2L
        const val MANGA = 3L
        const val MOVIE = 4L
    }
}

data class MangasPageInfo(val mangas: List<MangaInfo>, val hasNextPage: Boolean)

sealed class Page

data class Text(val text: String) : Page()

data class ImageUrl(val url: String) : Page()

data class PageUrl(val url: String) : Page()

abstract class Listing(val name: String)

sealed class Filter<V>(val name: String, var value: V) {
    /** The search box: a catalogue search is `getMangaList(listOf(Filter.Title().apply { value = query }), page)`. */
    class Title(name: String = "Title") : Filter<String>(name, "")

    class Check(name: String, value: Boolean? = null) : Filter<Boolean?>(name, value)

    class Select(name: String, val options: Array<String>, value: Int = 0) : Filter<Int>(name, value)

    class Note(name: String) : Filter<Unit>(name, Unit)
}

typealias FilterList = List<Filter<*>>

sealed class Command<V>(val name: String, var value: V) {
    class Fetch(name: String = "Fetch", var url: String = "", var html: String = "") : Command<String>(name, "")
}

typealias CommandList = List<Command<*>>
