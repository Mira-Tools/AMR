package org.qaqrevival.amr.unity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.qaqrevival.amr.unity.assets.TextureFormat

class TextureChainTest {
    /** The numbers are what Unity 2021.3.39 answers, `CalculateImageMipMapSize`. */
    @Test fun allLevelsAreCountedAsTheGameDoes() {
        assertEquals(CHAINS, listOf(
            TextureFormat.chain(TextureFormat.BC7, 2472, 2472), TextureFormat.chain(TextureFormat.ASTC_5X5, 2472, 2472),
            TextureFormat.chain(TextureFormat.ASTC_4X4, 1000, 620), TextureFormat.chain(TextureFormat.ASTC_6X6, 4096, 1024),
        ))
        assertEquals(16L, TextureFormat.chain(TextureFormat.ASTC_5X5, 1, 1))
        assertNull(TextureFormat.chain(999, 8, 8))
    }

    private companion object {
        val CHAINS = listOf<Long?>(8153152, 5232848, 829008, 2497728)
    }
}
