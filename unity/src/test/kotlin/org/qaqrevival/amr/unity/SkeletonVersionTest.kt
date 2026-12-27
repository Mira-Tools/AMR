package org.qaqrevival.amr.unity

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.qaqrevival.amr.unity.assets.BundleContents
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.io.UnityFormatException
import org.qaqrevival.amr.unity.merge.BundleMerger
import org.qaqrevival.amr.unity.merge.MergeLayer
import org.qaqrevival.amr.unity.serialized.ByteRegion
import org.qaqrevival.amr.unity.spine.SkeletonBinary
import org.qaqrevival.amr.unity.spine.SkeletonJson
import org.qaqrevival.amr.unity.spine.SkeletonVersion
import org.qaqrevival.amr.unity.spine.SpineAnimator
import org.qaqrevival.amr.unity.spine.SpineAtlas
import org.qaqrevival.amr.unity.spine.SpineMesh
import java.io.File

class SkeletonVersionTest {
    private fun binary(version: String, hash: String = "mod"): ByteArray {
        fun string(s: String) = byteArrayOf((s.length + 1).toByte()) + s.encodeToByteArray()
        // Bounds, no extra fields or strings, one root bone, empty slots through animations.
        return string(hash) + string(version) + ByteArray(18) + byteArrayOf(1) + string("root") + ByteArray(34 + 8)
    }

    @Test
    fun previewKeepsTheTagAndOnlyTheGameVersionFieldChangesOnWrite() {
        val mod = binary("4.3.17")
        assertEquals("4.3.17", SkeletonBinary(null).read(mod).version)
        for (version in listOf("3.8.9", "3.8.99")) {
            val game = binary(version, "original")
            val output = SkeletonVersion.forGame(ByteRegion(byteArrayOf(0) + mod, 1), ByteRegion(game))!!
            assertArrayEquals(binary(version), output)
            assertEquals(version, SkeletonBinary(null).read(output).version)
            assertArrayEquals(mod, SkeletonVersion.forGame(ByteRegion(output), ByteRegion(mod)))
        }
        assertNull(SkeletonVersion.forGame(ByteRegion(mod), ByteRegion(mod)))
        assertNull(SkeletonVersion.forGame(ByteRegion(mod), ByteRegion("page.png".encodeToByteArray())))
        for (bad in listOf(mod + 1.toByte(), mod.dropLast(1).toByteArray(), binary("4.1.0"))) {
            assertThrows(UnityFormatException::class.java) {
                SkeletonVersion.forGame(ByteRegion(bad), ByteRegion(binary("3.8.99")))
            }
        }
    }

    @Test
    fun jsonUsesByteOffsetsAndRejectsIncompatibleTimelines() {
        fun json(version: String) = "\uFEFF " + """{"skeleton":{"hash":"例4.3.17","spine": "$version"},"bones":[{"name":"root"}]}"""
        val mod = json("4.3.17")
        val game = json("3.8.9")
        assertEquals("4.3.17", SkeletonJson(null).read(mod).version)
        assertArrayEquals(game.encodeToByteArray(), SkeletonVersion.forGame(ByteRegion(mod.encodeToByteArray()), ByteRegion(game.encodeToByteArray())))
        assertThrows(SkeletonBinary.UnsupportedVersion::class.java) {
            SkeletonJson(null).read(mod.replace("\"bones\"", "\"physics\":[],\"bones\""))
        }
    }

    @Test
    fun versionComesFromTheGameAndEncodingFromTheMod() {
        fun json(version: String) = """{"skeleton":{"spine":"$version"},"bones":[{"name":"root"}]}""".encodeToByteArray()
        fun match(mod: ByteArray, game: ByteArray) = SkeletonVersion.forGame(ByteRegion(mod), ByteRegion(game))
        assertNull(match(json("3.8.99"), binary("3.8.99")))
        assertNull(match(binary("3.8.99"), json("3.8.99")))
        assertArrayEquals(json("3.8.9"), match(json("4.3.17"), binary("3.8.9")))
        assertArrayEquals(binary("3.8.9"), match(binary("4.3.17"), json("3.8.9")))
        assertThrows(UnityFormatException::class.java) { match(byteArrayOf(0), binary("3.8.99")) }
    }

    /** Optional real pair under -Pamr.samples, with a 4.3-tagged .skel and the matching game bundle. */
    @Test
    fun animatedModSurvivesTheFinalBundleRoundTrip() {
        val folder = System.getProperty("amr.samples")?.let(::File)
        assumeTrue(folder != null && listOf("amiya-4.3.17.ab", "original.ab").all { folder.resolve(it).isFile })
        fun file(name: String) = BundleFile.read(File(folder, name).readBytes())
        val base = file("original.ab")
        val mod = file("amiya-4.3.17.ab")
        val input = BundleContents.read(mod)
        val entry = input.spines.first { it.name.startsWith("dyn_illust_") && !it.name.endsWith("_Start") }
        val skel = input.textBytes(entry.skel)!!
        val atlas = SpineAtlas.parse(input.textBytes(entry.atlas)!!.decodeToString())
        val data = SkeletonBinary(atlas).read(skel)
        assertEquals("4.3.17", data.version)
        val animator = SpineAnimator(data)
        animator.play("Idle")
        val mesh = SpineMesh()
        val sides = IntArray(atlas.pages.size) { 1024 }
        fun frame(time: Float): List<Float> {
            animator.seek(time)
            animator.apply()
            mesh.build(animator.skeleton, sides, sides)
            assertTrue(mesh.batchCount > 0)
            return mesh.batches.take(mesh.batchCount).flatMap { it.positions.take(it.vertexCount * 2) }
        }
        assertTrue(frame(0f) != frame(.5f))
        val result = BundleMerger.merge(base, listOf(MergeLayer("mod", mod)), consume = true)
        val output = BundleContents.read(BundleFile.read(result.bytes!!))
        val actual = output.textBytes(entry.skel)!!
        val pristine = BundleContents.read(base).textBytes(entry.skel)!!
        val expected = SkeletonBinary(null).read(pristine).version
        assertEquals(expected, SkeletonBinary(atlas).read(actual).version)
        assertArrayEquals(skel, SkeletonVersion.forGame(ByteRegion(actual), ByteRegion(skel)))
        assertArrayEquals(input.textBytes(entry.atlas), output.textBytes(entry.atlas))
    }
}
