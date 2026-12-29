package app.yorin.sourcehosts

import app.yorin.sourcehosts.ireader.IReaderEnvironment
import app.yorin.sourcehosts.ireader.IReaderHost
import app.yorin.tests.ireader.ExampleIReaderNovels
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

class IReaderFixtureTest {
    private val dir = fixtureDir("ireader")
    private val cases = readCases("ireader")
    private val http = FixtureHttp(dir, cases.array("routes"))
    private val classes = fixtureJson.parseToJsonElement(dir.resolve("example-extension.json").readText())
        .jsonObject.array("sourceClasses").map { it.jsonPrimitive.content }

    private fun load() = IReaderHost.loadJar(
        buildJar("ireader-extension", classesRoot(ExampleIReaderNovels::class.java) to "app/yorin/tests/ireader"),
        classes,
        IReaderEnvironment(http.client),
    )

    @Test
    fun loader() {
        val result = load()
        val actual = buildJsonObject {
            put("sources", fixtureJson.encodeToJsonElement(result.sources.map { it.info }))
            put("notLoaded", fixtureJson.encodeToJsonElement(result.notLoaded))
        }
        assertJson("loader", cases.getValue("loader").jsonObject.getValue("expect"), actual)
    }

    @Test
    fun cases() = runTest {
        val source = load().sources.single()
        FixtureCalls.run(cases.array("cases"), http, normalise = ::normaliseText) { call, args ->
            when (call) {
                "popular" -> fixtureJson.encodeToJsonElement(source.popular(args.getValue("page").jsonPrimitive.int))
                "search" -> fixtureJson.encodeToJsonElement(
                    source.search(args.string("query"), args.getValue("page").jsonPrimitive.int),
                )
                "details" -> fixtureJson.encodeToJsonElement(source.details(args.string("path")))
                "text" -> JsonPrimitive(source.chapterText(args.string("path")))
                else -> error("unknown call $call")
            }
        }
    }
}
