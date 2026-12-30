package eu.kanade.tachiyomi.source.model

import kotlinx.coroutines.runBlocking

/**
 * What [eu.kanade.tachiyomi.source.Source.getMangaUpdate] answers. tachiyomix 1.7 (mihonapp/extensions-lib,
 * Apache-2.0) made the manga, chapters and related manga lazy (`suspend` functions), so the app asks only for what it
 * shows; the 1.6 constructor and getters stay for extensions built before.
 */
@Suppress("UNUSED")
class SMangaUpdate(
    val manga: suspend () -> SManga,
    val chapters: suspend () -> List<SChapter>,
    val related: (suspend () -> List<SManga>)? = null,
) {
    constructor(
        manga: SManga,
        chapters: List<SChapter>,
        related: List<SManga>? = null,
    ) : this({ manga }, { chapters }, related?.let { list -> suspend { list } })

    constructor(
        manga: SManga,
        chapters: suspend () -> List<SChapter>,
        related: (suspend () -> List<SManga>)? = null,
    ) : this({ manga }, chapters, related)

    @Deprecated("Use the constructor with related instead", level = DeprecationLevel.HIDDEN)
    constructor(manga: SManga, chapters: List<SChapter>) : this({ manga }, { chapters })

    /** tachiyomix 1.6's getter. */
    @Deprecated("Use the suspend API instead", level = DeprecationLevel.HIDDEN)
    @JvmName("getManga")
    fun getMangaLegacy(): SManga = runBlocking { manga() }

    /** tachiyomix 1.6's getter. */
    @Deprecated("Use the suspend API instead", level = DeprecationLevel.HIDDEN)
    @JvmName("getChapters")
    fun getChaptersLegacy(): List<SChapter> = runBlocking { chapters() }
}
