package com.prism.music.data.dedup

/** The five places a duplicate can be hidden, each deduplicated independently of the others. */
enum class DedupScope(val setting: String) {
    SONGS("songs"),
    ALBUMS("albums"),
    PLAYLISTS("playlists"),
    LOCAL_FILES("local_files"),
    DOWNLOADS("downloads"),
}

/**
 * Resolution of the global default and a page's override. An absent override means "Inherit global setting"; changing
 * the global default leaves every stored override untouched.
 */
object DedupSettingsLogic {
    fun enabled(scope: DedupScope, global: Boolean, overrides: Map<String, Boolean>): Boolean =
        overrides[scope.setting] ?: global

    fun override(scope: DedupScope, overrides: Map<String, Boolean>): Boolean? = overrides[scope.setting]

    fun withOverride(scope: DedupScope, overrides: Map<String, Boolean>, value: Boolean?): Map<String, Boolean> =
        if (value == null) overrides - scope.setting else overrides + (scope.setting to value)

    /** The stored "scope:true,scope2:false" string, as a map. */
    fun parse(raw: String): Map<String, Boolean> = raw.split(',').mapNotNull { part ->
        val bits = part.split(':', limit = 2)
        if (bits.size == 2) bits[0] to (bits[1] == "true") else null
    }.toMap()
}
