package org.qaqrevival.amr.unity

import org.junit.Assert.assertArrayEquals
import org.junit.Test
import org.qaqrevival.amr.unity.assets.RgbaPreview
import org.qaqrevival.amr.unity.assets.TextureData
import org.qaqrevival.amr.unity.assets.TextureFormat
import org.qaqrevival.amr.unity.assets.Textures
import org.qaqrevival.amr.unity.merge.sampleRgba

class RgbaPreviewTest {
    @Test fun scatteredRowsAndPartialPixelsMatchWholePageSampling() {
        for ((w, h) in listOf(17 to 20, 26 to 19, 1 to 31, 41 to 1)) {
            val data = ByteArray(w * h * 4) { (it * 37).toByte() }
            val original = TextureData(1, "atlas", w, h, TextureFormat.RGBA32, data)
            val sample = RgbaPreview(w, h, 7)
            for (start in data.indices step 13) sample.append(data, start, minOf(13, data.size - start))
            val small = TextureData(1, "atlas", sample.width, sample.height, TextureFormat.RGBA32, sample.pixels)
            assertArrayEquals(sampleRgba(original, 7)!!.data, Textures.decodeSoftware(small))
        }
    }
}
