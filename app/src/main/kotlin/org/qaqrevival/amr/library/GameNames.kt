package org.qaqrevival.amr.library

import org.qaqrevival.amr.catalog.manifestInfo
import org.qaqrevival.amr.engine.GameSession
import org.qaqrevival.amr.unity.ark.ResourceManifest
import java.lang.ref.SoftReference

/** The names the game's own list of assets gives, with the bundle that holds each. */
internal class GameNames {
    class Asset(val bundle: String, val path: String) {
        val stem: String get() = ResourceManifest.stem(path)
        /** Folder names on the way to the asset, in lower case, those of its bundle included. */
        val folders: Set<String> by lazy {
            (path.lowercase().split('/').dropLast(1) + bundle.removeSuffix(".ab").split('/')).filterTo(HashSet()) { it.isNotEmpty() }
        }
    }

    private var bytes: Pair<String, SoftReference<ByteArray>>? = null

    /** Every asset called one of [stems] (lower case, no extension) that the current game has. */
    fun find(game: GameSession, stems: Set<String>): List<Asset> {
        if (stems.isEmpty()) return emptyList()
        val version = "${game.server}|${game.index.versionId}|${game.index.manifestName}"
        val data = bytes?.takeIf { it.first == version }?.second?.get()
            ?: runCatching { game.originals.read(game.index.manifestInfo()) }.getOrNull()?.also { bytes = version to SoftReference(it) }
            ?: return emptyList()
        val found = ResourceManifest.parse(data, includeAsset = { ResourceManifest.stem(it) in stems }) { it.endsWith(".ab") }
        return found.assetsByBundle.flatMap { (bundle, paths) -> paths.map { Asset(bundle, it) } }.filter { game.index.resolve(it.bundle) != null }
    }
}
