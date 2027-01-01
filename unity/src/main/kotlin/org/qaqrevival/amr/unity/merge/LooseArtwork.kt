package org.qaqrevival.amr.unity.merge

import org.qaqrevival.amr.unity.assets.*
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.io.FormatReason
import org.qaqrevival.amr.unity.io.UnityFormatException
import org.qaqrevival.amr.unity.serialized.SerializedFile
import org.qaqrevival.amr.unity.serialized.int
import org.qaqrevival.amr.unity.serialized.long
import org.qaqrevival.amr.unity.serialized.map
import org.qaqrevival.amr.unity.serialized.string
import kotlin.math.abs
import kotlin.math.roundToInt

/** Names from a single source directory. Keep stages, crop suffixes and directions distinct. */
object LooseArtwork {
    private val operator = Regex("""char_\d+_[a-z0-9]+""")
    private val name = Regex("""(?:build_|front_|back_)?char_\d+_[a-z0-9]+(?:_[a-z0-9_+\-]+)?""")
    private val mask = Regex("""(\[alph[ae]\]|_alpha)$""")
    private val exported = Regex("""(char_\d+_[a-z0-9]+)__texture_(\1_.+)""")

    fun normalize(value: String) = value.lowercase().replace('#', '_').replace('@', '_').removePrefix("illust_")
    fun isMask(value: String) = mask.containsMatchIn(normalize(value))
    /** The picture a mask belongs to, in the spelling names are compared in. */
    fun unmasked(value: String) = normalize(value).replace(mask, "")
    fun indirect(value: String) = exported.matches(normalize(value).replace(mask, ""))
    fun key(stem: String): String? {
        val raw = normalize(stem)
        val bare = raw.replace(mask, "")
        val alias = exported.matchEntire(bare)
        if (alias != null) return if (isMask(stem)) alias.groupValues[2] else null
        return bare.takeIf { name.matches(it) }
    }

    fun candidates(key: String): List<String> {
        val id = operator.find(key)?.value ?: return emptyList()
        return listOf("chararts/$id.ab", "skinpack/$id.ab")
    }

    /** A texture name alone is not an identity. Follow the material and skeleton references. */
    internal fun keys(pages: Pages): Map<String, List<Page>> {
        val found = mutableMapOf<String, MutableList<Page>>()
        for (page in pages.entries.values) {
            if (page.mask in pages.shared || !page.primary) continue
            val spine = page.spine
            val stem = if (spine == null) {
                normalize(pages.names.getValue(page.id)).takeIf { it.startsWith("char_") } ?: continue
            } else {
                if (spine.pages.size != 1) continue
                val role = when (spine.role) {
                    SpineRole.FRONT, SpineRole.BATTLE -> "front_"
                    SpineRole.BACK -> "back_"
                    SpineRole.BASE -> "build_"
                    else -> continue
                }
                role + normalize(spine.name).removePrefix(role)
            }
            if (name.matches(stem)) found.getOrPut(stem) { mutableListOf() } += page
        }
        return found
    }

    fun available(bundle: BundleFile, logical: String): Set<String> {
        val node = bundle.serializedNodes.singleOrNull() ?: throw UnityFormatException("Ambiguous artwork layout")
        val file = SerializedFile.read(node.data)
        val pages = Pages(file, bundle.resourceMap())
        if (file.targetPlatform != 13 || logical.lowercase() != pages.name) throw UnityFormatException("Unexpected Android artwork bundle")
        return keys(pages).keys
    }

    class Pixels(val width: Int, val height: Int, val argb: IntArray, val hasAlpha: Boolean = true) {
        init {
            require(width in 1..8192 && height in 1..8192 && width.toLong() * height == argb.size.toLong() &&
                argb.size <= TextureQuality.MAX_PIXELS)
        }
    }

    class Input(
        val key: String,
        val read: () -> Pixels,
        val mask: (() -> Pixels)? = null,
        val inferred: Boolean = false,
        val skeleton: (() -> ByteArray)? = null,
        val atlas: (() -> ByteArray)? = null,
        /** The key is the name of a texture or sprite as the game spells it, not that of an operator's picture. */
        val named: Boolean = false,
        /** A page of a model whose atlas comes along: it has the size that atlas needs, whatever the game's has. */
        val free: Boolean = false,
    )

    /**
     * The game's bundle with the pictures in it, and the textures that are new.
     *
     * @param transferable the textures alone say what changed, so they can be moved into a later
     *   version of the bundle by their names. Not so where a mask belongs to several pictures.
     */
    data class Prepared(val bytes: ByteArray, val textures: Set<Long>, val transferable: Boolean)

    /** A sprite's place in its texture, in pixels from the top left, and what it was before its empty border was cut off. */
    internal class Region(val texture: Long, val x: Int, val y: Int, val w: Int, val h: Int, val fullW: Int, val fullH: Int, val offX: Int, val offY: Int) {
        /** The texture holds more than this sprite. */
        fun sheet(texture: TextureData) = fullW != texture.width || fullH != texture.height
    }

    /** Exported names keep their marks or lose them to what a file name allows. */
    private fun plain(value: String) = value.lowercase().replace('#', '_').replace('@', '_')

    private fun regions(file: SerializedFile, name: String): List<Region> = file.objects.filter { it.classId == ClassId.SPRITE }.mapNotNull { info ->
        val value = ParsedObject(file, info).value
        if (plain(value.string("m_Name")) != plain(name)) return@mapNotNull null
        val data = value.map("m_RD") ?: return@mapNotNull null
        fun Map<String, Any?>?.number(key: String) = (this?.get(key) as? Number)?.toFloat() ?: 0f
        val rect = data.map("textureRect")
        val full = value.map("m_Rect")
        val offset = data.map("textureRectOffset")
        val texture = data.map("texture")?.takeIf { it.int("m_FileID") == 0 }?.long("m_PathID") ?: return@mapNotNull null
        val height = file.objectByPathId(texture)?.let { ParsedObject(file, it).metadata.int("m_Height") } ?: return@mapNotNull null
        val settings = data.int("settingsRaw")
        if (settings and 1 != 0 && settings shr 2 and 15 != 0) throw UnityFormatException("$name: Rotated sprite", reason = FormatReason.INCOMPATIBLE)
        val w = rect.number("width").roundToInt()
        val h = rect.number("height").roundToInt()
        val fullH = full.number("height").roundToInt()
        Region(texture, rect.number("x").roundToInt(), height - rect.number("y").roundToInt() - h, w, h,
            full.number("width").roundToInt(), fullH, offset.number("x").roundToInt(), fullH - offset.number("y").roundToInt() - h)
    }

    /** What the bundle has by the name of [input]: a texture of its own, or a sprite that may share one. */
    internal fun locate(pages: Pages, file: SerializedFile, input: Input): Pair<Page, Region?> {
        fun fail(why: String): Nothing = throw UnityFormatException("$why ${input.key}", reason = FormatReason.NO_TARGET)
        if (!input.named) return (keys(pages)[input.key]?.singleOrNull() ?: fail("Missing or ambiguous texture")) to null
        fun page(id: Long) = pages.entries[id] ?: fail("Unsupported use of texture")
        val textures = pages.names.filterValues { plain(it) == plain(input.key) }.keys
            // A name that is spelt just so wins over one that only looks alike.
            .let { ids -> ids.filter { pages.names[it].equals(input.key, true) }.ifEmpty { ids } }
        val regions = regions(file, input.key)
        // The usual case: a texture and the one sprite that shows it, both by the same name.
        val texture = textures.singleOrNull()
        if (texture != null && regions.all { it.texture == texture }) return page(texture) to regions.singleOrNull()
        val region = regions.singleOrNull() ?: fail(if (textures.isEmpty() && regions.isEmpty()) "Missing texture" else "Ambiguous texture")
        if (textures.isNotEmpty() && region.texture !in textures) fail("Ambiguous texture")
        return page(region.texture) to region
    }

    /** Averages what falls into a pixel when shrinking, blends between pixels when growing; colours weigh as much as they cover. */
    internal fun resize(source: Pixels, width: Int, height: Int): Pixels {
        if (source.width == width && source.height == height) return source
        fun weights(from: Int, to: Int): Array<Pair<Int, FloatArray>> {
            val scale = from.toFloat() / to
            val radius = maxOf(scale, 1f)
            return Array(to) { i ->
                val centre = (i + 0.5f) * scale - 0.5f
                val first = kotlin.math.ceil(centre - radius).toInt()
                val last = kotlin.math.floor(centre + radius).toInt()
                val values = FloatArray(last - first + 1) { maxOf(0f, 1f - abs(first + it - centre) / radius) }
                val sum = values.sum()
                first to FloatArray(values.size) { values[it] / sum }
            }
        }
        val across = weights(source.width, width)
        val down = weights(source.height, height)
        // Rows of the source, already at the new width: alpha and colours times alpha.
        val rows = HashMap<Int, FloatArray>()
        fun row(y: Int) = rows.getOrPut(y) {
            val out = FloatArray(width * 4)
            for (x in 0 until width) {
                val (first, share) = across[x]
                for (k in share.indices) {
                    val p = source.argb[y * source.width + (first + k).coerceIn(0, source.width - 1)]
                    val a = (p ushr 24) * share[k]
                    out[x * 4] += a
                    out[x * 4 + 1] += (p ushr 16 and 255) * a
                    out[x * 4 + 2] += (p ushr 8 and 255) * a
                    out[x * 4 + 3] += (p and 255) * a
                }
            }
            out
        }
        val result = IntArray(width * height)
        val sum = FloatArray(width * 4)
        for (y in 0 until height) {
            val (first, share) = down[y]
            sum.fill(0f)
            for (k in share.indices) {
                val line = row((first + k).coerceIn(0, source.height - 1))
                for (i in sum.indices) sum[i] += line[i] * share[k]
            }
            rows.keys.removeAll { it < first }
            for (x in 0 until width) {
                val a = sum[x * 4]
                fun channel(i: Int) = if (a <= 0f) 0 else (sum[x * 4 + i] / a).roundToInt().coerceIn(0, 255)
                result[y * width + x] = (a.roundToInt().coerceIn(0, 255) shl 24) or (channel(1) shl 16) or (channel(2) shl 8) or channel(3)
            }
        }
        return Pixels(width, height, result, source.hasAlpha)
    }

    private fun Pixels.part(x: Int, y: Int, w: Int, h: Int): Pixels {
        val out = IntArray(w * h)
        for (row in 0 until h) argb.copyInto(out, row * w, (y + row) * width + x, (y + row) * width + x + w)
        return Pixels(w, h, out, hasAlpha)
    }

    /** Within what rounding to whole pixels costs. */
    private fun sameShape(w: Int, h: Int, ow: Int, oh: Int) = abs(w.toLong() * oh - h.toLong() * ow) <= maxOf(w, h, ow, oh)

    internal fun prepare(pages: Pages, page: Page, input: Input, codec: TextureCodec, region: Region? = null, sheet: Surface? = null): Surface? {
        fun fail(reason: String): Nothing = throw UnityFormatException("${input.key}: $reason", reason = FormatReason.INCOMPATIBLE)
        val spine = page.spine
        if (input.skeleton != null || input.atlas != null) {
            if (spine == null || input.skeleton == null || input.atlas == null) fail("Expected a matching .skel and .atlas pair")
            if (!input.skeleton.invoke().contentEquals(pages.contents.textBytes(spine.skel)) ||
                !input.atlas.invoke().contentEquals(pages.contents.textBytes(spine.atlas))) fail("Different skeleton or atlas")
        }
        val tex = pages.read(page.id) ?: fail("Missing target texture")
        var color = input.read()
        var mask = input.mask
        val original by lazy { page.pixels(pages::read, codec) }
        // The picture of a sprite that is only a part of its texture is laid into that texture.
        val inside = region?.takeIf { (color.width != tex.width || color.height != tex.height) && (it.w != tex.width || it.h != tex.height) }
            // One that has the texture to itself can take the whole picture at any size. Only its trimmed export goes inside.
            ?.takeIf { it.sheet(tex) || color.width == it.w && color.height == it.h || !sameShape(color.width, color.height, tex.width, tex.height) }
        if (inside != null) {
            if (mask != null) {
                val alpha = mask.invoke()
                Textures.applyAlphaInPlace(color.argb, alpha.argb, color.width, color.height, alpha.width, alpha.height)
                mask = null
            }
            if (inside.x < 0 || inside.y < 0 || inside.x + inside.w > tex.width || inside.y + inside.h > tex.height) fail("Sprite outside its texture")
            // Exports show a sprite with the empty border the game cut off, or without it.
            color = when {
                sameShape(color.width, color.height, inside.w, inside.h) -> resize(color, inside.w, inside.h)
                sameShape(color.width, color.height, inside.fullW, inside.fullH) && inside.offX >= 0 && inside.offY >= 0 &&
                    inside.offX + inside.w <= inside.fullW && inside.offY + inside.h <= inside.fullH ->
                    resize(color, inside.fullW, inside.fullH).part(inside.offX, inside.offY, inside.w, inside.h)
                else -> fail("Incompatible sprite dimensions")
            }
            val before = sheet ?: original ?: fail("Cannot read the sheet of this sprite")
            if (before.pma) fail("Unsupported alpha mode of a sprite sheet")
            val whole = if (before === sheet) before.data else before.data.copyOf()
            var different = false
            for (y in 0 until inside.h) for (x in 0 until inside.w) {
                val at = (inside.y + y) * tex.width + inside.x + x
                val p = color.argb[y * inside.w + x].let { if (color.hasAlpha) it else it and 0xFFFFFF or (whole[at] and -0x1000000) }
                if (whole[at] != p) { whole[at] = p; different = true }
            }
            return if (different) Surface(tex.width, tex.height, whole, false) else null
        }
        if (page.fixed && (color.width != tex.width || color.height != tex.height)) {
            if (!sameShape(color.width, color.height, tex.width, tex.height)) fail("Incompatible sprite dimensions")
            color = resize(color, tex.width, tex.height)
        }
        val w = color.width
        val h = color.height
        if (!input.free && tex.width.toLong() * h != tex.height.toLong() * w) fail("Incompatible aspect ratio")
        val rgb = color.argb
        val opaque = rgb.all { it ushr 24 == 255 }
        if (mask != null && (!input.inferred || opaque || rgb.all { it ushr 24 == 0 })) {
            val alpha = mask.invoke()
            if (!sameShape(alpha.width, alpha.height, w, h)) fail("Incompatible alpha mask")
            Textures.applyAlphaInPlace(rgb, alpha.argb, w, h, alpha.width, alpha.height)
        } else if (input.free) {
            if (opaque) fail("Missing alpha")
        } else if (opaque && page.mask != null) {
            // An RGB-only plate does not remove the game's linked transparency.
            val mask = pages.read(page.mask)?.let { m -> codec.pixels(m)?.let { Pixels(m.width, m.height, it) } }
                ?: fail("Missing original alpha")
            Textures.applyAlphaInPlace(rgb, mask.argb, w, h, mask.width, mask.height)
        } else if (!color.hasAlpha) {
            val source = original ?: fail("Cannot recover original transparency")
            Textures.applyAlphaInPlace(rgb, source.data, w, h, source.w, source.h, fromAlpha = true)
        }
        if (codec.stockPng?.invoke(pages.name, input.key, color) == true) return null
        if (tex.width == w && tex.height == h && original?.data?.contentEquals(rgb) == true) return null
        // A PNG may already contain the premultiplied RGB exported by a Spine material.
        if (page.pair.premultiplied && original == null && !input.free) fail("Cannot verify original alpha mode")
        val pma = page.pair.premultiplied && (input.free && original == null || original?.pma == true)
        if (pma && !TextureQuality.looksPremultiplied(rgb)) {
            for (i in rgb.indices) {
                val p = rgb[i]
                val a = p ushr 24
                fun mul(shift: Int) = (((p ushr shift and 255) * a + 127) / 255) shl shift
                rgb[i] = (a shl 24) or mul(16) or mul(8) or mul(0)
            }
        }
        return Surface(w, h, rgb, pma)
    }
}
