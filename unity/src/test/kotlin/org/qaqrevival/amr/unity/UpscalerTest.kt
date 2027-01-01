package org.qaqrevival.amr.unity

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.qaqrevival.amr.unity.assets.*
import org.qaqrevival.amr.unity.hd.*
import java.io.File
import kotlin.math.*

/** The real engine on made-up pictures: `-Pamr.native -Pamr.engine=<ArkUpscale library> -Pamr.models=<folder>`. */
class UpscalerTest {
    private val library = System.getProperty("amr.engine")
    private val models = System.getProperty("amr.models")

    /** Curved lines of a few widths over soft shading, inside a disc with a soft edge. */
    private fun drawing(n: Int, premultiplied: Boolean) = IntArray(n * n) { i ->
        val x = (i % n + .5) / n
        val y = (i / n + .5) / n
        val rings = abs((hypot(x - .3, y - .4) * 23) % 1 - .5) * n / 23
        val waves = abs(y - .5 - .2 * sin(x * 19)) * n / 1.6
        val ink = min((rings - n * .0012).coerceIn(0.0, 1.0), (waves - n * .002).coerceIn(0.0, 1.0))
        val a = ((.47 - hypot(x - .5, y - .5)) * n).coerceIn(0.0, 1.0)
        fun c(v: Double) = (v * ink * (if (premultiplied) a else 1.0) * 255).roundToInt().coerceIn(0, 255)
        ((a * 255).roundToInt() shl 24) or (c(.95 - .3 * x) shl 16) or (c(.7 + .2 * y) shl 8) or c(.55 + .4 * x * y)
    }

    private fun psnr(a: IntArray, b: IntArray, premultiplied: Boolean): Double {
        var sum = 0.0
        for (i in a.indices) for (shift in 0..24 step 8) {
            fun shown(p: Int) = (p ushr shift and 255) * (if (premultiplied || shift == 24) 1.0 else (p ushr 24) / 255.0)
            sum += (shown(a[i]) - shown(b[i])).pow(2)
        }
        return 10 * log10(255.0 * 255 / (sum / a.size / 4))
    }

    @Test fun theModelsBeatAPlainEnlargementAndKeepTheAlphaConvention() {
        assumeTrue(library != null && NativeKernels.available)
        val n = 512
        for (mode in listOf(ArkUpscaler.QUALITY, ArkUpscaler.FAST)) ArkUpscaler(library, models, null, mode).use { engine ->
            println(engine.description)
            for (premultiplied in listOf(false, true)) {
                val truth = drawing(n * 2, premultiplied)
                // Half the size by the mean of four, in multiplied colours, as an artist's export would be.
                val low = IntArray(n * n) { i ->
                    val at = i / n * 2 * n * 2 + i % n * 2
                    val four = intArrayOf(truth[at], truth[at + 1], truth[at + 2 * n], truth[at + 2 * n + 1])
                    val a = four.sumOf { it ushr 24 }
                    var p = (a / 4) shl 24
                    for (s in 0..16 step 8) {
                        val sum = four.sumOf { (it ushr s and 255) * (if (premultiplied) 1 else it ushr 24) }
                        p = p or ((if (premultiplied) sum / 4 else if (a == 0) 0 else sum / a) shl s)
                    }
                    p
                }
                val bytes = Surface(low, n)
                val job = HdJob.of(bytes, null, premultiplied, false)!!
                var steps = 0
                val start = System.nanoTime()
                val page = HdCompute.page(job, engine, HdControl { steps++ })!!
                val time = (System.nanoTime() - start) / 1e6
                assertEquals(n * 2 to n * 2, page.width to page.height)
                assertEquals(2, page.levels)
                val made = Textures.decodeSoftware(page.colorTexture(0, ""))!!
                val plain = Raster.of(low, n)!!.use { r -> r.prepare(premultiplied); r.resize(n * 2, n * 2).use { it.restore(premultiplied); it.pixels() } }
                val ours = psnr(truth, made, premultiplied)
                val lanczos = psnr(truth, plain, premultiplied)
                println("mode $mode premultiplied=$premultiplied: %.2f dB after ASTC, Lanczos before any compression %.2f dB, %.0f ms, %d reports".format(ours, lanczos, time, steps))
                assertTrue(ours > lanczos)
                if (premultiplied) assertTrue(made.count { p -> maxOf(p ushr 16 and 255, p ushr 8 and 255, p and 255) > (p ushr 24) + 24 } < made.size / 1000)
            }
            // Stopped before the first piece is done.
            val control = HdControl().also { it.stopped = true }
            assertNull(HdCompute.page(HdJob.of(Surface(drawing(n, false), n), null, false, false)!!, engine, control))
        }
    }

    @Test fun aMissingLibraryTellsWhy() {
        assumeTrue(NativeKernels.available)
        val error = assertThrows(java.io.IOException::class.java) { ArkUpscaler("no-such-library", ".", null, ArkUpscaler.FAST) }
        assertTrue(error.message!!.contains("no-such-library"))
    }

    @Suppress("TestFunctionName")
    private fun Surface(pixels: IntArray, w: Int) = TextureData(1, "drawing", w, pixels.size / w, TextureFormat.RGBA32,
        org.qaqrevival.amr.unity.merge.Surface(w, pixels.size / w, pixels, false).encode(false, false))
}
