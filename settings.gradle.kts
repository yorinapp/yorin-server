pluginManagement {
    repositories {
        gradlePluginPortal()
        google {
            content {
                includeGroupByRegex("com\\.android(\\..*)?")
                includeGroupByRegex("com\\.google\\..*")
                includeGroupByRegex("androidx\\..*")
            }
        }
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // AndroidX (androidx.annotation is a dependency of CloudStream's library), apksig, D8 (r8), the Android
        // Gradle plugin's tools and Material are published on Google's repository only.
        google {
            content {
                includeGroupByRegex("androidx\\..*")
                includeGroupByRegex("com\\.android(\\..*)?")
                includeGroupByRegex("com\\.google\\.android\\..*")
                includeGroup("com.google.testing.platform")
            }
        }
        mavenCentral()
        // CloudStream's library, NiceHttp and NewPipeExtractor are published on JitPack only.
        maven("https://jitpack.io") {
            content { includeGroupByRegex("com\\.github\\..*") }
        }
    }
}

rootProject.name = "yorin-server"
include(":android-standins", ":android-compat", ":engine", ":source-hosts", ":extension-host", ":server")

// The Android add-on (android-addon/, the APK `YorinCloudStream.apk`) needs the Android SDK, the server doesn't.
// It is part of the build when an SDK is set (ANDROID_HOME or ANDROID_SDK_ROOT) or with -Pyorin.android=true, and
// left out with -Pyorin.android=false, so `./gradlew :server:...` works on a machine without an SDK.
val androidFlag = providers.gradleProperty("yorin.android").orNull
val androidSdk = providers.environmentVariable("ANDROID_HOME").orElse(providers.environmentVariable("ANDROID_SDK_ROOT")).orNull
if (androidFlag == "true" || (androidFlag != "false" && androidSdk != null)) {
    include(":android-addon", ":android-addon:compat", ":android-addon:example-extension")
}

// The WebAssembly converter for the iPhone runtime (wasm-converter/, TeaVM). Only when asked for: with
// -Pyorin.wasm=true, or when the tasks named include the iPhone runtime (`:server:iosClasspath`, which then writes it
// to server/build/ios/wasm) or the module itself; -Pyorin.wasm=false leaves it out.
val wasmFlag = providers.gradleProperty("yorin.wasm").orNull
val wasmRequested = gradle.startParameter.taskNames.any {
    it.removePrefix(":") == "server:iosClasspath" || it == "iosClasspath" || it.contains("wasm-converter")
}
if (wasmFlag == "true" || (wasmFlag != "false" && wasmRequested)) {
    include(":wasm-converter")
}
