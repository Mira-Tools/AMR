package org.qaqrevival.amr.unity

import java.nio.ByteBuffer

/** Release builds contain exactly the arm64 library. Desktop preview and
 * unit tests use the Kotlin implementation unless testing the host JNI build. */
internal object NativeKernels {
    val available: Boolean = if (System.getProperty("java.vm.name") == "Dalvik") {
        System.loadLibrary("amr_native")
        true
    } else {
        val testLibrary = System.getProperty("amr.nativeTest")
        if (testLibrary != null) System.load(testLibrary)
        testLibrary != null
    }

    external fun decodeBlock(src: ByteArray, offset: Int, length: Int, output: ByteArray, ak: Boolean): Boolean

    /** Unpacks blocks in rising order of their place in [output]. Five numbers a block: where it starts in
     * [src], its packed size, where it goes, its size and 0 (stored), 1 (LZ4) or 2 (the game's variant). */
    external fun decodeBlocks(src: ByteArray, output: ByteArray, table: IntArray): Boolean

    /** Packs [sources], each the span given by two of [spans], laid end to end. Every packed block is unpacked
     * and compared at once. [sizes] receives the size of each block, 0 for one to keep uncompressed. */
    external fun compressBlocks(sources: Array<ByteArray>, spans: IntArray, block: Int, sizes: IntArray): ByteArray?

    /** [info] is offset, size, width, height and format. Averages cells of [step] pixels, or equal shares with 0. */
    external fun readTexture(src: ByteArray, info: IntArray, width: Int, step: Int, output: IntArray): Boolean
    external fun applyMask(output: IntArray, mask: IntArray, width: Int, maskWidth: Int): Boolean
    external fun looksPremultiplied(pixels: IntArray): Boolean

    /** [cells] keeps the largest difference of each square of [stride] pixels; [found] is how many pixels
     * differ, the largest difference and its index. */
    external fun differences(
        a: IntArray, aw: Int, aPremultiplied: Boolean, b: IntArray, bw: Int, bPremultiplied: Boolean,
        stride: Int, cells: ByteArray, found: IntArray,
    ): Boolean

    external fun rasterRead(color: ByteArray, mask: ByteArray?, info: IntArray, step: Int, spareMask: Boolean): Long
    external fun rasterOf(pixels: IntArray, width: Int): Long
    external fun rasterNew(width: Int, height: Int): Long
    external fun rasterBuffer(raster: Long): ByteBuffer
    external fun rasterFree(raster: Long)
    external fun rasterPremultiplied(raster: Long): Boolean
    external fun rasterEquals(raster: Long, other: Long): Boolean
    external fun rasterCrop(raster: Long, x: Int, y: Int, width: Int, height: Int): Long
    external fun rasterResize(raster: Long, width: Int, height: Int): Long
    external fun rasterPrepare(raster: Long, premultiplied: Boolean)
    external fun rasterRestore(raster: Long, premultiplied: Boolean)
    external fun rasterToBitmap(raster: Long, premultiplied: Boolean)
    external fun rasterCopy(raster: Long, output: IntArray): Boolean
    external fun rasterEncode(raster: Long, block: Int, mask: Int, effort: Float): Array<ByteArray?>?

    /** Opens the library of the enlarger, which is not loaded before. Throws with the reason when it cannot run. */
    external fun upscalerOpen(library: String, models: String, cache: String?, device: Int, memoryMb: Int): Long

    /** [regions] are x, y, width and height of each part of an atlas. [control] is a direct buffer of four ints:
     * parts done, parts in all, and from this side 1 to stop and 1 to pause. False when it was stopped. */
    external fun upscalerRun(upscaler: Long, source: Long, target: Long, mode: Int, premultiplied: Boolean, regions: IntArray, control: ByteBuffer): Boolean
    external fun upscalerInfo(upscaler: Long): String
    external fun upscalerClose(upscaler: Long)
}
