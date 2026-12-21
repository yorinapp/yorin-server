package app.yorin.cloudstream.stremio

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StremioAddonTest {
    private val mapper = jacksonObjectMapper()
    private val api = FakeApi()
    private val addon = StremioAddon("FakeProvider", "Fake Site", 3, "About it", listOf(api))

    private fun json(value: Any?): JsonNode = mapper.valueToTree(value)
    private fun body(r: AddonResponse): JsonNode = json(r.body)

    // ---- manifest ----

    @Test
    fun manifestDeclaresResourcesTypesPrefixAndCatalogs() {
        val m = json(addon.manifest())
        assertEquals("app.yorin.cloudstream.FakeProvider", m["id"].asText())
        assertEquals("3.0.0", m["version"].asText())
        assertEquals("Fake Site", m["name"].asText())
        assertEquals("About it", m["description"].asText())
        assertEquals(listOf("catalog", "meta", "stream", "subtitles"), m["resources"].map { it.asText() })
        assertEquals(listOf("cs3:FakeProvider:"), m["idPrefixes"].map { it.asText() })
        assertEquals(setOf("movie", "series"), m["types"].map { it.asText() }.toSet())

        val catalogs = m["catalogs"].toList()
        // Two rows and a search, each for movie and series.
        assertEquals(6, catalogs.size)
        val newMovie = catalogs.first { it["id"].asText() == "a0r0" && it["type"].asText() == "movie" }
        assertEquals("New", newMovie["name"].asText())
        assertEquals("skip", newMovie["extra"][0]["name"].asText())
        val search = catalogs.first { it["id"].asText() == "a0s" && it["type"].asText() == "series" }
        assertEquals("search", search["extra"][0]["name"].asText())
        assertTrue(search["extra"][0]["isRequired"].asBoolean())
    }

    @Test
    fun apiWithoutMainPageHasOnlySearchCatalogs() {
        val noHome = object : com.lagradost.cloudstream3.MainAPI() {
            override var name = "Search only"
            override var mainUrl = "https://s.test"
            override val hasMainPage = false
            override val supportedTypes = setOf(com.lagradost.cloudstream3.TvType.Movie)
        }
        val m = json(StremioAddon("S", "S", 1, null, listOf(noHome)).manifest())
        assertEquals(listOf("a0s"), m["catalogs"].map { it["id"].asText() })
        assertTrue(m["description"].asText().contains("S"))
    }

    // ---- catalog ----

    @Test
    fun rowCatalogMapsItemsOfTheRequestedType() = runBlocking {
        val r = addon.catalog("movie", "a0r0", emptyMap())
        assertEquals(200, r.status)
        val metas = body(r)["metas"].toList()
        assertEquals(2, metas.size)
        assertEquals("New movie 1a", metas[0]["name"].asText())
        assertEquals("movie", metas[0]["type"].asText())
        assertEquals("https://fake.test/p/1.jpg", metas[0]["poster"].asText())
        assertEquals("https://fake.test/movie/New-1-a", StremioIds.decode("FakeProvider", metas[0]["id"].asText()))
        assertEquals(listOf("New" to 1), api.mainPageCalls)

        val series = body(addon.catalog("series", "a0r1", emptyMap()))["metas"].toList()
        assertEquals(1, series.size)
        assertEquals("series", series[0]["type"].asText())
    }

    @Test
    fun skipBecomesAPageNumberFromTheFirstPageSize() = runBlocking {
        addon.catalog("movie", "a0r0", mapOf("skip" to "0"))
        val second = body(addon.catalog("movie", "a0r0", mapOf("skip" to "2")))["metas"].toList()
        assertEquals("New movie 2a", second[0]["name"].asText())
        val third = body(addon.catalog("movie", "a0r0", mapOf("skip" to "4")))["metas"].toList()
        assertEquals("New movie 3a", third[0]["name"].asText())
        assertEquals(listOf("New" to 1, "New" to 2, "New" to 3), api.mainPageCalls)
    }

    @Test
    fun skipWithoutAFirstPageFetchesItToLearnThePageSize() = runBlocking {
        val second = body(addon.catalog("movie", "a0r1", mapOf("skip" to "2")))["metas"].toList()
        assertEquals("Popular movie 2a", second[0]["name"].asText())
        assertEquals(listOf("Popular" to 1, "Popular" to 2), api.mainPageCalls)
    }

    @Test
    fun searchCatalogUsesTheSearchExtraAndPages() = runBlocking {
        val first = body(addon.catalog("movie", "a0s", mapOf("search" to "lamp")))["metas"].toList()
        assertEquals("Found lamp 1", first[0]["name"].asText())
        val second = body(addon.catalog("movie", "a0s", mapOf("search" to "lamp", "skip" to "1")))["metas"].toList()
        assertEquals("Found lamp 2", second[0]["name"].asText())
        assertEquals(listOf("lamp" to 1, "lamp" to 2), api.searchCalls)
    }

    @Test
    fun searchCatalogWithoutQueryIsEmpty() = runBlocking {
        assertEquals(0, body(addon.catalog("movie", "a0s", emptyMap()))["metas"].size())
        assertTrue(api.searchCalls.isEmpty())
    }

    @Test
    fun unknownCatalogIs404() = runBlocking {
        assertEquals(404, addon.catalog("movie", "nope", emptyMap()).status)
        assertEquals(404, addon.catalog("movie", "a5r0", emptyMap()).status)
    }

    @Test
    fun providerThatDoesNotImplementSearchGivesAnEmptyCatalog() = runBlocking {
        val lazy = object : com.lagradost.cloudstream3.MainAPI() {
            override var name = "Lazy"
            override var mainUrl = "https://lazy.test"
            override val supportedTypes = setOf(com.lagradost.cloudstream3.TvType.Movie)
        }
        val r = StremioAddon("Lazy", "Lazy", 1, null, listOf(lazy)).catalog("movie", "a0s", mapOf("search" to "x"))
        assertEquals(200, r.status)
        assertEquals(0, body(r)["metas"].size())
    }

    // ---- meta ----

    @Test
    fun seriesMetaHasVideosWithEpisodeDataIds() = runBlocking {
        val id = StremioIds.encode("FakeProvider", "https://fake.test/series/x")
        val r = addon.meta("series", id)
        assertEquals(200, r.status)
        val meta = body(r)["meta"]
        assertEquals(id, meta["id"].asText())
        assertEquals("series", meta["type"].asText())
        assertEquals("The Series", meta["name"].asText())
        assertEquals("A plot", meta["description"].asText())
        assertEquals("2020", meta["releaseInfo"].asText())
        assertEquals("Drama", meta["genres"][0].asText())
        assertEquals("https://fake.test/bg.jpg", meta["background"].asText())

        val videos = meta["videos"].toList()
        assertEquals(3, videos.size)
        assertEquals("Pilot", videos[0]["title"].asText())
        assertEquals(1, videos[0]["season"].asInt())
        assertEquals(1, videos[0]["episode"].asInt())
        assertEquals("2023-11-14T22:13:20Z", videos[0]["released"].asText())
        assertEquals("First", videos[0]["overview"].asText())
        assertEquals("https://fake.test/ep/1", StremioIds.decode("FakeProvider", videos[0]["id"].asText()))
        // Missing episode numbers and names fall back to the position.
        assertEquals(3, videos[2]["episode"].asInt())
        assertEquals(2, videos[2]["season"].asInt())
        assertEquals("Episode 3", videos[2]["title"].asText())
    }

    @Test
    fun movieMetaHasNoVideos() = runBlocking {
        val meta = body(addon.meta("movie", StremioIds.encode("FakeProvider", "https://fake.test/movie/x")))["meta"]
        assertEquals("movie", meta["type"].asText())
        assertEquals("98 min", meta["runtime"].asText())
        assertFalse(meta.has("videos"))
    }

    @Test
    fun metaCarriesImdbAndTmdbIdsWhenTheExtensionGivesThem() = runBlocking {
        val r = api.newMovieLoadResponse("The Movie", "https://fake.test/movie/x", TvType.Movie, "data") {
            with(LoadResponse) {
                addImdbId("tt0111161")
                addTMDbId("278")
            }
        }
        val meta = json(addon.metaOf("cs3:x", r))
        assertEquals("tt0111161", meta["imdb_id"].asText())
        assertEquals(278, meta["moviedb_id"].asInt())
        assertTrue(meta["moviedb_id"].isInt)
    }

    @Test
    fun metaReadsPlainSyncDataKeysAndAnImdbUrl() = runBlocking {
        val series = api.newTvSeriesLoadResponse("The Series", "https://fake.test/series/x", TvType.TvSeries, emptyList()) {
            syncData["imdb"] = "https://www.imdb.com/title/tt0903747/"
            syncData["tmdb"] = "1396"
        }
        val meta = json(addon.metaOf("cs3:y", series))
        assertEquals("tt0903747", meta["imdb_id"].asText())
        assertEquals(1396, meta["moviedb_id"].asInt())
    }

    @Test
    fun metaWithoutIdsHasNoImdbOrTmdbFields() = runBlocking {
        val meta = body(addon.meta("movie", StremioIds.encode("FakeProvider", "https://fake.test/movie/x")))["meta"]
        assertFalse(meta.has("imdb_id"))
        assertFalse(meta.has("moviedb_id"))
        val junk = api.newMovieLoadResponse("The Movie", "https://fake.test/movie/x", TvType.Movie, "data") {
            syncData["imdb"] = "not an id"
            syncData["tmdb"] = "tv/abc"
        }
        val junkMeta = json(addon.metaOf("cs3:z", junk))
        assertFalse(junkMeta.has("imdb_id"))
        assertFalse(junkMeta.has("moviedb_id"))
    }

    @Test
    fun metaIsCachedBriefly() = runBlocking {
        val id = StremioIds.encode("FakeProvider", "https://fake.test/movie/x")
        addon.meta("movie", id)
        addon.meta("movie", id)
        assertEquals(1, api.loadCalls)
    }

    @Test
    fun unknownTitleGivesNullMetaAndForeignIdsAre404() = runBlocking {
        val missing = addon.meta("movie", StremioIds.encode("FakeProvider", "https://fake.test/missing"))
        assertEquals(200, missing.status)
        assertNull(body(missing)["meta"].takeUnless { it.isNull })
        assertEquals(404, addon.meta("movie", "tt0111161").status)
        assertEquals(404, addon.meta("movie", StremioIds.encode("Other", "x")).status)
    }

    // ---- streams ----

    @Test
    fun movieStreamLoadsThenUsesTheDataUrl() = runBlocking {
        val id = StremioIds.encode("FakeProvider", "https://fake.test/movie/abc")
        val streams = body(addon.streams("movie", id))["streams"].toList()
        assertEquals(2, streams.size) // the duplicate url is dropped

        val hd = streams[0]
        assertEquals("Fake Host 1080p", hd["name"].asText())
        assertEquals("https://fake.test/video/1080.m3u8", hd["url"].asText())
        assertTrue(hd["behaviorHints"]["notWebReady"].asBoolean())
        val headers = hd["behaviorHints"]["proxyHeaders"]["request"]
        assertEquals("TestAgent", headers["User-Agent"].asText())
        assertEquals("https://fake.test/", headers["Referer"].asText())

        val sd = streams[1]
        assertEquals("Fake Host 480p", sd["name"].asText())
        assertFalse(sd.has("behaviorHints"))
    }

    @Test
    fun seriesStreamUsesTheEpisodeDataDirectlyWithoutLoading() = runBlocking {
        val id = StremioIds.encode("FakeProvider", "https://fake.test/ep/1")
        val r = addon.streams("series", id)
        assertEquals(2, body(r)["streams"].size())
        assertEquals(0, api.loadCalls)
        assertEquals(1, api.linkCalls)
    }

    @Test
    fun streamsAndSubtitlesShareOneLoadLinksCall() = runBlocking {
        val id = StremioIds.encode("FakeProvider", "https://fake.test/ep/1")
        addon.streams("series", id)
        val subs = body(addon.subtitles("series", id))["subtitles"].toList()
        assertEquals(1, api.linkCalls)
        assertEquals(2, subs.size)
        assertEquals("eng", subs[0]["lang"].asText())
        assertEquals("https://fake.test/sub/en.vtt", subs[0]["url"].asText())
        assertTrue(subs[1]["lang"].asText().isNotBlank())
    }

    @Test
    fun torrentLoadGivesAnInfoHashStream() = runBlocking {
        val id = StremioIds.encode("FakeProvider", "https://fake.test/torrent/1")
        val s = body(addon.streams("movie", id))["streams"][0]
        assertEquals("abcdef0123456789", s["infoHash"].asText())
        assertEquals("tracker:udp://tracker.test:80", s["sources"][0].asText())
    }

    @Test
    fun providerFailureIs502WithAMessageAndNoLinksIsEmpty() = runBlocking {
        val failing = addon.streams("series", StremioIds.encode("FakeProvider", "https://fake.test/fail"))
        assertEquals(502, failing.status)
        assertEquals("site is down", body(failing)["error"].asText())

        val none = addon.streams("series", StremioIds.encode("FakeProvider", "https://fake.test/nothing"))
        assertEquals(200, none.status)
        assertEquals(0, body(none)["streams"].size())
    }

    @Test
    fun streamOfMapsQualityHeadersAndMagnets() {
        val link = runBlocking {
            com.lagradost.cloudstream3.utils.newExtractorLink("Src", "Name", "https://h.test/v.mp4", ExtractorLinkTypeVideo) { quality = 720 }
        }
        val s = json(addon.streamOf(link))
        assertEquals("Name 720p", s["name"].asText())
        assertEquals("Src", s["description"].asText())
        assertFalse(s.has("behaviorHints"))

        val named = runBlocking {
            com.lagradost.cloudstream3.utils.newExtractorLink("Src", "Name 1080p", "https://h.test/v.mp4", ExtractorLinkTypeVideo) { quality = 1080 }
        }
        assertEquals("Name 1080p", json(addon.streamOf(named))["name"].asText())

        val unknown = runBlocking {
            com.lagradost.cloudstream3.utils.newExtractorLink("Src", "Src", "https://h.test/v.mp4", ExtractorLinkTypeVideo)
        }
        assertEquals("Src", json(addon.streamOf(unknown))["name"].asText())
        assertNotNull(addon.streamOf(unknown))
    }

    private companion object {
        val ExtractorLinkTypeVideo = com.lagradost.cloudstream3.utils.ExtractorLinkType.VIDEO
    }

    // ---- several providers in one extension ----

    @Test
    fun severalProvidersGetPrefixedCatalogsAndTheMatchingProviderLoads() = runBlocking {
        val a = FakeApi("Site A", "https://a.test")
        val b = FakeApi("Site B", "https://b.test")
        val multi = StremioAddon("Multi", "Multi", 1, null, listOf(a, b))
        val names = json(multi.manifest())["catalogs"].map { it["name"].asText() }
        assertTrue(names.contains("Site B - New"))

        multi.meta("movie", StremioIds.encode("Multi", "https://b.test/movie/x"))
        assertEquals(0, a.loadCalls)
        assertEquals(1, b.loadCalls)

        val cat = body(multi.catalog("movie", "a1r0", emptyMap()))["metas"].toList()
        assertEquals("New movie 1a", cat[0]["name"].asText())
        assertEquals(1, b.mainPageCalls.size)
        assertEquals(0, a.mainPageCalls.size)
    }
}
