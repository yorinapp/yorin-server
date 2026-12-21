plugins {
    alias(libs.plugins.kotlin.jvm)
    java
    alias(libs.plugins.teavm)
}

// The WebAssembly converter for the iPhone runtime (yorinapp/yorin apps/ios App/LocalExtensions/WasmConverter.swift):
// the extension host's own dex2jar code (DexConverter.kt, DexFallback.kt, compiled from extension-host/, one source of
// truth) plus an in-memory driver (BytesConverter), built by TeaVM into Wasm GC. Part of the build only when asked
// for (settings.gradle.kts): `:server:iosClasspath` writes it to server/build/ios/wasm, `:wasm-converter:iosBundle` to
// build/ios-wasm here: converter.wasm, converter.wasm-runtime.js and host-table.txt, the class hierarchy of exactly
// the runtime's jars (server/build/ios/lib) and the JDK's classes.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// The converter sources the extension host's JVM build uses, unchanged.
val sharedSources = tasks.register<Sync>("sharedSources") {
    from(rootProject.layout.projectDirectory.dir("extension-host/src/main/kotlin")) {
        include(
            "app/yorin/extensionhost/DexConverter.kt",
            "app/yorin/extensionhost/DexFallback.kt",
            "app/yorin/extensionhost/ExternalConverter.kt",
        )
    }
    into(layout.buildDirectory.dir("generated/extension-host"))
}
kotlin.sourceSets.main { kotlin.srcDir(sharedSources) }

// HostTable.java (src/hostTable): writes host-table.txt on the JVM.
val hostTableTool: SourceSet by sourceSets.creating {
    java.srcDir("src/hostTable/java")
}

dependencies {
    implementation(libs.dex2jar.translator)
    implementation(teavm.libs.jsoApis)
    "hostTableToolImplementation"(libs.dex2jar.translator)
}

teavm {
    wasmGC {
        mainClass.set("app.yorin.wasmconverter.Entry")
        targetFileName.set("converter.wasm")
        obfuscated.set(true)
        optimization.set(org.teavm.gradle.api.OptimizationLevel.AGGRESSIVE)
    }
}

// The iPhone runtime's jars, as `:server:iosClasspath` lays them out.
val iosLib = files(rootProject.layout.projectDirectory.dir("server/build/ios/lib")).builtBy(":server:iosClasspath")

val hostTable = tasks.register<JavaExec>("hostTable") {
    description = "Writes host-table.txt for the WebAssembly converter from the iOS runtime's jars and the JDK."
    val out = layout.buildDirectory.file("host-table/host-table.txt")
    val jars = iosLib.asFileTree.matching { include("*.jar") }
    inputs.files(jars)
    outputs.file(out)
    classpath = hostTableTool.runtimeClasspath
    mainClass.set("app.yorin.wasmconverter.HostTable")
    argumentProviders.add(
        CommandLineArgumentProvider {
            listOf(out.get().asFile.absolutePath) + jars.files.sortedBy { it.name }.map { it.absolutePath }
        },
    )
}

tasks.register<Sync>("iosBundle") {
    group = "distribution"
    description = "Builds the WebAssembly converter for the iPhone runtime into build/ios-wasm."
    // Both write to build/generated/teavm/wasm-gc.
    from(tasks.named("generateWasmGC"))
    from(tasks.named("copyWasmGCRuntime"))
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(hostTable)
    include("converter.wasm", "converter.wasm-runtime.js", "host-table.txt")
    into(layout.buildDirectory.dir("ios-wasm"))
}
