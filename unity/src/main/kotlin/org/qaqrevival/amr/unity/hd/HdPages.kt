package org.qaqrevival.amr.unity.hd

import org.qaqrevival.amr.unity.assets.PackedPage
import org.qaqrevival.amr.unity.assets.TextureData
import org.qaqrevival.amr.unity.assets.TextureFormat
import org.qaqrevival.amr.unity.spine.SpineAtlas
import java.security.MessageDigest
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.roundToInt

/** Enlarged pages that are ready. Asking never computes one, so nothing that applies a Mod waits. */
fun interface HdPages {
    fun lookup(job: HdJob): PackedPage?
}

/**
 * One page to enlarge, as the game or a Mod stores it, and the size it gets.
 * @param premultiplied the material expects colours multiplied by alpha; the pixels decide whether they are.
 * @param split the material takes coverage from a separate texture.
 * @param regions x, y, width and height of each part of an atlas page; empty for a whole picture.
 */
class HdJob(
    val color: TextureData, val mask: TextureData?, val premultiplied: Boolean, val split: Boolean,
    val width: Int, val height: Int, val regions: IntArray = IntArray(0),
) {
    val sourcePixels: Int get() = color.width * color.height

    /** Halved this often, the page is back at about the size the game ships. */
    val levels: Int get() = 1 + log2(width.toDouble() / color.width).roundToInt()

    /** The same content under any name, in any bundle and after any game update. */
    val digest: String by lazy {
        val md = MessageDigest.getInstance("SHA-256")
        val number = java.nio.ByteBuffer.allocate(4)
        fun add(value: Int) {
            number.clear()
            number.putInt(value).flip()
            md.update(number)
        }
        for (texture in listOf(color, mask)) {
            add(texture?.format ?: 0)
            texture ?: continue
            add(texture.width)
            add(texture.height)
            val size = texture.mipSize ?: texture.region.size
            add(size)
            md.update(texture.region.bytes, texture.region.offset, size)
        }
        add(if (premultiplied) 1 else 0)
        add(width)
        add(height)
        regions.forEach(::add)
        md.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** Every graphics chip that runs the game takes this, and no phone shows a picture larger. */
        const val LONGEST = 4096
        private const val SMALLEST = 64
        private const val WORTHWHILE = 1.25

        /** Twice the size, up to [LONGEST]. Null where a page is dense already or too small to matter. */
        fun target(width: Int, height: Int): Pair<Int, Int>? {
            val side = maxOf(width, height)
            if (side < SMALLEST || minOf(width, height) < 16) return null
            val goal = minOf(side * 2, LONGEST)
            if (goal < side * WORTHWHILE) return null
            fun scaled(n: Int) = (n.toLong() * goal / side.toDouble()).roundToInt().coerceAtLeast(1)
            return scaled(width) to scaled(height)
        }

        /** The parts of [page] in pixels of its texture, which need not have the size the atlas was made at. */
        fun regions(atlas: SpineAtlas, page: Int, width: Int, height: Int): IntArray {
            val found = LinkedHashSet<List<Int>>()
            for (r in atlas.regions) {
                if (r.page != page) continue
                val x = floor(r.u * width).toInt().coerceIn(0, width)
                val y = floor(r.v * height).toInt().coerceIn(0, height)
                val right = ceil(r.u2 * width).toInt().coerceIn(x, width)
                val bottom = ceil(r.v2 * height).toInt().coerceIn(y, height)
                if (right > x && bottom > y) found += listOf(x, y, right - x, bottom - y)
            }
            return found.flatten().toIntArray()
        }

        fun of(
            color: TextureData, mask: TextureData?, premultiplied: Boolean, split: Boolean, atlas: SpineAtlas? = null, page: Int = 0,
        ): HdJob? {
            val format = color.format
            if (format == TextureFormat.ALPHA8 || format == TextureFormat.R16 || format == TextureFormat.R8 ||
                format == TextureFormat.BC4 || format == TextureFormat.BC5 || format in 66..71 || color.mipSize == null) return null
            if (mask != null && (mask.mipSize == null ||
                    mask.width.toLong() * color.height != mask.height.toLong() * color.width)) return null
            val (width, height) = target(color.width, color.height) ?: return null
            return HdJob(color, mask, premultiplied, split, width, height,
                atlas?.let { regions(it, page, color.width, color.height) } ?: IntArray(0))
        }
    }
}
