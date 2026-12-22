plugins {
    alias(libs.plugins.android.application)
}

// The Yorin CloudStream add-on for Android (APK `YorinCloudStream.apk`, id app.yorin.cloudstream): the shared engine
// (:engine) on Android, with CloudStream's library-android, the Android app-side classes (compat/), plugin loading
// through PathClassLoader and the bridge (content provider, bound service, NanoHTTPD on 127.0.0.1).
// Imported from yorinapp/yorin-cloudstream at c90fa76a5ddd0b3e0fa5fed1e6de25cd4d2225c3 (README.md).

val nightly = providers.gradleProperty("yorin.nightly").orNull == "true"

android {
    namespace = "app.yorin.cloudstream"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "app.yorin.cloudstream" + if (nightly) ".nightly" else ""
        minSdk = 23
        targetSdk = 36
        versionCode = 5
        versionName = "1.0.4" + if (nightly) "-nightly" else ""
        buildConfigField("boolean", "NIGHTLY", nightly.toString())
    }

    buildFeatures {
        buildConfig = true
    }

    // Release signing comes from the environment only (YORIN_SIGNING_STORE_FILE, _STORE_PASSWORD, _KEY_ALIAS,
    // _KEY_PASSWORD); the values are never in the repository. Without them the release APK is left unsigned (debug
    // builds use the debug key).
    val signingStore = providers.environmentVariable("YORIN_SIGNING_STORE_FILE").orNull
    signingConfigs {
        if (signingStore != null) {
            create("release") {
                storeFile = file(signingStore)
                storePassword = providers.environmentVariable("YORIN_SIGNING_STORE_PASSWORD").orNull
                keyAlias = providers.environmentVariable("YORIN_SIGNING_KEY_ALIAS").orNull
                keyPassword = providers.environmentVariable("YORIN_SIGNING_KEY_PASSWORD").orNull
            }
        }
    }

    buildTypes {
        release {
            // Extensions link against CloudStream's classes by name: nothing may be renamed or removed.
            isMinifyEnabled = false
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/INDEX.LIST",
                "/META-INF/DEPENDENCIES",
                "/META-INF/LICENSE*",
                "/META-INF/NOTICE*",
                "/META-INF/*.kotlin_module",
                "DebugProbesKt.bin",
            )
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
        optIn.add("com.lagradost.cloudstream3.InternalAPI")
        optIn.add("com.lagradost.cloudstream3.Prerelease")
    }
}

// The engine is built against CloudStream's library-jvm; on Android, compat/ brings library-android, which has the
// same classes.
configurations.configureEach {
    exclude(group = "com.github.recloudstream.cloudstream", module = "library-jvm")
}

dependencies {
    implementation(project(":engine"))
    implementation(project(":android-addon:compat"))
    implementation(libs.nanohttpd)

    // FakeService and FakeApi, shared with the engine's tests.
    testImplementation(testFixtures(project(":engine")))
    testImplementation(libs.junit)
}
