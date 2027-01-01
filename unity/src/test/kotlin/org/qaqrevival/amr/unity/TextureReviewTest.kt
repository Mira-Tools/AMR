package org.qaqrevival.amr.unity

import org.junit.Assert.*
import org.junit.Test
import org.junit.Assume.assumeTrue
import java.io.File
import org.qaqrevival.amr.unity.assets.BundleContents
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.merge.TextureCodec
import org.qaqrevival.amr.unity.merge.TextureReview
import org.qaqrevival.amr.unity.merge.DifferenceMask
import org.qaqrevival.amr.unity.merge.Surface

class TextureReviewTest {
    @Test fun dynamicPreviewUsesABoundedPairAndNeverDiscardsBasedOnSamples() {
        val root = System.getProperty("amr.samples")?.let(::File)
        val file = File(root, "arts__dynchars__char_1041_angel2_iteration#6.ab")
        assumeTrue(root != null && file.isFile)
        fun read() = BundleContents.read(BundleFile.read(file), consume = true)
        // ASTC normally goes through GLES. Use equal samples to exercise the
        // low-memory route without requiring an Android graphics context.
        val review = TextureReview(read(), read(), "dynamic:char_1041_angel2_iteration#6", previewPage = { texture, limit ->
            assertTrue(limit in 384..1536)
            val side = minOf(texture.width, texture.height, limit)
            Surface(side, side, IntArray(side * side), false)
        })
        val page = review.options.indices.first { review.sourceSizes(it).first.first > 3000 }
        val codec = TextureCodec { null }
        val frame = checkNotNull(review.load(page, codec))
        assertTrue(frame.sampled && frame.before.w <= 1536 && frame.after.w <= 1536)
        assertNotEquals(org.qaqrevival.amr.unity.merge.ImportMatch.EXACT,
            review.importMatch(codec, emptySet(), emptySet()) {})
    }

    @Test fun overlaysShowVisibleDifferencesOnly() {
        val left = Surface(2, 2, intArrayOf(0xff0000, 0x80800000.toInt(), -1, -1), false)
        val right = Surface(2, 2, intArrayOf(0, 0x80400000.toInt(), -2, -1), true)
        val result = DifferenceMask.between(left, right)!!
        assertEquals(1, result.changed)
        assertEquals(1, result.peak)
        assertEquals(0.25f, result.x)
        assertEquals(0.75f, result.y)
        assertEquals(1, result.overlay(0).count { it != 0 })
        assertTrue(result.overlay(1).all { it == 0 })
        assertArrayEquals(result.overlay(0), DifferenceMask.between(right, left)!!.overlay(0))
    }

    @Test fun sensitivityAndFilteringOnlyChangeHeatColours() {
        val a = Surface(4,1,IntArray(4) { 0xff000000.toInt() },false)
        val b = Surface(4,1,intArrayOf(0,5,32,255).map { 0xff000000.toInt() or it }.toIntArray(),false)
        val mask = DifferenceMask.between(a,b)!!
        val normal = mask.overlay(0)
        val strong = mask.overlay(6,4)
        assertEquals(0, normal[0])
        assertEquals(0, strong[1])
        assertTrue((strong[2] ushr 24) > (normal[2] ushr 24))
        assertEquals(0xffffe645.toInt(), strong[3])
        assertArrayEquals(normal, mask.overlay(0))
        assertEquals(3, mask.changed)
    }

    @Test fun comparisonAlignsTheGridOfTwoSizes() {
        val data = IntArray(64 * 64) { 0xff304050.toInt() }
        val left = Surface(64, 64, data, false)
        fun double(s: Surface) = Surface(s.w * 2, s.h * 2, IntArray(s.data.size * 4) { i -> s.data[i / (s.w * 2) / 2 * s.w + i % (s.w * 2) / 2] }, s.pma)
        assertEquals(0, DifferenceMask.between(left, double(left))!!.peak)
        data[29 * 64 + 16] = -1
        val original = data.copyOf()
        assertTrue(DifferenceMask.between(left, double(left))!!.changed in 1..64)
        assertArrayEquals(original, data)
        assertNull(DifferenceMask.between(left, Surface(3, 5, IntArray(15), false)))
    }
}
