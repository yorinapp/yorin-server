plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-library`
}

// Hosts for the JVM source formats of yorinapp/yorin docs/sources-everywhere.md, step 4: Kotatsu parser JARs, Shosetsu
// Lua extensions and IReader extensions. Started as yorinapp/yorin apps/android/source-hosts; the API the extensions
// link against is each format's own where a fresh declaration did not match real extensions (IReader's source-api,
// `ireader/core`, Apache-2.0; Kotatsu's parser contract, `org/koitharu`, GPL-3.0), each file naming its origin. The extension host (extension-host/) puts them behind
// its `call(method, json)`.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// The fixtures of yorinapp/yorin contracts/fixtures/sources, copied into src/test/fixtures (their example parser and
// IReader source compile into the tests).
val fixtures = layout.projectDirectory.dir("src/test/fixtures/sources")
sourceSets {
    test {
        kotlin.srcDir(fixtures.dir("kotatsu/parser"))
        kotlin.srcDir(fixtures.dir("ireader/source"))
    }
}

dependencies {
    // What extensions link against at run time, as Mihon's app provides its extensions' libraries.
    api(libs.okhttp)
    api(libs.jsoup)
    api(libs.kotlinx.coroutines.core)
    // Shosetsu: Lua 5.2 on the JVM (MIT); interpreted, so the iPhone runtime runs it too.
    api(libs.luaj)
    // IReader: Ktor on the host's OkHttp client with the plugins IReader's app gives its extensions (content
    // negotiation with kotlinx.serialization and Gson), jsoup, and Ksoup (all Apache-2.0).
    api(libs.ktor.client.core)
    api(libs.ktor.client.okhttp)
    api(libs.ktor.client.content.negotiation)
    api(libs.ktor.serialization.kotlinx.json)
    api(libs.ktor.serialization.gson)
    api(libs.ksoup)
    // Kotatsu: what its parser contract and parser bundles use besides OkHttp and jsoup (Apache-2.0, JSON licence).
    api(libs.androidx.collection)
    api(libs.org.json)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
    val dir = fixtures.asFile
    inputs.dir(dir)
    doFirst { systemProperty("yorin.fixtures", dir.absolutePath) }
}
