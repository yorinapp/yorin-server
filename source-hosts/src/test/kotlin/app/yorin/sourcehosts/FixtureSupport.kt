package app.yorin.sourcehosts

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.File
import java.nio.file.Files
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

val fixtureJson = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
}

fun fixtureDir(format: String): File =
    File(System.getProperty("yorin.fixtures") ?: error("yorin.fixtures is not set"), format)

/** The JVM host's cases: `cases.json`, except IReader's `jvm-cases.json` (its `cases.json` is the IReader JS shim's). */
fun casesFile(format: String): String = if (format == "ireader") "jvm-cases.json" else "cases.json"

fun readCases(format: String): JsonObject =
    fixtureJson.parseToJsonElement(fixtureDir(format).resolve(casesFile(format)).readText()).jsonObject

/** Answers the fixture's `routes` and records every request; anything else is a 404. */
class FixtureHttp(private val dir: File, routes: JsonArray) {
    private val answers = routes.associate { route ->
        val o = route.jsonObject
        o.getValue("url").jsonPrimitive.content to dir.resolve(o.getValue("file").jsonPrimitive.content).readText()
    }
    val requests = ArrayList<Request>()

    val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(
            Interceptor { chain ->
                val request = chain.request()
                synchronized(requests) { requests += request }
                val body = answers[request.url.toString()]
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(if (body == null) 404 else 200)
                    .message(if (body == null) "Not Found" else "OK")
                    .body((body ?: "no route").toResponseBody("text/html; charset=utf-8".toMediaType()))
                    .build()
            },
        )
        .build()

    fun takeUrls(): List<String> = synchronized(requests) {
        requests.map { it.url.toString() }.also { requests.clear() }
    }
}

/** JSON equality where numbers compare by value (1 == 1.0), so the fixtures read the same on every platform. */
fun sameJson(expected: JsonElement, actual: JsonElement): Boolean = when {
    expected is JsonNull || actual is JsonNull -> expected is JsonNull && actual is JsonNull
    expected is JsonObject && actual is JsonObject ->
        expected.keys == actual.keys && expected.all { (k, v) -> sameJson(v, actual.getValue(k)) }
    expected is JsonArray && actual is JsonArray ->
        expected.size == actual.size && expected.indices.all { sameJson(expected[it], actual[it]) }
    expected is JsonPrimitive && actual is JsonPrimitive -> when {
        expected.isString || actual.isString ->
            expected.isString == actual.isString &&
                expected.content == actual.content
        expected.doubleOrNull != null && actual.doubleOrNull != null ->
            expected.content.toBigDecimal().compareTo(actual.content.toBigDecimal()) == 0
        else -> expected.content == actual.content
    }
    else -> false
}

fun assertJson(name: String, expected: JsonElement, actual: JsonElement) {
    check(sameJson(expected, actual)) { "$name\n  expected $expected\n  actual   $actual" }
}

fun JsonObject.array(key: String): JsonArray = getValue(key).jsonArray
fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.content

/** Writes the classes under [packagePaths] of each class directory into a fresh JAR (the "user-added" file). */
fun buildJar(name: String, vararg sources: Pair<File, String>): File {
    val jar = Files.createTempFile(name, ".jar").toFile().apply { deleteOnExit() }
    JarOutputStream(jar.outputStream()).use { out ->
        for ((root, packagePath) in sources) {
            val dir = root.resolve(packagePath)
            check(dir.isDirectory) { "no classes in $dir" }
            dir.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.sortedBy { it.path }.forEach { file ->
                out.putNextEntry(JarEntry(file.relativeTo(root).invariantSeparatorsPath))
                file.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
        }
    }
    return jar
}

fun classesRoot(cls: Class<*>): File = File(cls.protectionDomain.codeSource.location.toURI())

/** Runs a fixture's `cases` in order: `expect` or `error`, then `requests` and `requestHeaders`. */
object FixtureCalls {
    suspend fun run(
        cases: JsonArray,
        http: FixtureHttp,
        normalise: (call: String, JsonElement) -> JsonElement = { _, v -> v },
        invoke: suspend (call: String, args: JsonObject) -> JsonElement,
    ) {
        var count = 0
        for (case in cases.map { it.jsonObject }) {
            val name = case.string("name")
            val call = case.string("call")
            http.requests.clear()
            val outcome = runCatching { invoke(call, case.getValue("args").jsonObject) }
            val seen = synchronized(http.requests) { http.requests.toList() }
            val error = case["error"]?.jsonPrimitive?.content
            if (error != null) {
                val message = outcome.exceptionOrNull()?.message
                check(message?.contains(error) == true) {
                    "$name: expected an error with \"$error\", got ${outcome.getOrNull() ?: message}"
                }
            } else {
                val actual = outcome.getOrElse { throw AssertionError("$name failed", it) }
                assertJson(name, normalise(call, case.getValue("expect")), normalise(call, actual))
            }
            case["requests"]?.let { expected ->
                assertJson("$name (requests)", expected, JsonArray(seen.map { JsonPrimitive(it.url.toString()) }))
            }
            case["requestHeaders"]?.jsonObject?.forEach { (header, value) ->
                seen.forEach { request ->
                    check(request.header(header) == value.jsonPrimitive.content) {
                        "$name: $header was ${request.header(header)} on ${request.url}"
                    }
                }
            }
            count++
        }
        check(count == cases.size)
    }
}
