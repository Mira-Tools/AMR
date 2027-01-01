package org.qaqrevival.amr.unity

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeKernelsTest {
    @Test fun nativeBlockCompressionKeepsTheSameBytesAsTheKotlinWriter() {
        assumeTrue(NativeKernels.available)
        val random = kotlin.random.Random(42)
        val block = 131072
        for (size in listOf(65536, 97517, 131072, 400_003)) {
            val bytes = random.nextBytes(size + 37)
            for (mode in 0..3) {
                when (mode) {
                    1 -> for (i in bytes.indices step 7) bytes.fill(42, i, minOf(bytes.size, i + 5))
                    2 -> bytes.copyInto(bytes, 65535, 0, minOf(65535, bytes.size - 65535))
                    3 -> bytes.fill(0)
                }
                // Two pieces of one array: a block may start in one and end in the other.
                val sizes = IntArray((size + block - 1) / block)
                val packed = NativeKernels.compressBlocks(arrayOf(bytes, bytes), intArrayOf(29, 1000, 1029, size - 1000), block, sizes)!!
                var at = 0
                for ((i, count) in sizes.withIndex()) {
                    val length = minOf(block, size - i * block)
                    val expected = org.qaqrevival.amr.unity.compress.Lz4.compress(bytes, 29 + i * block, length)
                    if (expected.size >= length) assertEquals(0, count)
                    else assertArrayEquals(expected, packed.copyOfRange(at, at + count))
                    at += count
                }
                assertEquals(packed.size, at)
            }
        }
        assertNull(NativeKernels.compressBlocks(arrayOf(ByteArray(8)), intArrayOf(1, 8), block, IntArray(1)))
    }

    @Test fun aBundleWrittenInParallelReadsBackThroughBothReaders() {
        assumeTrue(NativeKernels.available)
        val random = kotlin.random.Random(7)
        fun data(size: Int) = random.nextBytes(size).also { for (i in it.indices step 3) it[i] = 5 }
        val nodes = mutableListOf(org.qaqrevival.amr.unity.bundle.BundleNode("CAB-a", 4, data(900_001)),
            org.qaqrevival.amr.unity.bundle.BundleNode("CAB-a.resS", 0, data(2_500_003)), org.qaqrevival.amr.unity.bundle.BundleNode("empty", 0, ByteArray(0)))
        val bytes = org.qaqrevival.amr.unity.bundle.BundleFile(8, "5.x.x", "2021.3.39f1", 0, nodes, 2).write()
        val file = java.io.File.createTempFile("amr", ".ab").apply { writeBytes(bytes) }
        try {
            for (read in listOf(org.qaqrevival.amr.unity.bundle.BundleFile.read(bytes), org.qaqrevival.amr.unity.bundle.BundleFile.read(file)))
                for ((a, b) in nodes.zip(read.nodes)) assertArrayEquals(a.data, b.data)
        } finally {
            file.delete()
        }
        for (i in 1..3) {
            val broken = bytes.copyOf().also { it[bytes.size / 4 * i] = (it[bytes.size / 4 * i].toInt() xor 85).toByte() }
            val same = runCatching { org.qaqrevival.amr.unity.bundle.BundleFile.read(broken) }.getOrNull()
                ?.nodes?.zip(nodes)?.all { (a, b) -> a.data.contentEquals(b.data) }
            assertNotEquals(true, same)
        }
    }

    @Test
    fun verifiesNativeOffsetsBoundsAndMaskScaling() {
        assumeTrue(System.getProperty("amr.nativeTest") != null)
        assertTrue(NativeKernels.available)
        for (ak in listOf(false, true)) {
            val bytes = if (ak) byteArrayOf(0, 0x42, 65, 66, 0, 2) else byteArrayOf(0, 0x24, 65, 66, 2, 0)
            val decoded = ByteArray(10)
            assertTrue(NativeKernels.decodeBlock(bytes, 1, 5, decoded, ak))
            assertArrayEquals("ABABABABAB".toByteArray(), decoded)
            assertFalse(NativeKernels.decodeBlock(bytes, 1, 6, decoded, ak))
            assertFalse(NativeKernels.decodeBlock(bytes, 1, 4, decoded, ak))
        }
        val pixels = IntArray(8) { 0x123456 }
        val red = intArrayOf(0x770000, 0x110000)
        assertTrue(NativeKernels.applyMask(pixels, red, 4, 2))
        // Bilinear at texel centres, the way the game samples a mask of half the size.
        val between = intArrayOf(0x77, 0x5e, 0x2b, 0x11)
        assertEquals(List(8) { between[it % 4] }, pixels.map { it ushr 24 })
        assertTrue(pixels.all { it and 0xffffff == 0x123456 })
        assertFalse(NativeKernels.applyMask(pixels, pixels, 4, 4))
    }
}
