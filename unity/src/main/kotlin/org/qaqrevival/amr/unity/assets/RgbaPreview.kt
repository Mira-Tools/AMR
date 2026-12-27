package org.qaqrevival.amr.unity.assets

/** Area-average an RGBA page with just one source scanline and one row of sums. */
internal class RgbaPreview(private val w: Int, private val h: Int, limit: Int) {
    private val step = (maxOf(w, h) + limit - 1) / limit
    val width = maxOf(1, w / step)
    val height = maxOf(1, h / step)
    val pixels = ByteArray(width * height * 4)
    private val row = ByteArray(w * 4)
    private val sums = IntArray(width * 4)
    private var filled = 0
    private var rows = 0
    private var y = 0

    fun append(block: ByteArray, start: Int, length: Int) {
        var pos = start
        while (pos < start + length) {
            val count = minOf(row.size - filled, start + length - pos)
            block.copyInto(row, filled, pos, pos + count)
            filled += count
            pos += count
            if (filled == row.size) {
                reduceRow()
                filled = 0
            }
        }
    }

    private fun reduceRow() {
        // Match the top-down sample grid used by the in-memory texture decoder.
        val end = h - (height - y - 1) * h / height
        val rowCount = end - (h - (height - y) * h / height)
        rows++
        for (x in 0 until width) {
            val first = x * w / width
            val last = (x + 1) * w / width
            for (i in first * 4 until last * 4) {
                sums[x * 4 + (i and 3)] += row[i].toInt() and 255
            }
            if (rows == end) {
                val count = (last - first) * rowCount
                for (c in x * 4 until x * 4 + 4) {
                    pixels[y * width * 4 + c] = (sums[c] / count).toByte()
                    sums[c] = 0
                }
            }
        }
        if (rows == end) y++
    }
}
