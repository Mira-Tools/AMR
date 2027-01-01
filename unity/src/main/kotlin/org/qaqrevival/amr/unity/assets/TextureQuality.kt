package org.qaqrevival.amr.unity.assets

import org.qaqrevival.amr.unity.NativeKernels

/** What can be told about decoded pages without looking at what they show. */
object TextureQuality {
    const val MAX_PIXELS = 4096 * 4096

    /** Only exact pixels at the same resolution can establish an unknown source as stock.
     * Similarity, including a very small local colour change, never removes an edit. */
    fun equivalent(a: IntArray, aw: Int, ah: Int, b: IntArray, bw: Int, bh: Int): Boolean =
        aw == bw && ah == bh && aw.toLong() * ah == a.size.toLong() && a.contentEquals(b)

    /** Keep a premultiplied pixel bounded by its alpha, even if a compressed page has colour in
     * transparent texels. A shared scale preserves hue. */
    fun bounded(p: Int): Int {
        val a = p ushr 24
        if (a == 0) return 0
        if (a == 255) return p
        val r = p ushr 16 and 255
        val g = p ushr 8 and 255
        val b = p and 255
        val peak = maxOf(r, g, b)
        if (peak <= a) return p
        fun part(v: Int) = (v * a + peak / 2) / peak
        return (a shl 24) or (part(r) shl 16) or (part(g) shl 8) or part(b)
    }

    /**
     * Whether the colours look multiplied by alpha already: in half-transparent pixels no colour
     * channel then exceeds alpha, beyond compression noise. Straight-alpha art breaks that rule
     * all along its edges.
     */
    fun looksPremultiplied(argb: IntArray): Boolean {
        if (NativeKernels.available) return NativeKernels.looksPremultiplied(argb)
        var partial = 0
        var over = 0
        var transparent = 0
        var coloured = 0
        for (i in argb.indices step maxOf(1, argb.size / 200_000)) {
            val p = argb[i]
            val a = p ushr 24
            if (a == 0 || a in 17..239) {
                val m = maxOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF)
                if (a == 0) {
                    transparent++
                    if (m > 8) coloured++
                } else {
                    partial++
                    if (m > a + 16) over++
                }
            }
        }
        // Exporters may either bleed colour into the padding or clear it completely.
        return coloured <= transparent / 100 && (partial < 50 || over * 25 < partial)
    }
}
