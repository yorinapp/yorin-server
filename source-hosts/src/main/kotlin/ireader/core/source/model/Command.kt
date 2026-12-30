// Adapted from https://github.com/IReaderorg/IReader (source-api 1.4.0, the API IReader extensions are built
// against). Copyright IReader contributors, Apache License 2.0; files that carry the Tachiyomi notice below are
// MPL-2.0. Changed for Yorin: no Android annotations, the platform parts are the host's.

package ireader.core.source.model

sealed class Command<V>(val name: String, val initialValue: V) {

    /**
     * The value of this command, with the initial value set.
     */
    var value = initialValue

    open class Fetchers(open val url: String = "", open val html: String = "") : Command<String>(url, html) {
        fun hasUrl(): Boolean = url.isNotBlank()
        fun hasHtml(): Boolean = html.isNotBlank()
        fun isValid(): Boolean = hasUrl() || hasHtml()
    }

    /**
     * Whether this command has been updated. If this method returns true, the catalog won't receive
     * this command when performing an operation.
     */
    open fun isDefaultValue(): Boolean {
        return value == initialValue
    }
    
    /**
     * Reset command to initial value
     */
    fun reset() {
        value = initialValue
    }

    object Detail {
        open class Fetch(override val url: String = "", override val html: String = "") : Fetchers(url, html)
    }

    object Content {
        open class Fetch(override val url: String = "", override val html: String = "") : Fetchers(url, html)
    }

    object Explore {
        open class Fetch(override val url: String = "", override val html: String = "") : Fetchers(url, html)
    }

    object Chapter {
        class Note(name: String) : Command<Unit>(name, Unit)
        open class Text(name: String, value: String = "") : Command<String>(name, value)
        open class Select(
            name: String,
            val options: Array<String>,
            value: Int = 0
        ) : Command<Int>(name, value)

        open class Fetch(override val url: String = "", override val html: String = "") : Fetchers(url, html)
    }
}
