plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
}

// What CloudStream extensions link against besides the library and the android.* stand-ins (android-standins): the
// app-side CloudStream classes they call (Plugin, CloudStreamApp, DataStore ...) rebuilt for the JVM, and the
// Android-named file facades of CloudStream's library.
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

dependencies {
    api(project(":android-standins"))
    api(libs.cloudstream.library)
    api(libs.nicehttp)
    api(libs.jackson.module.kotlin)
    api(libs.kotlinx.coroutines.core)
    api(libs.jsoup)
    api(libs.gson)
    api(libs.androidx.annotation)

    testImplementation(libs.junit)

}
