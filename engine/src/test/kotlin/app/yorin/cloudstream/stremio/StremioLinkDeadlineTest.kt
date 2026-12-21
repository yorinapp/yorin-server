package app.yorin.cloudstream.stremio

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** The links deadline with short injected timings: early answers, the full result cached later, shared jobs. */
class StremioLinkDeadlineTest {
    private val mapper = jacksonObjectMapper()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() = scope.cancel()

    /** Emits one link per (delay before it); then waits [tailMs] and returns. */
    private class SlowApi(
        override var mainUrl: String,
        private val steps: List<Long>,
        private val tailMs: Long = 0,
    ) : MainAPI() {
        override var name = "Slow $mainUrl"
        override val supportedTypes = setOf(TvType.TvSeries)
        val calls = AtomicInteger()

        override suspend fun loadLinks(
            data: String,
            isCasting: Boolean,
            subtitleCallback: (SubtitleFile) -> Unit,
            callback: (ExtractorLink) -> Unit,
        ): Boolean {
            calls.incrementAndGet()
            steps.forEachIndexed { i, wait ->
                delay(wait)
                callback(newExtractorLink("Host", "Host $i", "$mainUrl/video/$i.m3u8", ExtractorLinkType.M3U8))
            }
            delay(tailMs)
            return true
        }
    }

    private fun addon(vararg apis: MainAPI, timings: LinkTimings) =
        StremioAddon("Slow", "Slow", 1, null, apis.toList(), linkTimings = timings, linkScope = scope)

    private val id = StremioIds.encode("Slow", "https://other.test/ep/1")

    private fun body(r: AddonResponse): JsonNode = mapper.valueToTree(r.body)

    private fun urls(b: JsonNode) = b["streams"].map { it["url"].asText() }

    @Test
    fun earlyAnswerIsPartialAndTheFullResultIsCachedAfterwards() = runBlocking {
        val api = SlowApi("https://a.test", listOf(20, 900))
        val addon = addon(api, timings = LinkTimings(earlyMs = 200, answerMs = 5_000, hardMs = 10_000))

        val started = System.nanoTime()
        val first = body(addon.streams("series", id))
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("answered at the early rule, took $tookMs ms", tookMs in 150..800)
        assertEquals(listOf("https://a.test/video/0.m3u8"), urls(first))
        assertTrue(first["partial"].asBoolean())

        delay(1_200) // the job finishes and caches everything
        val second = body(addon.streams("series", id))
        assertEquals(listOf("https://a.test/video/0.m3u8", "https://a.test/video/1.m3u8"), urls(second))
        assertFalse(second.has("partial"))
        assertEquals(1, api.calls.get())
    }

    @Test
    fun aJobThatFinishesBeforeTheEarlyRuleAnswersCompleteAtOnce() = runBlocking {
        val api = SlowApi("https://a.test", listOf(10, 10))
        val addon = addon(api, timings = LinkTimings(earlyMs = 2_000, answerMs = 5_000, hardMs = 10_000))
        val b = body(addon.streams("series", id))
        assertEquals(2, b["streams"].size())
        assertFalse(b.has("partial"))
    }

    @Test
    fun hardTimeoutKeepsTheLinksFoundSoFar() = runBlocking {
        val api = SlowApi("https://a.test", listOf(10, 10), tailMs = 60_000)
        val addon = addon(api, timings = LinkTimings(earlyMs = 10_000, answerMs = 20_000, hardMs = 300))
        val r = addon.streams("series", id)
        assertEquals(200, r.status)
        val b = body(r)
        assertEquals(2, b["streams"].size())
        assertFalse(b.has("partial"))
        // Cached: no second loadLinks.
        assertEquals(2, body(addon.streams("series", id))["streams"].size())
        assertEquals(1, api.calls.get())
    }

    @Test
    fun concurrentRequestsJoinOneLoadLinks() = runBlocking {
        val api = SlowApi("https://a.test", listOf(100, 100))
        val addon = addon(api, timings = LinkTimings(earlyMs = 5_000, answerMs = 10_000, hardMs = 10_000))
        val answers = (1..4).map { async(Dispatchers.IO) { body(addon.streams("series", id)) } }.awaitAll()
        answers.forEach { assertEquals(2, it["streams"].size()) }
        assertEquals(1, api.calls.get())
    }

    @Test
    fun emptyAtTheAnswerDeadlineMovesToTheNextCandidate() = runBlocking {
        val stuck = SlowApi("https://stuck.test", emptyList(), tailMs = 60_000)
        val good = SlowApi("https://good.test", listOf(10))
        val addon = addon(stuck, good, timings = LinkTimings(earlyMs = 100, answerMs = 300, hardMs = 60_000))
        val b = body(addon.streams("series", id))
        assertEquals(listOf("https://good.test/video/0.m3u8"), urls(b))
        assertFalse(b.has("partial"))
        assertEquals(1, stuck.calls.get())
        assertEquals(1, good.calls.get())
    }

    @Test
    fun aCancelledRequestLeavesTheSharedJobRunning() = runBlocking {
        val api = SlowApi("https://a.test", listOf(50, 300))
        val addon = addon(api, timings = LinkTimings(earlyMs = 5_000, answerMs = 10_000, hardMs = 10_000))
        val request = launch(Dispatchers.IO) { addon.streams("series", id) }
        delay(100)
        request.cancelAndJoin()
        delay(500)
        val b = body(addon.streams("series", id))
        assertEquals(2, b["streams"].size())
        assertFalse(b.has("partial"))
        assertEquals(1, api.calls.get())
    }
}
