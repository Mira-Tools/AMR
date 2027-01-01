package org.qaqrevival.amr.engine

import kotlinx.serialization.Serializable

/** Where the pristine copy of a replaced bundle came from. */
@Serializable
enum class OriginalLocation { DOWNLOADED, APK }

@Serializable
data class AppliedBundle(
    val logical: String,
    /** File name under `Bundles/` at the time of writing (may carry a content tag). */
    val physical: String,
    val originalMd5: String,
    val originalSize: Long,
    val originalLocation: OriginalLocation = OriginalLocation.DOWNLOADED,
    val outputMd5: String,
    val outputSize: Long,
    val outputModified: Long = 0,
    /** `versionId:fileSha1` of every version the file was built from. */
    val layers: List<String>,
    val versionId: String,
    val appliedAt: Long,
    val warnings: List<String> = emptyList(),
    /** A per-bundle choice, independent of the versions laid over the file. */
    val enhancedPages: Int = 0,
    /** [HD_VERSION] since pages are enlarged by a model. What older versions enlarged is thrown out again. */
    val enhancementVersion: Int = 0,
    /** The model the pages were made with. */
    val hdModel: String? = null,
    /** Pages that were not ready when the file was written. The file is complete without them. */
    val hdWaiting: Int = 0,
    val excludedParts: Set<String> = emptySet(),
    val revision: String? = null,
    /** Older dynamic artwork could still carry the Mod editor's version. */
    val gameSpineVersion: Boolean = false,
    /** Whole-bundle additions were included in their owning containers' preload lists. */
    val preloadAdditions: Boolean = false,
    /**
     * Whether the nodes of each prefab in the file are all of one version. Null for what was written before that
     * was seen to; false once such a file was found to mix two, which the game does not survive loading.
     */
    val wholeNodes: Boolean? = null,
    /** False when a mod's textures went in as whole `.astc` files, which the game draws out of place. Null until it was looked at. */
    val plainTextures: Boolean? = null,
    /** Enlarged pages were stored with room for every level the game reads. Without it a picture can stay empty. */
    val wholeLevels: Boolean = false,
) {
    /** Enlarged without a model, which only took up space. */
    val oldHd: Boolean get() = enhancedPages > 0 && enhancementVersion < HD_VERSION
    /** To be written again with the same pages. */
    val cutLevels: Boolean get() = enhancedPages > 0 && !oldHd && !wholeLevels
}

/** Raised when enlarged pages have to be made again whatever their model. */
internal const val HD_VERSION = 3

@Serializable
data class AppliedState(
    val server: String = "",
    val versionId: String = "",
    val apkVersionCode: Long = 0,
    val bundles: Map<String, AppliedBundle> = emptyMap(),
    val checkedAt: Long = 0,
    /**
     * Originals this app put back, by logical path with the time the file was written. Such a
     * file is still owned by the app's helper rather than the game, like a replaced one; this
     * is how the two are told apart without reading the file again.
     */
    val returned: Map<String, Long> = emptyMap(),
    /** Originals explicitly prepared for HD, retained even while the master switch is off. */
    val qualityPaths: Set<String> = emptySet(),
    /** The [HD_VERSION] they were prepared for. */
    val qualityVersion: Int = 0,
) {
    /** Those of [qualityPaths] that still count: what was enlarged without a model is the game's again. */
    val artwork: Set<String> get() = if (qualityVersion >= HD_VERSION) qualityPaths else bundles.filterValues { it.enhancementVersion >= HD_VERSION }.keys.intersect(qualityPaths)
}

data class UpdateReport(
    val oldVersion: String,
    val newVersion: String,
    val apkChanged: Boolean,
    /** Bundles the game replaced since this app wrote them. */
    val overwritten: List<String>,
    /** Versions in use whose files are not in effect. */
    val affectedMods: List<String>,
    /** Bundles this app manages that the current game no longer lists. */
    val missing: List<String>,
    /** Versions in use for a bundle the current game does not have at all; they cannot take effect. */
    val absent: List<String> = emptyList(),
    /** Identity of the check, so incremental checks cannot reuse another client's results. */
    val checkedServer: String? = null,
    val checkedApkVersion: Long? = null,
    /** Files whose installed combination differs from the user's current selection. */
    val selectionChanges: List<String> = emptyList(),
    /** Versions in use whose files the game can crash on, as an older version of this app put them together. */
    val crashing: List<String> = emptyList(),
    /** How many files those are in; the other parts of such a file are as they should be. */
    val crashingFiles: Int = 0,
) {
    val versionChanged: Boolean get() = oldVersion.isNotEmpty() && oldVersion != newVersion
    val needsRepair: Boolean get() = overwritten.isNotEmpty() || affectedMods.isNotEmpty() || selectionChanges.isNotEmpty()
}
