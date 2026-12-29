plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-library`
    `java-test-fixtures`
}

// The extension host for Mihon (manga) and Aniyomi (anime) extensions, shared by Yorin Server and the iPhone runtime
// (yorinapp/yorin docs/ios-on-device-extensions.md): repository indexes, the signer check, dex2jar, class loading and
// one call, `ExtensionHost.call(method, json)`. Plain JVM with Java 17 bytecode and no Android SDK: the source APIs
// and the network helpers extensions link against are here (Mihon's, and Aniyomi's written from its extensions-lib,
// both Apache-2.0), the android.* stand-ins in android-standins.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        // Extensions built with older Kotlin call interface defaults through the DefaultImpls classes, newer ones
        // through JVM default methods: generate both, as Mihon's source API does.
        jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.ENABLE)
        optIn.add("kotlinx.serialization.ExperimentalSerializationApi")
        freeCompilerArgs.add("-Xcontext-parameters")
    }
}

// The step 4 fixtures (yorinapp/yorin contracts/fixtures/sources, copied into source-hosts/src/test/fixtures): their
// example Kotatsu parser and IReader source compile into these tests, which run them through `call`.
val sourceFixtures = rootProject.layout.projectDirectory.dir("source-hosts/src/test/fixtures/sources")
sourceSets.test {
    kotlin.srcDir(sourceFixtures.dir("kotatsu/parser"))
    kotlin.srcDir(sourceFixtures.dir("ireader/source"))
}

// Our own example extension (src/example): compiled against the host's source API like a real extension is against
// extensions-lib, then turned into a signed APK by the tests (D8, a binary manifest, apksig).
val example: SourceSet by sourceSets.creating {
    compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
}

val exampleJar = tasks.register<Jar>("exampleJar") {
    archiveFileName.set("example-extension-classes.jar")
    destinationDirectory.set(layout.buildDirectory.dir("example"))
    from(example.output)
}

// The server's opt-in real-Suwayomi test builds it into an APK too (configuration exampleClasses).
val exampleClasses by configurations.creating {
    isCanBeConsumed = true
    isCanBeResolved = false
}
artifacts.add(exampleClasses.name, exampleJar)

// Our own example Aniyomi extension (src/exampleAnime), the same way against the host's anime source API. The server's
// tests build it into an APK too, so its jar is published to them (configuration exampleAnimeClasses).
val exampleAnime: SourceSet by sourceSets.creating {
    compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
}

val exampleAnimeJar = tasks.register<Jar>("exampleAnimeJar") {
    archiveFileName.set("example-anime-extension-classes.jar")
    destinationDirectory.set(layout.buildDirectory.dir("example"))
    from(exampleAnime.output)
}

val exampleAnimeClasses by configurations.creating {
    isCanBeConsumed = true
    isCanBeResolved = false
}
artifacts.add(exampleAnimeClasses.name, exampleAnimeJar)

dependencies {
    api(project(":android-standins"))
    // Kotatsu, Shosetsu and IReader (hosted/HostedSources): the step 4 source hosts and the libraries their
    // extensions link against.
    api(project(":source-hosts"))
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.serialization.json.okio)
    // Mihon's app has it too; extensions for protobuf APIs use it.
    api(libs.kotlinx.serialization.protobuf)
    api(libs.okhttp)
    // Mihon's app has OkHttp's brotli and zstd modules, and extension libraries name their decoders
    // (`CompressionInterceptor(Gzip, Brotli, Zstd)`). The host's transport undoes compression itself and sends no
    // Accept-Encoding of the extension's, so the decoders never run: zstd's native library is left out, and its Okio
    // functions, which extensions keep caches and data files with, are the host's own (com.squareup.zstd.okio) over
    // aircompressor's pure-Java Zstandard.
    implementation(libs.aircompressor)
    api(libs.okhttp.brotli)
    api(libs.okhttp.zstd) {
        exclude(group = "com.squareup.zstd")
    }
    api(libs.jsoup)
    api(libs.rxjava)
    api(libs.injekt.core)
    // Android's crypto has BouncyCastle's algorithms (AES/CBC/PKCS7Padding, ZeroBytePadding...), which extensions
    // decrypt with and the JDK lacks; the host adds it as the last provider.
    implementation(libs.bouncycastle)
    // QuickJS on Android (app.cash.quickjs, JavaScriptEngine) is Rhino here, interpreted: pure Java, no native code
    // and no generated classes, so the iPhone runtime runs it too.
    implementation(libs.rhino)
    // Android has org.json built in; a few extensions use it.
    api(libs.org.json)
    // Aniyomi's HttpServer (lib 17) is a NanoHTTPD, as in Aniyomi's app.
    api(libs.nanohttpd)
    implementation(libs.apksig)
    implementation(libs.dex2jar.translator)

    // src/testFixtures: the example APK builder (D8, binary manifest, apksig) and the example anime site, used by
    // these tests and the server's.
    testFixturesImplementation(libs.apksig)
    testFixturesImplementation(libs.r8)

    testImplementation(libs.junit)
    testImplementation(libs.r8)
}

tasks.test {
    dependsOn(exampleJar, exampleAnimeJar)
    val fixtures = layout.projectDirectory.dir("src/test/resources/extension-host")
    val jar = exampleJar.flatMap { it.archiveFile }
    val animeJar = exampleAnimeJar.flatMap { it.archiveFile }
    val classpath = example.compileClasspath
    inputs.dir(fixtures)
    inputs.dir(sourceFixtures)
    inputs.file(jar)
    inputs.file(animeJar)
    doFirst {
        systemProperty("yorin.extensionHost.fixtures", fixtures.asFile.absolutePath)
        systemProperty("yorin.sourceFixtures", sourceFixtures.asFile.absolutePath)
        systemProperty("yorin.example.jar", jar.get().asFile.absolutePath)
        systemProperty("yorin.exampleAnime.jar", animeJar.get().asFile.absolutePath)
        systemProperty("yorin.example.classpath", classpath.files.joinToString(File.pathSeparator))
    }
}

// The iPhone runtime's class path (yorinapp/yorin tools/ios-runtime): this module's jar and its runtime dependencies.
tasks.register<Sync>("iosClasspath") {
    from(tasks.jar)
    from(configurations.runtimeClasspath)
    into(layout.buildDirectory.dir("ios/lib"))
}

// The demo site and repository (src/test DemoSite.kt) for trying the host on a phone or the Simulator: writes
// build/demo/run-demo-site.sh, which runs it outside Gradle (`run-demo-site.sh <bind> <public host> [port]`).
tasks.register("demoSite") {
    dependsOn(exampleJar, tasks.testClasses)
    val runtime = sourceSets.test.get().runtimeClasspath
    val jar = exampleJar.flatMap { it.archiveFile }
    val exampleClasspath = example.compileClasspath
    val script = layout.buildDirectory.file("demo/run-demo-site.sh")
    outputs.file(script)
    doLast {
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        script.get().asFile.apply {
            parentFile.mkdirs()
            writeText(
                "#!/bin/sh\nexec '$java' -Dyorin.example.jar='${jar.get().asFile.absolutePath}' " +
                    "-Dyorin.example.classpath='${exampleClasspath.files.joinToString(File.pathSeparator)}' " +
                    "-cp '${runtime.files.joinToString(File.pathSeparator)}' app.yorin.extensionhost.DemoSiteKt \"$@\"\n",
            )
            setExecutable(true)
        }
    }
}
