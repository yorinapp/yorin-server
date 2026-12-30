import java.security.MessageDigest

plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        optIn.add("com.lagradost.cloudstream3.InternalAPI")
        optIn.add("com.lagradost.cloudstream3.Prerelease")
    }
}

application {
    mainClass.set("app.yorin.server.MainKt")
    applicationName = "yorin-server"
    // Shosetsu's Lua runs on luaj, which calls Java methods by reflection, also those of java.util's own list and map
    // classes that answers come in (as on Android, where nothing stops it).
    applicationDefaultJvmArgs = listOf("--add-opens=java.base/java.util=ALL-UNNAMED")
}

// The release version: -Pyorin.version=<x.y.z> (the release workflow passes the tag without its "v").
// The iPhone runtime jars (:server:iosClasspath) are built without it and get a version of their own, so the app can
// show when the engine changed: the latest tag (without "v") plus "+<commits since>" when HEAD is past it, then
// "-ios"; no tag yet: "0.1.0-ios.<commit count>".
fun gitOutput(vararg args: String): String? = try {
    val process = ProcessBuilder(listOf("git", *args)).directory(rootDir).redirectErrorStream(true).start()
    val text = process.inputStream.bufferedReader().readText().trim()
    if (process.waitFor() == 0 && text.isNotEmpty()) text else null
} catch (_: Exception) {
    null
}

fun iosVersion(): String {
    val described = gitOutput("describe", "--tags", "--match", "v[0-9]*", "--long")
    val match = described?.let { Regex("""^v?(.+)-(\d+)-g[0-9a-f]+$""").matchEntire(it) }
    if (match != null) {
        val (tag, ahead) = match.destructured
        return if (ahead == "0") "$tag-ios" else "$tag+$ahead-ios"
    }
    return "0.1.0-ios.${gitOutput("rev-list", "--count", "HEAD") ?: "0"}"
}

val buildsIosRuntime = gradle.startParameter.taskNames.any { it.substringAfterLast(':') == "iosClasspath" }
val serverVersion = providers.gradleProperty("yorin.version").orNull
    ?: if (buildsIosRuntime) iosVersion() else "0.1.0-dev"
// The runtime package number the iPhone app ships this engine in (-Pyorin.iosRuntime=7), shown beside the version.
val iosRuntime = providers.gradleProperty("yorin.iosRuntime").orNull?.trim()?.takeIf { it.toIntOrNull() != null }
version = serverVersion

val generateVersion = tasks.register("generateVersion") {
    val out = layout.buildDirectory.dir("generated/version")
    inputs.property("version", serverVersion)
    inputs.property("runtime", iosRuntime ?: "")
    outputs.dir(out)
    doLast {
        val file = out.get().file("app/yorin/server/version.properties").asFile
        file.parentFile.mkdirs()
        file.writeText("version=$serverVersion\n" + (iosRuntime?.let { "runtime=$it\n" } ?: ""))
    }
}
sourceSets.main { resources.srcDir(generateVersion) }

val exampleAnime: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}

val example: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}

// A fictional CloudStream extension (src/fakePlugin) for the on-demand loading tests: compiled on its own, kept off
// the test class path, and loaded from a jar by each test extension's own class loader.
val fakePlugin: SourceSet by sourceSets.creating {
    compileClasspath += sourceSets.main.get().compileClasspath
}

dependencies {
    implementation(project(":engine"))
    implementation(project(":android-compat"))
    implementation(project(":extension-host"))
    implementation(libs.dex2jar.translator)
    implementation(libs.nanohttpd)
    implementation(libs.jmdns)
    // YouTube extensions use NewPipe's extractor, which the CloudStream app sets up at start (NewPipeDownloader).
    implementation("com.github.teamnewpipe:NewPipeExtractor:v0.26.3")
    // JmDNS logs through SLF4J; without a provider SLF4J prints a warning on every start.
    runtimeOnly(libs.slf4j.nop)

    testImplementation(libs.junit)
    // The example Aniyomi and Mihon extensions: the APK builder and their sites (extension-host's test fixtures) and
    // their classes.
    testImplementation(testFixtures(project(":extension-host")))
    exampleAnime(project(path = ":extension-host", configuration = "exampleAnimeClasses"))
    example(project(path = ":extension-host", configuration = "exampleClasses"))
}

tasks.test {
    val animeJar = exampleAnime
    val jar = example
    val fakePluginClasses = fakePlugin.output.classesDirs
    inputs.files(animeJar, jar, fakePluginClasses)
    dependsOn(fakePlugin.classesTaskName)
    // Opt-in tests read these; declared as inputs so a change re-runs them.
    inputs.property("realSuwayomiJar", providers.environmentVariable("YORIN_REAL_SUWAYOMI_JAR").orElse(""))
    inputs.property("realSuwayomiDir", providers.environmentVariable("YORIN_REAL_SUWAYOMI_DIR").orElse(""))
    doFirst {
        systemProperty("yorin.exampleAnime.jar", animeJar.singleFile.absolutePath)
        systemProperty("yorin.example.jar", jar.singleFile.absolutePath)
        systemProperty("yorin.fakePlugin.classes", fakePluginClasses.asPath)
    }
}

// The main jar names its dependencies (Class-Path), so a release runs as `runtime/bin/java -jar lib/yorin-server.jar`.
tasks.jar {
    archiveFileName.set("yorin-server.jar")
    val classPath = configurations.runtimeClasspath.map { c -> c.files.joinToString(" ") { it.name } }
    inputs.property("classPath", classPath)
    manifest {
        attributes(
            "Main-Class" to "app.yorin.server.MainKt",
            "Implementation-Version" to serverVersion,
            // The same for `java -jar` (see applicationDefaultJvmArgs).
            "Add-Opens" to "java.base/java.util",
        )
    }
    doFirst { manifest.attributes("Class-Path" to classPath.get()) }
}

// ---------------------------------------------------------------------------------------------------------------
// Release builds: `./gradlew :server:dist` makes build/distributions/yorin-server-<version>-<target>.tar.gz (a .zip
// on Windows) for the machine it runs on, with a jlink'd Java runtime, plus <archive>.sha256, SHA256SUMS and
// manifest.json, which the desktop app reads to download and verify the server. Targets: macos-arm64, macos-x64,
// windows-x64, linux-x64, linux-arm64. jlink needs the target's own JDK, so each target is built on its own OS
// (.github/workflows/release.yml); -Pyorin.dist.jdk=<JDK 21 home> picks another JDK of the same build platform.
// `:server:distManifest -Pyorin.dist.dir=<dir>` writes manifest.json and SHA256SUMS for every archive in <dir>.

fun distTarget(): String {
    val os = System.getProperty("os.name").lowercase()
    val arch = when (System.getProperty("os.arch").lowercase()) {
        "aarch64", "arm64" -> "arm64"
        "amd64", "x86_64", "x64" -> "x64"
        else -> System.getProperty("os.arch")
    }
    val osId = when {
        os.startsWith("mac") -> "macos"
        os.startsWith("windows") -> "windows"
        else -> "linux"
    }
    return "$osId-$arch"
}

val target = providers.gradleProperty("yorin.dist.target").getOrElse(distTarget())
val isWindowsTarget = target.startsWith("windows")
val distJdk = providers.gradleProperty("yorin.dist.jdk").map { File(it) }
    .getOrElse(File(System.getProperty("java.home")))
val distRoot = "yorin-server-$serverVersion-$target"
val distDir = layout.buildDirectory.dir("dist/$target")
val distributionsDir = layout.buildDirectory.dir("distributions")

/**
 * Modules jdeps can't see but the server needs anyway: TLS with EC keys, other charsets and locales (extensions
 * parse dates and pages in many languages), the zip file system, and what Suwayomi-Server, which runs on this
 * same runtime, needs besides ours (from jdeps over its pinned jar, v2.4.2373; tested by starting it).
 */
val extraModules = listOf(
    "jdk.crypto.ec", "jdk.crypto.cryptoki", "jdk.charsets", "jdk.localedata", "jdk.zipfs", "jdk.naming.dns",
    // Suwayomi-Server
    "java.desktop", "java.instrument", "java.management", "java.naming", "java.prefs", "java.rmi", "java.scripting",
    "java.security.jgss", "java.sql", "jdk.jfr", "jdk.management", "jdk.net", "jdk.unsupported", "jdk.xml.dom",
    "jdk.httpserver",
)

val distJdeps = tasks.register("distJdeps") {
    group = "distribution"
    description = "Finds the Java modules the server's jars use (jdeps) and adds the ones it can't see."
    val jars = files(tasks.jar, configurations.runtimeClasspath)
    inputs.files(jars)
    inputs.property("extra", extraModules)
    val classesDir = layout.buildDirectory.dir("dist/jdeps-classes")
    val out = layout.buildDirectory.file("dist/modules.txt")
    outputs.file(out)
    doLast {
        // jdeps can't take this class path as is (some jars are modules, some can't be), so the classes are
        // unpacked into one folder, without module descriptors and multi-release variants.
        val dir = classesDir.get().asFile
        dir.deleteRecursively()
        dir.mkdirs()
        jars.files.forEach { jar ->
            project.copy {
                from(zipTree(jar)) {
                    include("**/*.class")
                    exclude("module-info.class", "META-INF/**")
                }
                into(dir)
                duplicatesStrategy = DuplicatesStrategy.INCLUDE
            }
        }
        val jdeps = File(System.getProperty("java.home"), "bin/jdeps" + if (System.getProperty("os.name").startsWith("Windows")) ".exe" else "")
        val process = ProcessBuilder(jdeps.path, "--ignore-missing-deps", "--print-module-deps", "--multi-release", "21", dir.path)
            .redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "jdeps failed:\n$text" }
        val found = text.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() && !it.startsWith("Warning") }
            ?: error("jdeps printed no modules:\n$text")
        val modules = (found.split(',').map { it.trim() } + extraModules).filter { it.isNotEmpty() }.toSortedSet()
        out.get().asFile.writeText(modules.joinToString(",") + "\n")
        logger.lifecycle("Modules: ${modules.joinToString(",")}")
        dir.deleteRecursively()
    }
}

val distRuntime = tasks.register("distRuntime") {
    group = "distribution"
    description = "Builds the minimal Java runtime for $target with jlink."
    dependsOn(distJdeps)
    val modulesFile = layout.buildDirectory.file("dist/modules.txt")
    inputs.file(modulesFile)
    inputs.property("jdk", distJdk.path)
    val out = distDir.map { it.dir("runtime") }
    outputs.dir(out)
    doLast {
        val dir = out.get().asFile
        dir.deleteRecursively()
        val jmods = File(distJdk, "jmods")
        check(jmods.isDirectory) { "${distJdk.path} has no jmods folder: give a full JDK 21 with -Pyorin.dist.jdk" }
        val jlink = File(System.getProperty("java.home"), "bin/jlink" + if (System.getProperty("os.name").startsWith("Windows")) ".exe" else "")
        val process = ProcessBuilder(
            jlink.path,
            "--module-path", jmods.path,
            "--add-modules", modulesFile.get().asFile.readText().trim(),
            // Uncompressed inside, so the archive's own compression works on it: 37 MB packed for the runtime
            // instead of 45 MB with zip-6 (123 MB instead of 67 MB unpacked, macOS arm64).
            "--strip-debug", "--no-header-files", "--no-man-pages", "--compress", "zip-0",
            "--output", dir.path,
        ).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "jlink failed:\n$text" }
    }
}

val distLaunchers = tasks.register("distLaunchers") {
    group = "distribution"
    description = "Writes the launcher scripts."
    val out = distDir.map { it.dir("bin") }
    outputs.dir(out)
    doLast {
        val dir = out.get().asFile
        dir.deleteRecursively()
        dir.mkdirs()
        File(dir, "yorin-server").apply {
            writeText(
                """
                |#!/bin/sh
                |# Yorin Server: runs the server on the Java runtime that comes with it. Options: yorin-server --help.
                |# YORIN_SERVER_OPTS adds options for the Java runtime (e.g. -Xmx512m).
                |APP_HOME=${'$'}(cd "${'$'}(dirname "${'$'}0")/.." && pwd -P)
                |exec "${'$'}APP_HOME/runtime/bin/java" ${'$'}YORIN_SERVER_OPTS -jar "${'$'}APP_HOME/lib/yorin-server.jar" "${'$'}@"
                |""".trimMargin(),
            )
            setExecutable(true, false)
        }
        File(dir, "yorin-server.bat").writeText(
            listOf(
                "@echo off",
                "rem Yorin Server: runs the server on the Java runtime that comes with it. Options: yorin-server --help.",
                "rem YORIN_SERVER_OPTS adds options for the Java runtime (e.g. -Xmx512m).",
                "setlocal",
                "set \"APP_HOME=%~dp0..\"",
                "\"%APP_HOME%\\runtime\\bin\\java.exe\" %YORIN_SERVER_OPTS% -jar \"%APP_HOME%\\lib\\yorin-server.jar\" %*",
                "",
            ).joinToString("\r\n"),
        )
    }
}

val distImage = tasks.register<Sync>("distImage") {
    group = "distribution"
    description = "Lays out the release folder for $target."
    val image = distDir.map { it.dir("image") }
    // jlink's legal notices are read-only, which a Sync can't overwrite: start from an empty folder.
    doFirst { image.get().asFile.walkBottomUp().forEach { it.setWritable(true) }; image.get().asFile.deleteRecursively() }
    into(distDir.map { it.dir("image/$distRoot") })
    from(distRuntime) { into("runtime") }
    from(distLaunchers) {
        into("bin")
        if (isWindowsTarget) include("*.bat") else exclude("*.bat")
    }
    from(tasks.jar) { into("lib") }
    from(configurations.runtimeClasspath) { into("lib") }
    from(rootProject.file("LICENSE"), rootProject.file("NOTICE"))
}

val distArchive = if (isWindowsTarget) {
    tasks.register<Zip>("distArchive") {
        from(distDir.map { it.dir("image") })
        archiveFileName.set("$distRoot.zip")
    }
} else {
    tasks.register<Tar>("distArchive") {
        from(distDir.map { it.dir("image") })
        compression = Compression.GZIP
        archiveFileName.set("$distRoot.tar.gz")
    }
}
distArchive.configure {
    group = "distribution"
    description = "Packs the release folder for $target."
    dependsOn(distImage)
    destinationDirectory.set(distributionsDir)
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    // Gradle 9 writes every file as 0644 by default; the launcher, the runtime's programs and jspawnhelper (which
    // starts Suwayomi's process) must stay executable.
    filesMatching(listOf("*/bin/*", "*/runtime/bin/*", "*/runtime/lib/jspawnhelper", "*/runtime/lib/jexec")) {
        permissions { unix("rwxr-xr-x") }
    }
}

fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** The pinned Suwayomi-Server download's size, read from SuwayomiRelease.PINNED so the two can't differ. */
val suwayomiBytes: Long by lazy {
    val source = file("src/main/kotlin/app/yorin/server/suwayomi/SuwayomiEngine.kt").readText()
    Regex("""size = ([0-9_]+),""").find(source)!!.groupValues[1].replace("_", "").toLong()
}

/**
 * manifest.json and SHA256SUMS for every release archive in [dir]; each archive also gets `<archive>.sha256`. The
 * manifest is what the desktop app reads (yorinapp/yorin apps/desktop crates/yorin-server-host, manifest.rs):
 * `{version, suwayomiBytes, assets: [{os, arch, url, sha256, size}]}`, each url relative to the manifest's own
 * address (the release's download folder), plus where the launcher, runtime and jar are inside the archive.
 */
fun writeManifest(dir: File) {
    val pattern = Regex("""yorin-server-(.+)-(macos|windows|linux)-(arm64|x64)\.(tar\.gz|zip)""")
    val archives = dir.listFiles().orEmpty().filter { pattern.matches(it.name) }.sortedBy { it.name }
    check(archives.isNotEmpty()) { "no release archives in ${dir.path}" }
    val versions = archives.map { pattern.matchEntire(it.name)!!.groupValues[1] }.toSet()
    check(versions.size == 1) { "archives of several versions in ${dir.path}: $versions" }
    val assets = archives.map { archive ->
        val m = pattern.matchEntire(archive.name)!!.groupValues
        val hash = sha256(archive)
        File(dir, archive.name + ".sha256").writeText("$hash  ${archive.name}\n")
        val windows = m[2] == "windows"
        val root = archive.name.removeSuffix(".tar.gz").removeSuffix(".zip")
        linkedMapOf(
            "os" to m[2],
            "arch" to m[3],
            "url" to archive.name,
            "sha256" to hash,
            "size" to archive.length(),
            "launcher" to "$root/bin/" + if (windows) "yorin-server.bat" else "yorin-server",
            "java" to "$root/runtime/bin/" + if (windows) "java.exe" else "java",
            "jar" to "$root/lib/yorin-server.jar",
        )
    }
    val manifest = linkedMapOf(
        "name" to "yorin-server",
        "version" to versions.single(),
        "apiVersion" to 1,
        "suwayomiBytes" to suwayomiBytes,
        "assets" to assets,
    )
    File(dir, "manifest.json").writeText(groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(manifest)) + "\n")
    File(dir, "SHA256SUMS").writeText(assets.joinToString("") { "${it["sha256"]}  ${it["url"]}\n" })
}

// The iPhone runtime's jars (yorinapp/yorin tools/ios-runtime): the extension host plus Yorin Server's CloudStream
// engine (app.yorin.server.ios.IosServer).
val iosClasspath = tasks.register<Sync>("iosClasspath") {
    from(tasks.jar)
    from(configurations.runtimeClasspath)
    into(layout.buildDirectory.dir("ios/lib"))
}

// The WebAssembly converter next to the jars (build/ios/wasm: converter.wasm, its runtime js and the host table of
// exactly these jars), when the module is part of the build (settings.gradle.kts: with iosClasspath, unless
// -Pyorin.wasm=false).
if (rootProject.findProject(":wasm-converter") != null) {
    val iosWasm = tasks.register<Sync>("iosWasm") {
        dependsOn(":wasm-converter:iosBundle")
        from(rootProject.layout.projectDirectory.dir("wasm-converter/build/ios-wasm"))
        into(layout.buildDirectory.dir("ios/wasm"))
    }
    iosClasspath.configure { finalizedBy(iosWasm) }
}

tasks.register("dist") {
    group = "distribution"
    description = "Builds the release archive for this machine ($target) with its checksums and manifest.json."
    dependsOn(distArchive)
    doLast {
        val dir = distributionsDir.get().asFile
        // Only this build's archive: older versions in the folder would make a mixed manifest.
        dir.listFiles().orEmpty()
            .filter { it.name.startsWith("yorin-server-") && !it.name.startsWith("yorin-server-$serverVersion-") }
            .forEach { it.delete() }
        writeManifest(dir)
        logger.lifecycle(File(dir, "manifest.json").readText())
    }
}

tasks.register("distManifest") {
    group = "distribution"
    description = "Writes manifest.json and SHA256SUMS for the archives in -Pyorin.dist.dir (all targets of a release)."
    val dir = providers.gradleProperty("yorin.dist.dir")
    doLast { writeManifest(File(dir.orNull ?: error("give -Pyorin.dist.dir=<folder with the archives>"))) }
}
