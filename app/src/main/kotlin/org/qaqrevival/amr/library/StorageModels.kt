package org.qaqrevival.amr.library

/** What the app keeps on the phone, in bytes. */
data class StorageReport(
    /** The library by [ContentTypes] key, pictures included. */
    val types: Map<String, Long> = emptyMap(),
    /** The game's own files, saved before they were replaced. */
    val originals: Long = 0,
    /** Versions a newer one took the place of on import; the imports page lists them. */
    val replaced: Long = 0,
    /** Thumbnails, pictures and what imports left behind; made again when needed. */
    val cache: Long = 0,
    /** Enlarged pages kept for the next time. */
    val hd: Long = 0,
    /** The library as an older version of the app kept it. */
    val oldLibrary: Long = 0,
    val free: Long = 0,
    /** Each version's folder. */
    val mods: Map<String, Long> = emptyMap(),
) {
    val library: Long get() = types.values.sum()
    val total: Long get() = library + originals + replaced + cache + hd + oldLibrary
}

/** Versions that hold the same content for the same parts, the ones to keep first. */
fun duplicateMods(mods: List<LibraryMod>): List<List<LibraryMod>> = mods
    .filter { it.info.file.sha1.isNotEmpty() }
    .groupBy { Triple(it.info.file.logical?.lowercase() ?: it.info.file.origin, it.info.parts.sorted(), it.info.file.sha1) }
    .values.filter { it.size > 1 }
    .map { list -> list.sortedWith(compareByDescending<LibraryMod> { it.inUse }.thenByDescending { it.info.pinned }.thenBy { it.info.importedAt }) }

/** Versions not in use since [usage] began to note it, the ones waiting longest first. */
fun unusedMods(mods: List<LibraryMod>, usage: UsageLog): List<LibraryMod> =
    mods.filter { !it.inUse && it.id !in usage.last }.sortedBy { it.info.importedAt }
