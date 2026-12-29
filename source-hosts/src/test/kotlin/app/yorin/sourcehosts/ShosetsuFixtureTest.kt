package app.yorin.sourcehosts

import app.yorin.sourcehosts.shosetsu.ShosetsuHost
import app.yorin.sourcehosts.shosetsu.ShosetsuRepoParser
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

class ShosetsuFixtureTest {
    private val dir = fixtureDir("shosetsu")
    private val cases = readCases("shosetsu")
    private val http = FixtureHttp(dir, cases.array("routes"))
    private val libraries: (
        String,
    ) -> String? = { name -> dir.resolve("repo/lib/$name.lua").takeIf { it.isFile }?.readText() }

    @Test
    fun repoIndex() {
        val index = cases.getValue("repoIndex").jsonObject
        val repo = ShosetsuRepoParser.parse(index.string("url"), dir.resolve(index.string("file")).readText())
        assertJson("repo", cases.getValue("repo"), fixtureJson.encodeToJsonElement(repo))
    }

    @Test
    fun loaderCases() {
        for (case in cases.array("loader").map { it.jsonObject }) {
            val result = ShosetsuHost.load(
                dir.resolve(case.string("script")).readText(),
                http.client,
                libraries,
                case.string("lang"),
            )
            val actual = buildJsonObject {
                result.source?.let { put("source", fixtureJson.encodeToJsonElement(it.info)) }
                result.notLoaded?.let { put("notLoaded", fixtureJson.encodeToJsonElement(it)) }
            }
            assertJson(case.string("name"), case.getValue("expect"), actual)
        }
    }

    @Test
    fun cases() = runTest {
        val source = ShosetsuHost.load(dir.resolve(cases.string("source")).readText(), http.client, libraries).source!!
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

/** `text` results compare with whitespace between tags removed (HTML serialisers differ in line breaks). */
fun normaliseText(call: String, value: JsonElement): JsonElement =
    if (call == "text" && value is JsonPrimitive &&
        value.isString
    ) {
        JsonPrimitive(value.content.replace(Regex(">\\s+<"), "><").trim())
    } else {
        value
    }
