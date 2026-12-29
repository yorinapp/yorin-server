package ireader.core.prefs

// Fresh declaration of the IReader extension API (see ../source/Source.kt).

interface PreferenceStore {
    fun getString(key: String, defaultValue: String = ""): String
    fun getInt(key: String, defaultValue: Int = 0): Int
    fun getBoolean(key: String, defaultValue: Boolean = false): Boolean
    fun putString(key: String, value: String)
}
