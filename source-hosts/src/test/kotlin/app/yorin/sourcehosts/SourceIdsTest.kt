package app.yorin.sourcehosts

import app.yorin.sourcehosts.ireader.IReaderHost
import app.yorin.sourcehosts.ireader.IReaderNovelSource
import app.yorin.sourcehosts.ireader.MemoryPreferenceStore
import app.yorin.sourcehosts.kotatsu.KotatsuHost
import app.yorin.sourcehosts.shosetsu.ShosetsuHost
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import ireader.core.http.HttpClients
import ireader.core.source.Dependencies
import ireader.core.source.HttpSource
import ireader.core.source.model.ChapterInfo
import ireader.core.source.model.Command
import ireader.core.source.model.FilterList
import ireader.core.source.model.Listing
import ireader.core.source.model.MangaInfo
import ireader.core.source.model.MangasPageInfo
import ireader.core.source.model.Page
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test

/**
 * Source ids of the hosted formats never equal a Mihon (or Tsundoku) source's id for the same site: an IReader
 * extension and a Tsundoku extension for one site, both named "Example Site" in English, once shared an id.
 */
class SourceIdsTest {

    /** An IReader source that keeps IReader's default id (Mihon's formula over "name/lang/versionId"). */
    private class SameSite : HttpSource(Dependencies(HttpClients(HttpClient(OkHttp)), MemoryPreferenceStore())) {
        override val name = "Example Site"
        override val lang = "en"
        override val baseUrl = "https://site.example.test"
        override fun getListings(): List<Listing> = emptyList()
        override fun getFilters(): FilterList = emptyList()
        override suspend fun getMangaList(sort: Listing?, page: Int) = MangasPageInfo(emptyList(), false)
        override suspend fun getMangaList(filters: FilterList, page: Int) = MangasPageInfo(emptyList(), false)
        override suspend fun getMangaDetails(manga: MangaInfo, commands: List<Command<*>>) = manga
        override suspend fun getChapterList(manga: MangaInfo, commands: List<Command<*>>): List<ChapterInfo> = emptyList()
        override suspend fun getPageList(chapter: ChapterInfo, commands: List<Command<*>>): List<Page> = emptyList()
    }

    /** Mihon's `HttpSource.generateId("Example Site", "en", 1)`, pinned (extension-host's MihonSourceIdTest checks Mihon's side). */
    private val mihonId = 7488852940346251351L

    @Test
    fun `an IReader source is namespaced, so it never takes a Mihon source's id for the same site`() {
        val ireader = SameSite()
        // IReader's own id is Mihon's formula: the collision this guards against.
        assertEquals(mihonId, ireader.id)
        val hosted = IReaderNovelSource(ireader)
        assertNotEquals(mihonId, hosted.info.id)
        assertEquals(SourceIds.of(IReaderHost.FORMAT, mihonId.toString()), hosted.info.id)
        assertEquals(3807584056154122578L, hosted.info.id)
        // Saved novels that name the old id still find the source.
        assertEquals(listOf(mihonId), hosted.legacyIds)
    }

    @Test
    fun `the formats' ids differ from each other and from Mihon's for one site`() {
        val ids = listOf(
            mihonId,
            SourceIds.of(KotatsuHost.FORMAT, "Example Site"),
            SourceIds.of(ShosetsuHost.FORMAT, "Example Site"),
            SourceIds.of(IReaderHost.FORMAT, mihonId.toString()),
        )
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(true, ids.all { it >= 0 })
    }
}
