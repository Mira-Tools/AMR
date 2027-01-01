package org.qaqrevival.amr.unity

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.qaqrevival.amr.unity.assets.ClassId
import org.qaqrevival.amr.unity.assets.ParsedObject
import org.qaqrevival.amr.unity.assets.Textures
import org.qaqrevival.amr.unity.assets.resourceMap
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.bundle.BundleNode
import org.qaqrevival.amr.unity.compress.CompressionType
import org.qaqrevival.amr.unity.merge.AstcFiles
import org.qaqrevival.amr.unity.merge.BundleMerger
import org.qaqrevival.amr.unity.merge.MergeLayer
import org.qaqrevival.amr.unity.serialized.ObjectInfo
import org.qaqrevival.amr.unity.serialized.SerializedFile
import org.qaqrevival.amr.unity.serialized.SerializedType
import org.qaqrevival.amr.unity.serialized.TypeTreeValues
import org.qaqrevival.amr.unity.serialized.UnityString
import org.qaqrevival.amr.unity.serialized.int
import java.io.File

/** A tool for mods stores the `.astc` file as it is. Its header is read as the first block, and the picture moves by one. */
class AstcFileTest {
    private class Picture(val side: Int, val block: Int, val format: Int, val streamed: Boolean, seed: Int, val wrapped: Boolean) {
        val pixels = kotlin.random.Random(seed).nextBytes(((side + block - 1) / block).let { it * it } * 16)
        private fun u24(n: Int) = byteArrayOf(n.toByte(), (n shr 8).toByte(), (n shr 16).toByte())
        val stored = if (!wrapped) pixels else
            byteArrayOf(0x13, 0xAB.toByte(), 0xA1.toByte(), 0x5C, block.toByte(), block.toByte(), 1) + u24(side) + u24(side) + u24(1) + pixels
    }

    private fun file(compression: Int, vararg pictures: Picture): ByteArray {
        val type = SerializedType(ClassId.TEXTURE_2D, oldTypeHash = ByteArray(16), typeTree = TEXTURE())
        val stream = java.io.ByteArrayOutputStream()
        val objects = pictures.mapIndexedTo(ArrayList()) { i, it ->
            val at = stream.size()
            if (it.streamed) stream.write(it.stored)
            ObjectInfo(i + 10L, 0, ClassId.TEXTURE_2D, TypeTreeValues.write(type.typeTree!!, mapOf(
                "m_Name" to UnityString.of("page$i"), "m_Width" to it.side.toLong(), "m_Height" to it.side.toLong(),
                // What the tool left behind of the picture it compressed.
                "m_CompleteImageSize" to it.side * it.side * 4L, "m_TextureFormat" to it.format.toLong(), "m_MipCount" to 1L,
                "image data" to if (it.streamed) ByteArray(0) else it.stored,
                "m_StreamData" to mapOf("offset" to at.toLong(), "size" to if (it.streamed) it.stored.size.toLong() else 0L,
                    "path" to UnityString.of(if (it.streamed) "archive:/CAB-t/CAB-t.resS" else "")),
            ), false))
        }
        val sf = SerializedFile(22, false, "2021.3.39f1", 13, true, mutableListOf(type), 0, objects, mutableListOf(), mutableListOf(), mutableListOf(), "", ByteArray(3), 0, 16)
        return BundleFile(8, "5.x.x", "2021.3.39f1", 0x43, mutableListOf(BundleNode("CAB-t", 4, sf.write()), BundleNode("CAB-t.resS", 0, stream.toByteArray())), 2).write(compression)
    }

    private fun found(bytes: ByteArray): Boolean {
        val file = File.createTempFile("astc-", ".ab")
        try {
            file.writeBytes(bytes)
            return AstcFiles().found(file)
        } finally {
            file.delete()
        }
    }

    @Test fun theHeaderStaysOutOfTheGame() {
        // Inside the object and beside it, small and large, with the numbers Unity used to have for the formats, and one
        // that says another block size than its file.
        val shapes = listOf(listOf(12, 6, 56), listOf(300, 6, 50), listOf(20, 4, 48), listOf(300, 5, 56))
        for (streamed in listOf(false, true)) for ((i, shape) in shapes.withIndex()) {
            val (side, block, format) = shape
            fun picture(seed: Int, wrapped: Boolean) = Picture(side, block, format, streamed, seed, wrapped)
            val game = file(CompressionType.LZ4, picture(1, false), picture(2, false))
            val art = picture(3, true)
            val mod = file(CompressionType.LZ4, art, picture(2, false))
            assertTrue("$streamed $i", found(mod))
            assertFalse(found(game))
            val merged = BundleMerger.merge(BundleFile.read(game), listOf(MergeLayer("m", BundleFile.read(mod)))).bytes!!
            assertFalse(found(merged))
            val bundle = BundleFile.read(merged)
            val sf = SerializedFile.read(bundle.serializedNodes.single().data)
            val value = ParsedObject(sf, sf.objectByPathId(10)!!).value
            assertEquals(mapOf(4 to 48, 5 to 49, 6 to 50)[block], value.int("m_TextureFormat"))
            assertEquals(art.pixels.size, value.int("m_CompleteImageSize"))
            assertArrayEquals(art.pixels, Textures.extract(sf, 10, bundle.resourceMap())!!.data)
            // The other one is the game's, number and all.
            assertEquals(format, ParsedObject(sf, sf.objectByPathId(11)!!).value.int("m_TextureFormat"))
        }
    }

    @Test fun aPlainTextureOfAModIsTakenAsItIs() {
        val art = Picture(12, 6, 56, false, 3, false)
        val merged = BundleMerger.merge(BundleFile.read(file(CompressionType.LZ4, Picture(12, 6, 50, false, 1, false))),
            listOf(MergeLayer("m", BundleFile.read(file(CompressionType.NONE, art))))).bytes!!
        val sf = SerializedFile.read(BundleFile.read(merged).serializedNodes.single().data)
        val value = ParsedObject(sf, sf.objectByPathId(10)!!).value
        assertEquals(56, value.int("m_TextureFormat"))
        assertArrayEquals(art.pixels, value["image data"] as ByteArray)
    }

    private companion object : TestTrees() {
        val TEXTURE = tree("0 Texture2D Base\n" + string(1, "m_Name") + "\n1 int m_Width\n1 int m_Height\n1 unsigned_int m_CompleteImageSize\n1 int m_TextureFormat\n1 int m_MipCount\n" +
            "1 !TypelessData image_data\n2 int size\n2 UInt8 data\n1 StreamingInfo m_StreamData\n2 UInt64 offset\n2 unsigned_int size\n" + string(2, "path"))
    }
}
