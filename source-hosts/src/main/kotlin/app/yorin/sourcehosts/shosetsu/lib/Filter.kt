// Adapted from https://gitlab.com/shosetsuorg/kotlin-lib (app/shosetsu/lib/Filter.kt, Extensions.kt).
// Copyright (C) the Shosetsu developers. GNU General Public License v3.0 or later.
package app.yorin.sourcehosts.shosetsu.lib

/** A search filter or setting a Shosetsu script declares (`TextFilter(id, name)`, `DropdownFilter(...)`, ...). */
sealed class Filter<T> {
    abstract val id: Int
    abstract val name: String
    abstract var state: T

    data class Header(override val name: String) : Filter<Unit>() {
        override var state: Unit = Unit
        override val id: Int = -1
    }

    object Separator : Filter<Unit>() {
        override var state: Unit = Unit
        override val id: Int = -1
        override val name: String = ""
    }

    data class Text(override val id: Int, override val name: String, override var state: String = "") : Filter<String>()

    data class Password(override val id: Int, override val name: String, override var state: String = "") :
        Filter<String>()

    data class Switch(override val id: Int, override val name: String, override var state: Boolean = false) :
        Filter<Boolean>()

    data class Checkbox(override val id: Int, override val name: String, override var state: Boolean = false) :
        Filter<Boolean>()

    data class TriState(override val id: Int, override val name: String, override var state: Int = STATE_IGNORED) :
        Filter<Int>() {
        companion object {
            const val STATE_IGNORED = 0
            const val STATE_INCLUDE = 1
            const val STATE_EXCLUDE = 2
        }
    }

    data class Dropdown(
        override val id: Int,
        override val name: String,
        val choices: List<String>,
        override var state: Int = 0,
    ) : Filter<Int>()

    data class RadioGroup(
        override val id: Int,
        override val name: String,
        val choices: List<String>,
        override var state: Int = 0,
    ) : Filter<Int>()

    data class FList(
        override val name: String,
        val filters: List<Filter<*>>,
        override var state: Map<Int, Any> = filters.mapify(),
    ) : Filter<Map<Int, Any>>() {
        override val id: Int = -1
    }

    data class Group<T>(
        override val name: String,
        val filters: List<Filter<T>>,
        override var state: Map<Int, T> = filters.mapifyS(),
    ) : Filter<Map<Int, T>>() {
        override val id: Int = -1
    }
}

/** Each filter's id and value (a list's or a group's members by their own ids), as scripts read them from `data`. */
fun List<Filter<*>>.mapify(): Map<Int, Any> = HashMap<Int, Any>().apply {
    this@mapify.forEach {
        when (val state = it.state) {
            is Map<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                putAll(state as Map<out Int, Any>)
            }
            Unit -> Unit
            null -> Unit
            else -> this[it.id] = state
        }
    }
}

fun <T> List<Filter<T>>.mapifyS(): Map<Int, T> = HashMap<Int, T>().apply {
    this@mapifyS.forEach {
        when (val state = it.state) {
            is Map<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                putAll(state as Map<out Int, T>)
            }
            else -> this[it.id] = state
        }
    }
}
