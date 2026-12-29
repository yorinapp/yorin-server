plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-library`
}

// Hosts for the JVM source formats of yorinapp/yorin docs/sources-everywhere.md, step 4: Kotatsu parser JARs, Shosetsu
// Lua extensions and IReader extensions. The same code as yorinapp/yorin apps/android/source-hosts (Yorin's own,
// written fresh from each format's public API and docs; no Kotatsu, Shosetsu or IReader code), so the Android app,
// Yorin Server and the iPhone runtime load the same classes. The extension host (extension-host/) puts them behind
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
    // IReader: Ktor on the host's OkHttp client, and Ksoup (both Apache-2.0).
    api(libs.ktor.client.core)
    api(libs.ktor.client.okhttp)
    api(libs.ksoup)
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
