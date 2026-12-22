package app.yorin.cloudstream.server

import app.yorin.cloudstream.admin.AdminApi
import app.yorin.cloudstream.stremio.StremioIds
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RouterTest {
    private val token = "tok-ABC_123"
    private val service = FakeService()
    private val router = Router(token, service, AdminApi(service, "1.2.3", { "http://127.0.0.1:4000/$token" }))
    private val mapper = jacksonObjectMapper()

    private fun get(path: String, query: Map<String, String> = emptyMap()) =
        runBlocking { router.route("GET", path, query, null) }

    private fun send(method: String, path: String, body: String? = null, query: Map<String, String> = emptyMap()) =
        runBlocking { router.route(method, path, query, body) }

    // ---- token ----

    @Test
    fun wrongOrMissingTokenIs404EverywhereAndNothingRuns() {
        for (path in listOf(
            "/status", "/wrong/status", "/$token-x/status", "/${token.dropLast(1)}/status", "/", "",
            "/wrong/addons", "/wrong/x/FakeProvider/manifest.json", "/wrong/repos",
        )) {
            assertEquals(path, 404, get(path).status)
        }
        assertEquals(404, send("POST", "/wrong/repos", """{"url":"https://r.test/repo.json"}""").status)
        assertEquals(404, send("DELETE", "/wrong/extensions/FakeProvider").status)
        assertTrue(service.calls.isEmpty())
    }

    @Test
    fun rightTokenReachesTheApi() {
        assertEquals(200, get("/$token/status").status)
    }

    @Test
    fun unknownPathsUnderTheTokenAre404() {
        assertEquals(404, get("/$token/nothing").status)
        assertEquals(404, get("/$token/status/more").status)
        assertEquals(404, get("/$token/x/Unknown/manifest.json").status)
        assertEquals(404, get("/$token/x/FakeProvider/unknown.json").status)
    }

    // ---- admin API ----

    @Test
    fun status() {
        val r = get("/$token/status")
        assertEquals("""{"apiVersion":1,"versionName":"1.2.3"}""", r.body)
        assertTrue(r.contentType.startsWith("application/json"))
    }

    @Test
    fun getReposReturnsRepositoriesWithExtensions() {
        val r = get("/$token/repos")
        val repo = mapper.readTree(r.body)[0]
        assertEquals("https://r.test/repo.json", repo["url"].asText())
        val ext = repo["extensions"][0]
        assertEquals("FakeProvider", ext["internalName"].asText())
        assertTrue(ext["installedVersion"].isNull)
        assertEquals(false, ext["hasSettings"].asBoolean())
        assertTrue(ext["error"].isNull)
        assertEquals(listOf("Movie"), ext["tvTypes"].map { it.asText() })
        assertEquals(
            setOf("internalName", "name", "version", "installedVersion", "tvTypes", "language", "iconUrl", "description", "status", "hasSettings", "error", "useForOtherTitles"),
            ext.fieldNames().asSequence().toSet(),
        )
        assertEquals(setOf("url", "name", "description", "extensions"), repo.fieldNames().asSequence().toSet())
        assertEquals("repos refresh=false", service.calls.single())
    }

    @Test
    fun refreshQueryIsPassedOn() {
        get("/$token/repos", mapOf("refresh" to "1"))
        assertEquals("repos refresh=true", service.calls.single())
    }

    @Test
    fun postReposAddsAndReturnsTheRepo() {
        val r = send("POST", "/$token/repos", """{"url":"https://r.test/repo.json"}""")
        assertEquals(200, r.status)
        assertEquals("Repo", mapper.readTree(r.body)["name"].asText())
        assertEquals("addRepo https://r.test/repo.json", service.calls.single())
    }

    @Test
    fun postReposWithANonCloudStreamRepoIs400WithAnErrorMessage() {
        val r = send("POST", "/$token/repos", """{"url":"https://bad.test/repo.json"}""")
        assertEquals(400, r.status)
        assertTrue(mapper.readTree(r.body)["error"].asText().contains("CloudStream"))
    }

    @Test
    fun postReposWithABadBodyIs400() {
        assertEquals(400, send("POST", "/$token/repos", "not json").status)
        assertEquals(400, send("POST", "/$token/repos", "{}").status)
        assertEquals(400, send("POST", "/$token/repos", null).status)
        assertEquals(400, send("POST", "/$token/repos", """{"url":5}""").status)
        assertTrue(service.calls.isEmpty())
    }

    @Test
    fun deleteReposTakesTheUrlFromTheQuery() {
        assertEquals(200, send("DELETE", "/$token/repos", query = mapOf("url" to "https://known.test/repo.json")).status)
        assertEquals(404, send("DELETE", "/$token/repos", query = mapOf("url" to "https://other.test/repo.json")).status)
        assertEquals(400, send("DELETE", "/$token/repos").status)
    }

    @Test
    fun installAndUpdateReturnTheExtension() {
        val body = """{"repoUrl":"https://r.test/repo.json","internalName":"FakeProvider"}"""
        val install = send("POST", "/$token/extensions/install", body)
        assertEquals(200, install.status)
        assertEquals(2, mapper.readTree(install.body)["installedVersion"].asInt())
        assertEquals(200, send("POST", "/$token/extensions/update", body).status)
        assertEquals(listOf("install https://r.test/repo.json FakeProvider", "update https://r.test/repo.json FakeProvider"), service.calls)
    }

    @Test
    fun installErrorsKeepTheirStatus() {
        val r = send("POST", "/$token/extensions/install", """{"repoUrl":"https://r.test/repo.json","internalName":"Missing"}""")
        assertEquals(404, r.status)
        assertEquals(400, send("POST", "/$token/extensions/install", """{"repoUrl":"x"}""").status)
        assertEquals(405, get("/$token/extensions/install").status)
    }

    @Test
    fun deleteExtension() {
        assertEquals(200, send("DELETE", "/$token/extensions/FakeProvider").status)
        assertEquals(404, send("DELETE", "/$token/extensions/Other").status)
        assertEquals(405, get("/$token/extensions/FakeProvider").status)
    }

    @Test
    fun addonsListsManifestUrlsUnderTheToken() {
        val list = mapper.readTree(get("/$token/addons").body)
        assertEquals(1, list.size())
        assertEquals("FakeProvider", list[0]["internalName"].asText())
        assertEquals("Fake Site", list[0]["name"].asText())
        assertEquals("http://127.0.0.1:4000/$token/x/FakeProvider/manifest.json", list[0]["manifestUrl"].asText())
        assertEquals(setOf("internalName", "name", "manifestUrl"), list[0].fieldNames().asSequence().toSet())
    }

    // ---- Stremio routes ----

    @Test
    fun manifestRoute() {
        val m = mapper.readTree(get("/$token/x/FakeProvider/manifest.json").body)
        assertEquals("Fake Site", m["name"].asText())
    }

    @Test
    fun catalogRouteWithAndWithoutExtraSegment() {
        val plain = mapper.readTree(get("/$token/x/FakeProvider/catalog/movie/a0r0.json").body)
        assertEquals(2, plain["metas"].size())
        val paged = mapper.readTree(get("/$token/x/FakeProvider/catalog/movie/a0r0/skip=2.json").body)
        assertEquals("New movie 2a", paged["metas"][0]["name"].asText())
        val search = mapper.readTree(get("/$token/x/FakeProvider/catalog/movie/a0s/search=red lamp.json").body)
        assertEquals("Found red lamp 1", search["metas"][0]["name"].asText())
        val viaQuery = mapper.readTree(get("/$token/x/FakeProvider/catalog/movie/a0s.json", mapOf("search" to "blue")).body)
        assertEquals("Found blue 1", viaQuery["metas"][0]["name"].asText())
    }

    @Test
    fun metaStreamAndSubtitlesRoutes() {
        val episode = StremioIds.encode("FakeProvider", "https://fake.test/ep/1")
        val meta = mapper.readTree(get("/$token/x/FakeProvider/meta/series/${StremioIds.encode("FakeProvider", "https://fake.test/series/q")}.json").body)
        assertEquals(3, meta["meta"]["videos"].size())
        val streams = mapper.readTree(get("/$token/x/FakeProvider/stream/series/$episode.json").body)
        assertEquals(2, streams["streams"].size())
        val subs = mapper.readTree(get("/$token/x/FakeProvider/subtitles/series/$episode.json").body)
        assertEquals(2, subs["subtitles"].size())
        // Stremio may append extras to subtitle requests.
        val withExtra = mapper.readTree(get("/$token/x/FakeProvider/subtitles/series/$episode/videoHash=abc&videoSize=1.json").body)
        assertEquals(2, withExtra["subtitles"].size())
    }

    @Test
    fun addonRoutesOnlyAnswerGet() {
        assertEquals(405, send("POST", "/$token/x/FakeProvider/manifest.json").status)
    }

    @Test
    fun searchTextWithAmpersandSurvivesExtraParsing() {
        val extra = Router.parseExtra("search=tom & jerry&skip=20", emptyMap())
        assertEquals("tom & jerry", extra["search"])
        assertEquals("20", extra["skip"])
    }
}
