package app.yorin.extensionhost

import app.yorin.sourcehosts.SourceIds
import app.yorin.tests.ireader.ExampleIReaderNovels
import app.yorin.tests.kotatsu.ExampleComicsParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/**
 * Step 4 of yorinapp/yorin docs/sources-everywhere.md through the host's `call`, with the shared fixtures
 * (contracts/fixtures/sources/{tsundoku,kotatsu,shosetsu,ireader}, copied into source-hosts/src/test/fixtures): Tsundoku
 * novel sources, Kotatsu parser files, Shosetsu repositories and IReader extensions, the cookie and user agent calls,
 * and the `http` part of an error. Every site is made up and answered by [FixtureHttp]; nothing leaves the machine.
 */
class NovelHostsTest {

    /** Answers registered addresses (HTML and files of the fixtures), 404 for the rest; keeps the requests. */
    class FixtureHttp : HostHttp {
        class Answer(val code: Int, val body: ByteArray, val headers: List<Pair<String, String>> = emptyList())

        val answers = HashMap<String, Answer>()
        val requests = ArrayList<HostRequest>()

        fun put(url: String, body: ByteArray, code: Int = 200, headers: List<Pair<String, String>> = listOf("Content-Type" to "text/html; charset=utf-8")) {
            answers[url] = Answer(code, body, headers)
        }

        override fun execute(request: HostRequest): HostResponse {
            synchronized(requests) { requests += request }
            val answer = answers[request.url] ?: Answer(404, "no route".toByteArray(), listOf("Content-Type" to "text/plain"))
            return HostResponse(answer.code, if (answer.code == 200) "OK" else "Error", answer.headers, answer.body)
        }
    }

    private val http = FixtureHttp()

    private fun host(dir: File = Files.createTempDirectory("novel-host").toFile(), userAgent: String = HostInfo.DEFAULT_USER_AGENT) =
        ExtensionHost(dir, http, userAgent = userAgent)

    private fun ExtensionHost.ok(method: String, args: JsonObject = JsonObject(emptyMap())): JsonElement {
        val answer = Json.parseToJsonElement(call(method, args.toString())).jsonObject
        answer["error"]?.let { throw AssertionError("$method: $it") }
        return answer.getValue("result")
    }

    private fun ExtensionHost.error(method: String, args: JsonObject): JsonObject {
        val answer = Json.parseToJsonElement(call(method, args.toString())).jsonObject
        return answer["error"]?.jsonObject ?: throw AssertionError("$method answered ${answer["result"]}")
    }

    private fun JsonElement.str(key: String) = jsonObject[key]!!.jsonPrimitive.content

    private fun serve(format: String, routes: JsonArray) {
        for (route in routes) {
            val o = route.jsonObject
            http.put(o.str("url"), fixtures.resolve("$format/${o.str("file")}").readBytes())
        }
    }

    private fun cases(format: String, file: String = "cases.json") =
        Json.parseToJsonElement(fixtures.resolve("$format/$file").readText()).jsonObject

    // ---- Tsundoku ----

    @Test
    fun `Tsundoku novel sources are flagged, the broken one is left out, pageText reads their text`() {
        val cases = cases("tsundoku")
        val extension = Json.parseToJsonElement(fixtures.resolve("tsundoku/example-extension.json").readText()).jsonObject
        val novels = extension["sources"]!!.jsonArray.first().jsonObject
        for ((url, file) in novels["pageText"]!!.jsonObject) {
            http.put(url, fixtures.resolve("tsundoku/${file.jsonPrimitive.content}").readBytes())
        }
        http.put("https://repo.example.test/apk/novels.apk", novelsApk.readBytes(), headers = listOf("Content-Type" to "application/vnd.android.package-archive"))
        val host = host()
        val installed = host.ok("install", buildJsonObject {
            put("apkUrl", "https://repo.example.test/apk/novels.apk")
            put("signingKeys", buildJsonArray { add(JsonPrimitive(signer.fingerprint)) })
        }).jsonObject
        assertEquals(extension["package"]!!.str("pkg"), installed.str("pkgName"))

        val sources = host.ok("sources").jsonArray.associateBy { it.str("id") }
        for (case in cases["loaderCases"]!!.jsonArray.map { it.jsonObject }) {
            val expect = case["expect"]!!.jsonObject
            when (expect["route"]?.jsonPrimitive?.content) {
                "novels" -> assertEquals(case.str("name"), true, sources[expect.str("sourceId")]!!.jsonObject["novel"]?.jsonPrimitive?.boolean)
                "manga" -> assertNull(case.str("name"), sources[expect.str("sourceId")]!!.jsonObject["novel"])
                "notLoaded" -> {
                    assertFalse(case.str("name"), sources.values.any { it.str("name") == "Example Broken" })
                    val reason = installed["notLoaded"]!!.jsonArray.single().jsonObject
                    assertEquals(expect.str("reason"), reason.str("reason"))
                }
                null -> {
                    assertEquals(expect.str("lang"), installed.str("lang"))
                    assertEquals(expect["novelSources"]!!.jsonPrimitive.int, sources.values.count { it.jsonObject["novel"] != null })
                    assertEquals(expect["mangaSources"]!!.jsonPrimitive.int, sources.values.count { it.jsonObject["novel"] == null })
                    assertEquals(expect["notLoaded"]!!.jsonPrimitive.int, installed["notLoaded"]!!.jsonArray.size)
                }
            }
        }

        val id = novels.str("id")
        for (chapter in novels["chapters"]!!.jsonArray.map { it.jsonObject }) {
            val pages = host.ok("pages", buildJsonObject {
                put("source", id)
                putJsonObject("chapter") { put("url", chapter.str("url")); put("name", chapter.str("name")) }
            }).jsonArray
            assertEquals(chapter["pages"]!!.jsonArray.map { it.str("url") }, pages.map { it.str("url") })
            val text = host.ok("pageText", buildJsonObject {
                // The iPhone app's name for the argument.
                put("sourceId", id)
                put("page", pages.single())
            }).str("text")
            val file = novels["pageText"]!!.jsonObject[pages.single().str("url")]!!.jsonPrimitive.content
            assertEquals(fixtures.resolve("tsundoku/$file").readText(), text)
        }
        // A manga source has no text.
        val comics = host.error("pageText", buildJsonObject {
            put("source", "4718291300457123402")
            putJsonObject("page") { put("index", 0); put("url", "https://comics.example.test/1") }
        })
        assertEquals("unsupported", comics.str("code"))
    }

    // ---- Kotatsu ----

    @Test
    fun `a Kotatsu parsers file installs, answers the manga calls, has settings and uninstalls`() {
        val cases = cases("kotatsu")
        serve("kotatsu", cases["routes"]!!.jsonArray)
        http.put("https://img.kotatsu.example.test/example-gate/2/1.webp", byteArrayOf(1, 2, 3), headers = listOf("Content-Type" to "image/webp"))
        val env = cases["environment"]!!.jsonObject
        val host = host(userAgent = env.str("userAgent"))
        val jar = buildJar("kotatsu", classesRoot(ExampleComicsParser::class.java) to "app/yorin/tests/kotatsu")

        val installed = host.ok("hosted.install", buildJsonObject {
            put("format", "kotatsu")
            put("path", jar.absolutePath)
            put("name", "example-parsers")
        }).jsonObject
        assertEquals("kotatsu:example-parsers", installed.str("pkgName"))
        assertEquals("kotatsu", installed.str("format"))
        val expected = cases["loader"]!!.jsonArray[0].jsonObject["expect"]!!.jsonObject["sources"]!!.jsonArray[0].jsonObject
        val source = host.ok("sources").jsonArray.single().jsonObject
        assertEquals(expected.str("id"), source.str("id"))
        assertEquals(expected.str("name"), source.str("name"))
        assertEquals("kotatsu", source.str("format"))
        assertTrue(source["configurable"]!!.jsonPrimitive.boolean)
        assertNull(source["novel"])
        assertEquals(listOf("kotatsu:example-parsers"), host.ok("installed").jsonArray.map { it.str("pkgName") })
        val id = source.str("id")

        val byCall = cases["cases"]!!.jsonArray.map { it.jsonObject }.associateBy { it.str("name") }
        fun expectOf(call: String) = byCall.values.first { it.str("call") == call }["expect"]!!

        http.requests.clear()
        val popular = host.ok("popular", buildJsonObject { put("source", id); put("page", 1) }).jsonObject
        assertEquals(expectOf("popular").jsonObject["mangas"]!!.jsonArray.map { it.str("title") }, popular["mangas"]!!.jsonArray.map { it.str("title") })
        assertTrue(http.requests.all { r -> r.headers.any { it.first == "User-Agent" && it.second == env.str("userAgent") } })
        val latest = host.ok("latest", buildJsonObject { put("source", id); put("page", 1) }).jsonObject
        assertEquals(expectOf("latest").jsonObject["mangas"]!!.jsonArray.map { it.str("url") }, latest["mangas"]!!.jsonArray.map { it.str("url") })
        val search = host.ok("search", buildJsonObject { put("source", id); put("page", 1); put("query", "  example gate ") }).jsonObject
        assertEquals("The Example Gate", search["mangas"]!!.jsonArray[0].str("title"))

        val manga = buildJsonObject { put("url", "/manga/example-gate"); put("title", "The Example Gate") }
        val details = host.ok("details", buildJsonObject { put("source", id); put("manga", manga) }).jsonObject
        assertEquals(expectOf("details").str("author"), details.str("author"))
        assertEquals(expectOf("details").jsonObject["status"]!!.jsonPrimitive.int, details["status"]!!.jsonPrimitive.int)
        val chapters = host.ok("chapters", buildJsonObject { put("source", id); put("manga", manga) }).jsonArray
        assertEquals(expectOf("chapters").jsonArray.map { it.str("url") }, chapters.map { it.str("url") })
        val pages = host.ok("pages", buildJsonObject { put("source", id); put("chapter", chapters[0]) }).jsonArray
        assertEquals(expectOf("pages").jsonArray.map { it.str("url") }, pages.map { it.str("url") })
        val image = host.ok("image", buildJsonObject { put("source", id); put("page", pages[0]) }).jsonObject
        assertEquals(expectOf("imageUrl").jsonPrimitive.content, image.str("imageUrl"))
        assertEquals("image/webp", image.str("contentType"))
        assertEquals(listOf<Byte>(1, 2, 3), Base64.getDecoder().decode(image.str("data")).toList())

        // Settings: a host name is kept, an address refused; the parser loads again with it.
        val prefs = host.ok("preferences", buildJsonObject {
            put("source", id)
            putJsonObject("set") { put("domain", "mirror.kotatsu.example.test"); put("user_agent", "https://no") ; put("unknown", 1) }
        }).jsonObject
        assertEquals(listOf("unknown"), prefs["rejected"]!!.jsonArray.map { it.jsonPrimitive.content })
        val rows = prefs["preferences"]!!.jsonArray.associateBy { it.str("key") }
        assertEquals("mirror.kotatsu.example.test", rows["domain"]!!.str("value"))
        val refused = host.ok("preferences", buildJsonObject {
            put("source", id)
            putJsonObject("set") { put("domain", "https://kotatsu.example.test/") }
        }).jsonObject
        assertEquals(listOf("domain"), refused["rejected"]!!.jsonArray.map { it.jsonPrimitive.content })

        assertEquals(JsonPrimitive(true), host.ok("uninstall", buildJsonObject { put("pkgName", "kotatsu:example-parsers") }))
        assertEquals(0, host.ok("sources").jsonArray.size)
    }

    @Test
    fun `a Kotatsu file with dex code (an APK or a dexed JAR) is converted first`() {
        val cases = cases("kotatsu")
        serve("kotatsu", cases["routes"]!!.jsonArray)
        val jar = buildJar("kotatsu", classesRoot(ExampleComicsParser::class.java) to "app/yorin/tests/kotatsu")
        val dexed = ExampleApk(Files.createTempDirectory("kotatsu-dex").toFile(), jar = jar).build("kotatsu-dexed", null)
        val host = host()
        host.ok("hosted.install", buildJsonObject { put("format", "kotatsu"); put("path", dexed.absolutePath); put("name", "dexed") })
        val id = host.ok("sources").jsonArray.single().str("id")
        val popular = host.ok("popular", buildJsonObject { put("source", id); put("page", 1) }).jsonObject
        assertEquals("The Example Gate", popular["mangas"]!!.jsonArray[0].str("title"))
    }

    @Test
    fun `a file that is not a JAR is refused in words`() {
        val file = Files.createTempFile("not-a-jar", ".jar").toFile().apply { writeText("hello") }
        val error = host().error("hosted.install", buildJsonObject { put("format", "kotatsu"); put("path", file.absolutePath) })
        assertEquals("malformed", error.str("code"))
        assertTrue(error.str("message").contains("not a JAR"))
    }

    // ---- Shosetsu ----

    @Test
    fun `a Shosetsu repository lists, installs and runs as a novel source`() {
        val cases = cases("shosetsu")
        serve("shosetsu", cases["routes"]!!.jsonArray)
        val repoDir = fixtures.resolve("shosetsu/repo")
        repoDir.walkTopDown().filter { it.isFile }.forEach { file ->
            http.put("https://lua.example.test/repo/${file.relativeTo(repoDir).invariantSeparatorsPath}", file.readBytes())
        }
        val host = host()
        val repo = host.ok("hosted.repo", buildJsonObject {
            put("format", "shosetsu")
            put("url", "shosetsu://add-repo?url=https%3A%2F%2Flua.example.test%2Frepo%2Findex.json")
        }).jsonObject
        val entries = repo["entries"]!!.jsonArray
        assertEquals(listOf("970001", "970002"), entries.map { it.str("id") })
        assertFalse(entries[0].jsonObject["installed"]!!.jsonPrimitive.boolean)

        val installed = host.ok("hosted.install", buildJsonObject {
            put("format", "shosetsu"); put("repoUrl", "https://lua.example.test/repo/index.json"); put("id", "970001")
        }).jsonObject
        assertEquals("shosetsu:970001", installed.str("pkgName"))
        assertEquals("1.2.0", installed.str("versionName"))
        val expected = cases["loader"]!!.jsonArray[0].jsonObject["expect"]!!.jsonObject["source"]!!.jsonObject
        val source = host.ok("sources").jsonArray.single().jsonObject
        assertEquals(expected.str("id"), source.str("id"))
        assertTrue(source["novel"]!!.jsonPrimitive.boolean)
        assertEquals("shosetsu", source.str("format"))
        val id = source.str("id")
        assertTrue(host.ok("hosted.repo", buildJsonObject { put("format", "shosetsu"); put("url", "https://lua.example.test/repo") })
            .jsonObject["entries"]!!.jsonArray[0].jsonObject["installed"]!!.jsonPrimitive.boolean)

        // The broken one says why in words and is not kept.
        val broken = host.error("hosted.install", buildJsonObject {
            put("format", "shosetsu"); put("repoUrl", "https://lua.example.test/repo/index.json"); put("id", "970002")
        })
        assertEquals("unsupported", broken.str("code"))
        assertTrue(broken.str("message"), broken.str("message").contains("Yorin cannot add it"))

        val byName = cases["cases"]!!.jsonArray.map { it.jsonObject }
        val popularExpect = byName.first { it.str("call") == "popular" }["expect"]!!.jsonArray
        val popular = host.ok("popular", buildJsonObject { put("source", id); put("page", 1) }).jsonObject
        assertEquals(popularExpect.map { it.str("path") }, popular["mangas"]!!.jsonArray.map { it.str("url") })
        assertEquals(popularExpect.map { it.str("name") }, popular["mangas"]!!.jsonArray.map { it.str("title") })

        val detailsExpect = byName.first { it.str("call") == "details" }["expect"]!!.jsonObject
        val novel = buildJsonObject { put("url", "/novel/lantern-road"); put("title", "Lantern Road") }
        val details = host.ok("details", buildJsonObject { put("source", id); put("manga", novel) }).jsonObject
        assertEquals(detailsExpect.str("name"), details.str("title"))
        assertEquals(2, details["status"]!!.jsonPrimitive.int) // Completed
        val chapters = host.ok("chapters", buildJsonObject { put("source", id); put("manga", novel) }).jsonArray
        // Mihon's order, newest first; the apps turn novels round again.
        assertEquals(detailsExpect["chapters"]!!.jsonArray.map { it.str("path") }.reversed(), chapters.map { it.str("url") })

        val first = chapters.last().jsonObject
        val pages = host.ok("pages", buildJsonObject { put("source", id); put("chapter", first) }).jsonArray
        val text = host.ok("pageText", buildJsonObject { put("source", id); put("page", pages.single()) }).str("text")
        // Whitespace between tags is the script's own (the fixture's rule, normaliseText).
        assertEquals(byName.first { it.str("call") == "text" }["expect"]!!.jsonPrimitive.content, text.replace(Regex(">\\s+<"), "><").trim())

        // A page the site doesn't have: the error says the status and what the site answered.
        val missing = host.error("pageText", buildJsonObject {
            put("source", id)
            putJsonObject("page") { put("index", 0); put("url", "/novel/lantern-road/9") }
        })
        assertTrue(missing.str("message").contains("HTTP 404"))
        assertEquals(404, missing["http"]!!.jsonObject["status"]!!.jsonPrimitive.int)
        assertEquals("no route", missing["http"]!!.str("snippet"))
    }

    // ---- IReader ----

    /** The example IReader source's own `id` (source/ExampleIReaderNovels.kt). */
    private val IREADER_OWN_ID = 5311770000000000001L

    @Test
    fun `an IReader JAR installs and runs as a novel source`() {
        val cases = cases("ireader", "jvm-cases.json")
        serve("ireader", cases["routes"]!!.jsonArray)
        val jar = buildJar("ireader", classesRoot(ExampleIReaderNovels::class.java) to "app/yorin/tests/ireader")
        val host = host()
        val installed = host.ok("hosted.install", buildJsonObject {
            put("format", "ireader"); put("path", jar.absolutePath); put("pkg", "app.yorin.tests.ireader.examplenovels")
        }).jsonObject
        assertEquals("app.yorin.tests.ireader.examplenovels", installed.str("pkgName"))
        val expected = cases["loader"]!!.jsonObject["expect"]!!.jsonObject["sources"]!!.jsonArray[0].jsonObject
        val source = host.ok("sources").jsonArray.single().jsonObject
        assertEquals(expected.str("id"), source.str("id"))
        assertTrue(source["novel"]!!.jsonPrimitive.boolean)
        val id = source.str("id")
        // Listed under a namespaced id; the source's own id (what 0.1.12 and 0.1.13 listed) is its legacy id.
        assertEquals(SourceIds.of("ireader", IREADER_OWN_ID.toString()).toString(), id)
        assertEquals(listOf(IREADER_OWN_ID.toString()), source["legacyIds"]!!.jsonArray.map { it.jsonPrimitive.content })

        val byCall = cases["cases"]!!.jsonArray.map { it.jsonObject }.associateBy { it.str("call") }
        val popular = host.ok("popular", buildJsonObject { put("source", id); put("page", 1) }).jsonObject
        assertEquals(byCall["popular"]!!["expect"]!!.jsonArray.map { it.str("path") }, popular["mangas"]!!.jsonArray.map { it.str("url") })
        // A saved novel that names the old id still reaches the source.
        val byLegacy = host.ok("popular", buildJsonObject { put("source", IREADER_OWN_ID.toString()); put("page", 1) }).jsonObject
        assertEquals(popular["mangas"], byLegacy["mangas"])
        val search = host.ok("search", buildJsonObject { put("source", id); put("page", 1); put("query", " paper moon") }).jsonObject
        assertEquals("Paper Moon", search["mangas"]!!.jsonArray[0].str("title"))
        val book = buildJsonObject { put("url", "/book/paper-moon"); put("title", "Paper Moon") }
        val details = host.ok("details", buildJsonObject { put("source", id); put("manga", book) }).jsonObject
        assertEquals(byCall["details"]!!["expect"]!!.str("name"), details.str("title"))
        val text = host.ok("pageText", buildJsonObject {
            put("source", id)
            putJsonObject("page") { put("index", 0); put("url", "/book/paper-moon/1") }
        }).str("text")
        assertEquals(byCall["text"]!!["expect"]!!.jsonPrimitive.content, text.replace(Regex(">\\s+<"), "><").trim())
    }

    @Test
    fun `a second source with a taken id is left out and calls go to the first`() {
        val cases = cases("kotatsu")
        serve("kotatsu", cases["routes"]!!.jsonArray)
        val host = host()
        val jar = buildJar("kotatsu", classesRoot(ExampleComicsParser::class.java) to "app/yorin/tests/kotatsu")
        // The same parser under two file names: both sources get the id of "kotatsu/<parser name>". Kotatsu files
        // load in name order, so "first-parsers" is the first.
        for (name in listOf("second-parsers", "first-parsers")) {
            host.ok("hosted.install", buildJsonObject { put("format", "kotatsu"); put("path", jar.absolutePath); put("name", name) })
        }
        val sources = host.ok("sources").jsonArray
        assertEquals(1, sources.size)
        assertEquals("kotatsu:first-parsers", sources.single().str("pkgName"))
        val installed = host.ok("installed").jsonArray.associateBy { it.str("pkgName") }
        assertEquals(1, installed["kotatsu:first-parsers"]!!.jsonObject["sources"]!!.jsonArray.size)
        assertEquals(0, installed["kotatsu:second-parsers"]!!.jsonObject["sources"]!!.jsonArray.size)
    }

    @Test
    fun `an IReader repository lists its extensions with their files`() {
        val index = fixtures.resolve("ireader/index.min.json")
        http.put("https://ireader.example.test/repo/index.min.json", index.readBytes())
        val repo = host().ok("hosted.repo", buildJsonObject { put("format", "ireader"); put("url", "https://ireader.example.test/repo/index.min.json") }).jsonObject
        val entries = repo["entries"]!!.jsonArray
        assertTrue(entries.isNotEmpty())
        val first = entries[0].jsonObject
        assertTrue(first["apkUrl"]?.jsonPrimitive?.content?.startsWith("https://ireader.example.test/repo/apk/") ?: (first["jarUrl"] != null))
        assertFalse(first["installed"]!!.jsonPrimitive.boolean)
    }

    // ---- network ----

    @Test
    fun `cookies and the user agent pass through, a Cloudflare answer is described`() {
        val host = host()
        val cookies = host.ok("cookies", buildJsonObject { put("url", "https://site.example.test/"); put("set", "cf_clearance=abc; other=1") }).jsonObject
        assertEquals(listOf("cf_clearance", "other"), cookies["cookies"]!!.jsonArray.map { it.str("name") })
        assertEquals("Yorin/2 (WebView)", host.ok("userAgent", buildJsonObject { put("set", "Yorin/2 (WebView)") }).str("userAgent"))

        val big = "<html>" + "x".repeat(5000) + "</html>"
        http.put(
            "https://lua.example.test/novel/blocked",
            big.toByteArray(),
            code = 403,
            headers = listOf("Server" to "cloudflare", "CF-RAY" to "1-EX", "Set-Cookie" to "__cf_bm=secret; path=/", "Content-Type" to "text/html"),
        )
        // Through the Shosetsu source of the repository test's fixture.
        val repoDir = fixtures.resolve("shosetsu/repo")
        repoDir.walkTopDown().filter { it.isFile }.forEach { file ->
            http.put("https://lua.example.test/repo/${file.relativeTo(repoDir).invariantSeparatorsPath}", file.readBytes())
        }
        host.ok("hosted.install", buildJsonObject {
            put("format", "shosetsu"); put("repoUrl", "https://lua.example.test/repo/index.json"); put("id", "970001")
        })
        val id = host.ok("sources").jsonArray.single().str("id")
        http.requests.clear()
        val error = host.error("pageText", buildJsonObject {
            put("source", id)
            putJsonObject("page") { put("index", 0); put("url", "/novel/blocked") }
        })
        val failure = error["http"]!!.jsonObject
        assertEquals(403, failure["status"]!!.jsonPrimitive.int)
        assertTrue(failure["cloudflare"]!!.jsonPrimitive.boolean)
        assertEquals("cloudflare", failure["headers"]!!.str("server"))
        assertEquals("__cf_bm=…", failure["headers"]!!.str("set-cookie"))
        assertTrue(failure.str("snippet").length <= HttpFailures.SNIPPET_BYTES)
        // The request carried the app's cookies and user agent.
        val sent = http.requests.first { it.url == "https://lua.example.test/novel/blocked" }
        assertTrue(sent.headers.any { it.first == "User-Agent" && it.second == "Yorin/2 (WebView)" })
        assertTrue(sent.headers.none { it.first == "Cookie" })
    }

    companion object {
        private lateinit var fixtures: File
        private lateinit var novelsApk: File
        private lateinit var signer: ExampleApk.Signer

        fun classesRoot(cls: Class<*>): File = File(cls.protectionDomain.codeSource.location.toURI())

        /** The classes under each package path of a class folder, as a fresh JAR (the "user-added" file). */
        fun buildJar(name: String, vararg sources: Pair<File, String>): File {
            val jar = Files.createTempFile(name, ".jar").toFile().apply { deleteOnExit() }
            JarOutputStream(jar.outputStream()).use { out ->
                for ((root, packagePath) in sources) {
                    root.resolve(packagePath).walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.sortedBy { it.path }.forEach { file ->
                        out.putNextEntry(JarEntry(file.relativeTo(root).invariantSeparatorsPath))
                        file.inputStream().use { it.copyTo(out) }
                        out.closeEntry()
                    }
                }
            }
            return jar
        }

        @BeforeClass
        @JvmStatic
        fun setUp() {
            fixtures = File(System.getProperty("yorin.sourceFixtures") ?: error("yorin.sourceFixtures is not set"))
            val work = Files.createTempDirectory("novels-apk").toFile()
            val apks = ExampleApk(work)
            signer = apks.signer("novels")
            novelsApk = apks.build(
                "novels",
                signer,
                versionCode = 2,
                versionName = "1.4.2",
                sourceClass = ".ExampleNovels;.ExampleComics;.ExamplePlain;.ExampleBroken",
                packageName = "app.yorin.tests.extension.en.examplenovels",
                label = "Example Novels",
            )
        }
    }
}
