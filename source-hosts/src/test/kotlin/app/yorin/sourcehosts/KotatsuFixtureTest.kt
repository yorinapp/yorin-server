package app.yorin.sourcehosts

import app.yorin.sourcehosts.kotatsu.KotatsuEnvironment
import app.yorin.sourcehosts.kotatsu.KotatsuHost
import app.yorin.tests.kotatsu.ExampleComicsParser
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import java.io.File
import java.util.Locale

class KotatsuFixtureTest {
    private val cases = readCases("kotatsu")
    private val http = FixtureHttp(fixtureDir("kotatsu"), cases.array("routes"))
    private val environment = cases.getValue("environment").jsonObject.let { env ->
        KotatsuEnvironment(
            httpClient = http.client,
            userAgent = env.string("userAgent"),
            locales = env.array("locales").map { Locale.forLanguageTag(it.jsonPrimitive.content) },
        )
    }

    private fun jar(kind: String): File {
        val parser = classesRoot(ExampleComicsParser::class.java) to "app/yorin/tests/kotatsu"
        return when (kind) {
            "parser" -> buildJar("kotatsu-parser", parser)
            "parserAndApi" -> buildJar(
                "kotatsu-library",
                parser,
                classesRoot(MangaLoaderContext::class.java) to "org/koitharu/kotatsu/parsers",
            )
            else -> error("unknown jar $kind")
        }
    }

    @Test
    fun loaderCases() {
        for (case in cases.array("loader").map { it.jsonObject }) {
            val file = jar(case.string("jar"))
            val result = KotatsuHost.loadJar(file, environment)
            val expect = case.getValue("expect").jsonObject
            val actual = buildJsonObject {
                put("bringsOwnApi", KotatsuHost.bringsOwnApi(file))
                put("sources", fixtureJson.encodeToJsonElement(result.sources.map { it.info }))
                put("notLoaded", fixtureJson.encodeToJsonElement(result.notLoaded))
            }
            assertJson(case.string("name"), expect, actual)
            if (case.string("jar") == "parserAndApi") {
                // The parser ran on the JAR's own API, not the host's copy.
                val parserClass = Class.forName(
                    "app.yorin.tests.kotatsu.ExampleComicsParser",
                    false,
                    result.sources.single().javaClass.classLoader,
                )
                val api = parserClass.interfaces.single { it.simpleName == "MangaParser" }
                check(api.classLoader === parserClass.classLoader) { "the parser linked against the host's API" }
                check(result.sources.single().javaClass.classLoader !== KotatsuHost::class.java.classLoader) {
                    "bridge was not defined in the JAR's loader"
                }
            }
        }
    }

    @Test
    fun cases() = runTest {
        val source = KotatsuHost.loadJar(jar("parser"), environment).sources.single()
        http.takeUrls()
        FixtureCalls.run(cases.array("cases"), http) { call, args ->
            when (call) {
                "popular" -> fixtureJson.encodeToJsonElement(source.popular(args.getValue("page").jsonPrimitive.int))
                "latest" -> fixtureJson.encodeToJsonElement(source.latest(args.getValue("page").jsonPrimitive.int))
                "search" -> fixtureJson.encodeToJsonElement(
                    source.search(args.string("query"), args.getValue("page").jsonPrimitive.int),
                )
                "details" -> fixtureJson.encodeToJsonElement(
                    source.details(fixtureJson.decodeFromJsonElement(args.getValue("manga"))),
                )
                "chapters" -> fixtureJson.encodeToJsonElement(
                    source.chapters(fixtureJson.decodeFromJsonElement(args.getValue("manga"))),
                )
                "pages" -> fixtureJson.encodeToJsonElement(
                    source.pages(fixtureJson.decodeFromJsonElement(args.getValue("chapter"))),
                )
                "imageUrl" -> JsonPrimitive(source.imageUrl(fixtureJson.decodeFromJsonElement(args.getValue("page"))))
                else -> error("unknown call $call")
            }
        }
    }
}
