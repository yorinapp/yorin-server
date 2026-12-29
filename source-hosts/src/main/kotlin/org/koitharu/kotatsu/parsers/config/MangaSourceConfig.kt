package org.koitharu.kotatsu.parsers.config

// Fresh declaration of the Kotatsu parser API surface (see ../MangaLoaderContext.kt).

interface MangaSourceConfig {
    operator fun <T> get(key: ConfigKey<T>): T
}

sealed class ConfigKey<T>(val key: String) {
    abstract val defaultValue: T

    class Domain(vararg val presetValues: String) : ConfigKey<String>("domain") {
        override val defaultValue: String get() = presetValues.first()
    }

    class ShowSuspiciousContent(override val defaultValue: Boolean) : ConfigKey<Boolean>("show_suspicious")

    class UserAgent(override val defaultValue: String) : ConfigKey<String>("user_agent")
}
