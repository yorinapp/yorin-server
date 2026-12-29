// Yorin's own example Tsundoku-style extension, for the extension host's tests only (yorinapp/yorin
// contracts/fixtures/sources/tsundoku/example-extension.json): Mihon sources that add `isNovelSource` and
// `fetchPageText`. The made-up *.example.test sites are answered by the tests; it is not, and does not imitate, any
// real extension.
package app.yorin.tests.extension.en.examplenovels

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource

/** Listed under Novels: `isNovelSource` and `fetchPageText`. */
class ExampleNovels : HttpSource() {
    override val id = 4718291300457123401L
    override val name = "Example Novels"
    override val lang = "en"
    override val baseUrl = "https://novels.example.test"
    override val supportsLatest = false

    val isNovelSource: Boolean get() = true

    override suspend fun getPopularManga(page: Int) = MangasPage(
        listOf(SManga.create().apply { url = "/novel/example-gate"; title = "The Example Gate" }),
        false,
    )

    override suspend fun getMangaUpdate(manga: SManga, chapters: List<SChapter>, fetchDetails: Boolean, fetchChapters: Boolean) =
        SMangaUpdate(
            manga,
            if (!fetchChapters) chapters else listOf(2, 1).map { n ->
                SChapter.create().apply { url = "/novel/example-gate/$n"; name = "Chapter $n"; chapter_number = n.toFloat() }
            },
        )

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(
        Page(0, if (chapter.url.endsWith("/2")) "$baseUrl${chapter.url}.txt" else "$baseUrl${chapter.url}"),
    )

    suspend fun fetchPageText(page: Page): String = client.newCall(GET(page.url, headers)).awaitSuccess().use { it.body.string() }
}

/** `isNovelSource` false: a manga source as before, even with `fetchPageText`. */
class ExampleComics : HttpSource() {
    override val id = 4718291300457123402L
    override val name = "Example Comics"
    override val lang = "en"
    override val baseUrl = "https://comics.example.test"
    override val supportsLatest = false

    val isNovelSource: Boolean get() = false

    @Suppress("unused")
    suspend fun fetchPageText(page: Page): String = ""
}

/** No `isNovelSource` at all: a plain Mihon source. */
class ExamplePlain : HttpSource() {
    override val id = 4718291300457123403L
    override val name = "Example Plain"
    override val lang = "en"
    override val baseUrl = "https://plain.example.test"
    override val supportsLatest = false
}

/** `isNovelSource` true without `fetchPageText`: not loaded, said in words. */
class ExampleBroken : HttpSource() {
    override val id = 4718291300457123404L
    override val name = "Example Broken"
    override val lang = "en"
    override val baseUrl = "https://broken.example.test"
    override val supportsLatest = false

    val isNovelSource: Boolean get() = true
}
