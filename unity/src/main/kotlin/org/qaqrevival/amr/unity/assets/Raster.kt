package org.qaqrevival.amr.unity.assets

import org.qaqrevival.amr.unity.NativeKernels
import java.nio.ByteBuffer

/**
 * A decoded page in native memory, ARGB, top row first. One page of 4096 pixels square takes 64 MiB,
 * which does not fit a phone's Java heap beside the bundle it comes from. Close it when done.
 */
class Raster private constructor(handle: Long, val width: Int, val height: Int) : AutoCloseable {
    private var handle = handle

    internal val live: Long get() = handle.also { check(it != 0L) { "Closed picture" } }

    /** The pixels themselves, valid until this picture is closed or given to another step. */
    fun buffer(): ByteBuffer = NativeKernels.rasterBuffer(live)

    fun looksPremultiplied(): Boolean = NativeKernels.rasterPremultiplied(live)
    fun sameAs(other: Raster): Boolean = NativeKernels.rasterEquals(live, other.live)

    fun crop(x: Int, y: Int, width: Int, height: Int): Raster =
        own(NativeKernels.rasterCrop(live, x, y, width, height), width, height) ?: throw IllegalArgumentException("Crop outside picture")

    /** Lanczos in both directions. */
    fun resize(width: Int, height: Int): Raster =
        own(NativeKernels.rasterResize(live, width, height), width, height) ?: throw IllegalArgumentException("Bad picture size")

    /** This picture, or a smaller one with its longer side at [side]. */
    fun fitting(side: Int): Raster {
        val longest = maxOf(width, height)
        val scale = side.toFloat() / longest
        return if (longest <= side) resize(width, height)
            else resize((width * scale).toInt().coerceIn(1, side), (height * scale).toInt().coerceIn(1, side))
    }

    /** Colours as they are without alpha, continued into transparent areas, so that a filter finds no dark rim. */
    fun prepare(premultiplied: Boolean) = NativeKernels.rasterPrepare(live, premultiplied)

    /** Multiplies the colours by alpha again for a page that stores them so. */
    fun restore(premultiplied: Boolean) = NativeKernels.rasterRestore(live, premultiplied)

    /** Turns the pixels into what a bitmap holds: R, G, B, A bytes multiplied by alpha. */
    fun toBitmap(premultiplied: Boolean): ByteBuffer {
        NativeKernels.rasterToBitmap(live, premultiplied)
        return buffer()
    }

    fun pixels(): IntArray = IntArray(width * height).also { check(NativeKernels.rasterCopy(live, it)) }

    /**
     * @param split the material takes coverage from a separate grey texture, and the colours stay opaque.
     * @param levels how many times the page is stored, each half the size of the one before.
     */
    fun encode(split: Boolean, effort: Float = PackedPage.EFFORT, levels: Int = 1): PackedPage {
        val block = PackedPage.block(width, height)
        val mask = if (split) PackedPage.MASK_BLOCK else 0
        fun level(n: Int): Array<ByteArray?> {
            fun encode(raster: Raster) = NativeKernels.rasterEncode(raster.live, block, mask, effort) ?: throw OutOfMemoryError("Texture encoder")
            return if (n == 0) encode(this) else resize(maxOf(1, width shr n), maxOf(1, height shr n)).use(::encode)
        }
        val parts = List(levels) { level(it) }
        fun join(i: Int): ByteArray {
            if (levels == 1) return checkNotNull(parts[0][i])
            val out = ByteArray(parts.sumOf { checkNotNull(it[i]).size })
            var at = 0
            for (part in parts) at += checkNotNull(part[i]).also { it.copyInto(out, at) }.size
            return out
        }
        return PackedPage(width, height, PackedPage.format(block), join(0),
            if (split) PackedPage.format(PackedPage.MASK_BLOCK) else 0, if (split) join(1) else null, levels)
    }

    @Synchronized
    override fun close() {
        val old = handle
        handle = 0
        if (old != 0L) NativeKernels.rasterFree(old)
    }

    companion object {
        val available: Boolean get() = NativeKernels.available

        private fun own(handle: Long, width: Int, height: Int) = if (handle == 0L) null else Raster(handle, width, height)

        /**
         * Reads [color] and its [mask], each reduced by [step]; null when a format is not known.
         * @param spareMask the mask was found by name only and counts where [color] has no alpha itself.
         */
        fun read(color: TextureData, mask: TextureData? = null, step: Int = 1, spareMask: Boolean = false): Raster? {
            if (!available) return null
            val c = color.region
            val m = mask?.region
            val info = intArrayOf(c.offset, c.size, color.width, color.height, color.format,
                m?.offset ?: 0, m?.size ?: 0, mask?.width ?: 0, mask?.height ?: 0, mask?.format ?: 0)
            return own(NativeKernels.rasterRead(c.bytes, m?.bytes, info, step, spareMask),
                maxOf(1, color.width / step), maxOf(1, color.height / step))
        }

        /** An empty picture for another library to fill. */
        fun create(width: Int, height: Int): Raster =
            own(NativeKernels.rasterNew(width, height), width, height) ?: throw OutOfMemoryError("Picture of $width×$height")

        fun of(pixels: IntArray, width: Int): Raster? =
            if (!available) null else own(NativeKernels.rasterOf(pixels, width), width, pixels.size / width)
    }
}

/** A page ready to be stored: ASTC, largest of its [levels] first, bottom row first. [mask] is null when the colours carry alpha. */
class PackedPage(
    val width: Int, val height: Int, val format: Int, val color: ByteArray, val maskFormat: Int, val mask: ByteArray?,
    val levels: Int = 1,
) {
    val bytes: Long get() = color.size.toLong() + (mask?.size ?: 0)

    fun colorTexture(id: Long, name: String) = TextureData(id, name, width, height, format, color)
    fun maskTexture(id: Long, name: String) = mask?.let { TextureData(id, name, width, height, maskFormat, it) }

    companion object {
        /** Quick enough to wait for, and about 1 dB below the thorough setting. */
        const val EFFORT = 10f
        const val MASK_BLOCK = 6

        /** What the game uses for artwork itself. Small models are drawn large and get the finest block. */
        fun block(width: Int, height: Int): Int = if (maxOf(width, height) <= 1024) 4 else 5

        fun format(block: Int): Int = when (block) {
            4 -> TextureFormat.ASTC_4X4
            5 -> TextureFormat.ASTC_5X5
            else -> TextureFormat.ASTC_6X6
        }

    }
}
