package org.qaqrevival.amr.library

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/**
 * The contents of an archive of versions, in words any manager can read; `docs/preset-exchange.md`
 * describes it. It is the archive's first entry. Each [Item] is a folder with the bundle, AMR's own
 * record (`version.json`) and `previews/`.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class PackManifest(
    @EncodeDefault val format: String = FORMAT,
    @EncodeDefault val version: Int = 1,
    val app: String = "",
    val time: String = "",
    val mods: List<Item> = emptyList(),
) {
    @Serializable
    data class Item(
        val folder: String,
        val name: String,
        val author: String = "",
        val note: String = "",
        val tags: List<String> = emptyList(),
        val link: String = "",
        /** The game file the bundle is for, and the parts of it this version has. */
        val bundle: String = "",
        val parts: List<String> = emptyList(),
        /** The bundle's name in [folder]. It holds the listed parts and nothing else when [cut]. */
        val file: String,
        val size: Long = 0,
        val sha1: String = "",
        val cut: Boolean = false,
        /** SHA-1 of the bundle this was cut from, as it was imported. */
        val source: String = "",
        val previews: List<String> = emptyList(),
    )

    companion object {
        const val FORMAT = "arknights-mods"
        const val NAME = "pack.json"
        const val PRESETS = "presets.json"
    }
}

/** What an archive brought: the versions put into the library and those it had, by the id each has in the archive. */
class PackResult(
    val added: List<ModInfo>, val known: Map<String, String>, val failed: List<String>, val presets: List<Preset>,
    private val renamed: Map<String, String>,
) {
    /** The id here of a version that is [id] in the archive. */
    fun idOf(id: String): String? = known[id] ?: renamed[id]
}

/** The folder the library is backed up to, as the storage page shows it. */
@Serializable
data class BackupPlace(val uri: String = "", val name: String = "", val time: Long = 0, val mods: Int = 0, val bytes: Long = 0)
