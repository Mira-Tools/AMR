package org.qaqrevival.amr.unity.ark

import org.qaqrevival.amr.unity.io.UnityFormatException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Arknights bundle naming rules. */
object LogicalPath {
    /** Since 26-11-22 about half of the bundles carry a 6-hex content tag: `avatar_hub.ac3494.ab`. */
    fun of(physical: String): String {
        val path = normalizeSeparators(physical)
        return if (hasTag(path)) path.removeRange(path.length - 10, path.length - 3) else path
    }

    fun normalizeSeparators(path: String): String =
        if ('\\' !in path && !path.startsWith('/')) path else path.replace('\\', '/').trimStart('/')

    fun hasTag(physical: String): Boolean {
        val dot = physical.length - 10
        if (dot < 0 || physical[dot] != '.' || !physical.endsWith(".ab", ignoreCase = true)) return false
        for (i in dot + 1 until dot + 7) {
            val c = physical[i]
            if (c !in '0'..'9' && c !in 'a'..'f' && c !in 'A'..'F') return false
        }
        return true
    }

    /** Operator id in a path, e.g. `char_002_amiya`. */
    private val characterId = Regex("""char_\d+_[a-z0-9]+""", RegexOption.IGNORE_CASE)

    /** Story portraits name the operator without `char`: `avg_252_bibeak_1` is `char_252_bibeak`; NPCs (`avg_npc_…`) are no one's. */
    private val storyId = Regex("""(?<![a-z0-9])avg_(\d+_[a-z0-9]+)""", RegexOption.IGNORE_CASE)

    fun characterIds(text: String): Set<String> =
        characterId.findAll(text).map { it.value.lowercase() }.toSet() +
            storyId.findAll(text).map { "char_" + it.groupValues[1].lowercase() }
}

/**
 * Torappu `ResourceManifest`: a 128-byte signature followed by a FlatBuffer with
 * `bundles: [BundleMeta{name}]` and `assetToBundleList: [AssetToBundleMeta{bundleIndex, path}]`.
 */
class ResourceManifest(
    /** Physical bundle names in manifest order. */
    val bundles: List<String>,
    /** Logical bundle path (lower case) to the asset paths it holds. */
    val assetsByBundle: Map<String, List<String>>,
) {
    /** Asset path (lower case) to logical bundle path. */
    val bundleByAsset: Map<String, String> by lazy {
        val map = HashMap<String, String>()
        for ((bundle, assets) in assetsByBundle) for (asset in assets) map[asset.lowercase()] = bundle
        map
    }

    companion object {
        private const val SIGNATURE_SIZE = 128

        /** The name an asset's own objects usually have: its file name in lower case, without the extension. */
        fun stem(path: String): String = path.substring(path.lastIndexOf('/') + 1).substringBeforeLast('.').lowercase()

        fun parse(
            bytes: ByteArray, includeAsset: (String) -> Boolean = { true }, includeBundle: (String) -> Boolean = { true },
        ): ResourceManifest {
            if (bytes.size <= SIGNATURE_SIZE + 8) throw UnityFormatException("Manifest too small")
            val buf = ByteBuffer.wrap(bytes, SIGNATURE_SIZE, bytes.size - SIGNATURE_SIZE).slice().order(ByteOrder.LITTLE_ENDIAN)
            val root = buf.getInt(0)
            fun field(table: Int, slot: Int): Int {
                val vtable = table - buf.getInt(table)
                val vtableSize = buf.getShort(vtable).toInt() and 0xFFFF
                val offset = 4 + 2 * slot
                return if (offset < vtableSize) buf.getShort(vtable + offset).toInt() and 0xFFFF else 0
            }
            fun string(table: Int, slot: Int): String? {
                val o = field(table, slot)
                if (o == 0) return null
                val p = table + o + buf.getInt(table + o)
                val length = buf.getInt(p)
                if (length < 0 || length > buf.limit() - p - 4) throw UnityFormatException("Bad manifest string")
                return String(bytes, SIGNATURE_SIZE + p + 4, length, Charsets.UTF_8)
            }
            // Iterate vector positions as primitive ints. Asset lists commonly
            // contain over 200,000 entries, most of which are filtered out.
            fun tables(table: Int, slot: Int): IntProgression {
                val o = field(table, slot)
                if (o == 0) return IntRange.EMPTY
                val vector = table + o + buf.getInt(table + o)
                val count = buf.getInt(vector)
                val start = vector + 4
                if (count !in 0..10_000_000 || count > (buf.limit() - start) / 4) {
                    throw UnityFormatException("Bad manifest vector")
                }
                return (start until start + count * 4 step 4)
            }
            fun int(table: Int, slot: Int): Int {
                val o = field(table, slot)
                return if (o == 0) 0 else buf.getInt(table + o)
            }
            val bundleNames = ArrayList<String>()
            val selected = ArrayList<String?>()
            for (q in tables(root, 1)) {
                val name = string(q + buf.getInt(q), 0).orEmpty()
                bundleNames.add(name)
                selected.add(LogicalPath.of(name).lowercase().takeIf(includeBundle))
            }
            val assets = LinkedHashMap<String, MutableList<String>>()
            for (q in tables(root, 2)) {
                val entry = q + buf.getInt(q)
                val index = int(entry, 1)
                val bundle = selected.getOrNull(index) ?: continue
                val path = string(entry, 3) ?: continue
                if (path.isEmpty() || bundle.isEmpty() || !includeAsset(path)) continue
                assets.getOrPut(bundle) { ArrayList() } += path
            }
            return ResourceManifest(bundleNames, assets)
        }
    }
}
