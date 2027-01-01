package org.qaqrevival.amr.unity

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.qaqrevival.amr.unity.assets.BundleContents
import org.qaqrevival.amr.unity.assets.ClassId
import org.qaqrevival.amr.unity.assets.ParsedObject
import org.qaqrevival.amr.unity.assets.Raster
import org.qaqrevival.amr.unity.assets.SpineRole
import org.qaqrevival.amr.unity.assets.TextureFormat
import org.qaqrevival.amr.unity.assets.Textures
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.io.FormatReason
import org.qaqrevival.amr.unity.io.UnityFormatException
import org.qaqrevival.amr.unity.merge.BundleMerger
import org.qaqrevival.amr.unity.merge.BundleParts
import org.qaqrevival.amr.unity.merge.EmipPackage
import org.qaqrevival.amr.unity.merge.LooseArtwork
import org.qaqrevival.amr.unity.merge.MergeLayer
import org.qaqrevival.amr.unity.merge.ModelPatch
import org.qaqrevival.amr.unity.merge.TextureCodec
import org.qaqrevival.amr.unity.serialized.SerializedFile
import org.qaqrevival.amr.unity.serialized.UnityString
import org.qaqrevival.amr.unity.serialized.long
import org.qaqrevival.amr.unity.serialized.map
import org.qaqrevival.amr.unity.spine.SkeletonBinary
import org.qaqrevival.amr.unity.spine.SpineAtlas
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pictures, models and packages laid over real Android bundles under -Pamr.samples (any folder of
 * them). Their own pictures are never decoded: numbers of the same size stand in for them.
 */
class LooseTargetsTest {
    @get:Rule val temp = TemporaryFolder()

    private val codec = TextureCodec { tex -> Textures.decodeSoftware(tex) ?: IntArray(tex.width * tex.height) { -0x1000000 or it * 31 } }
    private fun platform(file: File) = BundleFile.read(file) { _, flags -> flags and 4 == 0 }.serializedNodes.singleOrNull()
        ?.let { SerializedFile.view(it.data).targetPlatform }

    private fun samples(platform: Int = 13): List<File> {
        val folder = System.getProperty("amr.samples")?.let(::File)
        assumeTrue("set -Pamr.samples and -Pamr.native", folder != null && Raster.available)
        return folder!!.walk().filter { it.extension == "ab" }.toList().filter { platform(it) == platform }
            .also { assumeTrue("needs bundles of platform $platform", it.isNotEmpty() || platform != 13) }
    }

    /** The two clients pack the same objects; a bundle of the other one shows layouts there is no Android sample of. */
    private fun asAndroid(file: File): BundleFile = BundleFile.read(file).also { bundle ->
        val node = bundle.serializedNodes.single()
        val sf = SerializedFile.view(node.data)
        if (sf.targetPlatform != 13) node.data = sf.also { it.targetPlatform = 13 }.write()
    }

    /** As smooth as artwork is, so that what the compression costs stays small beside a mistake. */
    private fun pixels(w: Int, h: Int, seed: Int) = LooseArtwork.Pixels(w, h, IntArray(w * h) { i ->
        val x = i % w * 255 / w
        val y = i / w * 255 / h
        val a = 128 + (x + seed) % 128 * 127 / 128
        (a shl 24) or (x shl 16) or (y shl 8) or (255 - (x + y) / 2)
    })

    /** The mean difference of one channel. */
    private class Error {
        private var sum = 0L
        private var count = 0L
        fun add(a: Int, b: Int) { sum += kotlin.math.abs(a - b); count++ }
        fun colour(a: Int, b: Int) = intArrayOf(16, 8, 0).forEach { add(a shr it and 255, b shr it and 255) }
        val mean: Double get() = if (count == 0L) 0.0 else sum.toDouble() / count
    }

    @Test fun picturesGoToTheTextureOrSpriteTheyAreNamedAfter() {
        var whole = 0
        var sheets = 0
        val refused = HashMap<String, Int>()
        for (file in samples() + samples(19)) {
            val base = asAndroid(file)
            val contents = BundleContents.read(base)
            val logical = contents.assetBundleName!!.lowercase()
            val images = contents.images + contents.faces.flatMap { set -> set.faces.map { it.image } + set.body }
            for (image in images.distinctBy { it.name.lowercase() }.filter { it.width <= 2048 && it.height <= 2048 }.take(6)) {
                val input = pixels(image.width, image.height, image.name.length)
                val expected = input.argb.copyOf()
                val (bytes, ids) = try {
                    BundleMerger.prepareArtwork(base, logical, listOf(LooseArtwork.Input(image.name, { input }, named = true)), codec)!!
                } catch (e: UnityFormatException) {
                    refused.merge("${e.reason} ${e.message!!.substringAfterLast(": ")}", 1, Int::plus)
                    continue
                }
                assertTrue(image.texture.color.pathId in ids)
                val result = BundleContents.read(BundleFile.read(bytes))
                val colour = Textures.decodeSoftware(result.texture(image.texture.color)!!)!!
                val stride = result.texture(image.texture.color)!!.width
                val mask = image.texture.alpha?.takeIf { it.pathId in ids }?.let { Textures.decodeSoftware(result.texture(it)!!)!! }
                val crop = image.crop
                val error = Error()
                for (y in 0 until image.height step 3) for (x in 0 until image.width step 3) {
                    val at = ((crop?.get(1) ?: 0) + y) * stride + (crop?.get(0) ?: 0) + x
                    val want = expected[y * image.width + x]
                    error.colour(want, colour[at])
                    if (image.texture.alpha == null) error.add(want ushr 24, colour[at] ushr 24)
                    else if (mask != null) error.add(want ushr 24, mask[at] shr 16 and 255)
                }
                assertTrue("${error.mean}", error.mean < 2)
                if (crop == null) whole++ else sheets++
            }
        }
        println("pictures: $whole textures, $sheets sprites on sheets, refused $refused")
        assertTrue(whole + sheets > 0)
    }

    /** No bundle at hand shares a texture between sprites any more; one sprite is narrowed to a part of its own. */
    @Test fun aSpriteThatIsAPartOfItsTextureIsLaidIntoIt() {
        for (file in samples()) {
            val base = BundleFile.read(file)
            val node = base.serializedNodes.single()
            val sf = SerializedFile.view(node.data)
            val sprite = sf.objects.filter { it.classId == ClassId.SPRITE }.map { ParsedObject(sf, it) }.firstOrNull { sprite ->
                sprite.value.map("m_RD")?.map("alphaTexture")?.long("m_PathID") == 0L
            } ?: continue
            val data = sprite.value.map("m_RD")!!
            val id = data.map("texture")!!.long("m_PathID")
            val rect = data.map("textureRect")!!
            for ((key, value) in listOf("x" to 10f, "y" to 20f, "width" to 60f, "height" to 40f)) rect[key] = value
            val offset = data.map("textureRectOffset")!!
            offset["x"] = 4f
            offset["y"] = 6f
            val full = sprite.value.map("m_Rect")!!
            full["width"] = 70f
            full["height"] = 50f
            sprite.info.data = sprite.encode()
            node.data = sf.write()
            val contents = BundleContents.read(base)
            val logical = contents.assetBundleName!!.lowercase()
            val before = codec.decode(contents.texture(org.qaqrevival.amr.unity.assets.ObjectRef(0, id))!!)!!
            // The sprite with the border the game cut off, twice as large.
            val input = LooseArtwork.Pixels(140, 100, IntArray(140 * 100) { 0x7F000000 or ((it % 140 / 2) shl 8) or (it / 140 / 2) })
            val (bytes, ids) = BundleMerger.prepareArtwork(base, logical, listOf(LooseArtwork.Input(sprite.name, { input }, named = true)), codec)!!
            assertTrue(id in ids)
            val tex = BundleContents.read(BundleFile.read(bytes)).texture(org.qaqrevival.amr.unity.assets.ObjectRef(0, id))!!
            val after = Textures.decodeSoftware(tex)!!
            val top = tex.height - 20 - 40
            val outside = Error()
            val within = Error()
            for (y in 0 until tex.height) for (x in 0 until tex.width) {
                val inside = x in 10 until 70 && y in top until top + 40
                val p = after[y * tex.width + x]
                if (!inside) outside.colour(before[y * tex.width + x], p)
                else {
                    within.add(x - 10 + 4, p shr 8 and 255)
                    within.add(y - top + 50 - 6 - 40, p and 255)
                }
            }
            assertTrue("${outside.mean} ${within.mean}", outside.mean < 2 && within.mean < 2)
            return
        }
        assumeTrue("no sprite without a mask among the samples", false)
    }

    @Test fun changedModelsReplaceTheGamesAndMayHaveMorePages() {
        var done = 0
        for (file in samples()) {
            val base = { BundleFile.read(file) }
            val before = BundleContents.read(base())
            val logical = before.assetBundleName!!.lowercase()
            val spine = before.spines.firstOrNull { it.role == SpineRole.BASE && it.pages.size == 1 } ?: continue
            val skel = before.textBytes(spine.skel)!!
            val text = before.textBytes(spine.atlas)!!.decodeToString().replace("\r", "")
            val old = SpineAtlas.parse(text)
            // The last picture moves to a page of its own, both named as an exporter would.
            val lines = text.trimEnd().split('\n')
            val start = lines.indexOfLast { it.isNotBlank() && !it.startsWith(" ") && ':' !in it }
            val header = lines.dropWhile { it.isBlank() }.takeWhile { !it.startsWith("  ") }.dropLast(1)
            val atlas = (listOf("export.png") + header.drop(1) + lines.dropWhile { it.isBlank() }.drop(header.size).let { it.take(start - lines.indexOf(header[0]) - header.size) } +
                "" + "export2.png" + header.drop(1) + lines.drop(start)).joinToString("\n") + "\n"
            assertEquals(2, SpineAtlas.parse(atlas).pages.size)
            assertEquals(old.regions.size, SpineAtlas.parse(atlas).regions.size)
            val (w, h) = old.pages.single().let { it.width to it.height }
            val key = if (spine.name.startsWith("build_")) spine.name else "build_" + spine.name
            val patch = ModelPatch(key, skel, atlas.encodeToByteArray(), listOf(Pair({ pixels(w, h, 1) }, null), Pair({ pixels(w, h, 2) }, null)))
            val built = patch.apply(base(), logical, codec)!!
            assertNull("the game's own model changes nothing",
                ModelPatch(key, skel, before.textBytes(spine.atlas)!!, listOf(Pair({ pixels(w, h, 1) }, null))).apply(base(), logical, codec))

            val delta = BundleMerger.delta(base(), BundleFile.read(built.bytes), codec)
            assertTrue(delta.added >= 2)
            val parts = BundleParts.inspect(built.bytes)!!
            val group = parts.groups(delta.delta).single()
            assertTrue(parts.loose(delta.delta).isEmpty())
            val cut = BundleMerger.Cutter(BundleFile.read(built.bytes)).cut(group.keys)
            val merged = BundleMerger.merge(base(), listOf(MergeLayer("m", { BundleFile.read(cut) }, group.delta, group.keys)), codec = codec).bytes!!
            for (bytes in listOf(built.bytes, cut, merged)) {
                val after = BundleContents.read(BundleFile.read(bytes))
                val model = after.spines.single { it.skel == spine.skel }
                assertEquals(2, model.pages.size)
                val layout = SpineAtlas.parse(after.textBytes(model.atlas)!!.decodeToString())
                for ((page, texture) in layout.pages.zip(model.pages)) {
                    val tex = after.texture(texture!!.color)!!
                    assertEquals(page.name.removeSuffix(".png"), tex.name)
                    assertEquals(w to h, tex.width to tex.height)
                }
                assertEquals(old.regions.size, SkeletonBinary(layout).read(after.textBytes(model.skel)!!).let { layout.regions.size })
            }
            assertEquals(before.spines.size, BundleContents.read(BundleFile.read(merged)).spines.size)

            // A JSON skeleton loses the ending that would have the game read it as binary.
            val json = """{"skeleton":{"spine":"3.8.99"},"bones":[{"name":"root"}]}""".encodeToByteArray()
            val other = ModelPatch(key, json, before.textBytes(spine.atlas)!!, listOf(Pair({ pixels(w, h, 1) }, null))).apply(base(), logical, codec)!!
            val change = BundleMerger.delta(base(), BundleFile.read(other.bytes), codec)
            val keys = BundleParts.inspect(other.bytes)!!.groups(change.delta).single().keys
            val result = BundleMerger.merge(base(), listOf(MergeLayer("j", { BundleFile.read(other.bytes) }, change.delta, keys)), codec = codec).bytes!!
            val sf = SerializedFile.view(BundleFile.read(result).serializedNodes.single().data)
            val asset = ParsedObject(sf, sf.objectByPathId(spine.skel.pathId)!!)
            assertFalse(asset.name, asset.name.endsWith(".skel"))
            assertArrayEquals(json, (asset.value["m_Script"] as UnityString).bytes)
            assertThrows(UnityFormatException::class.java) { ModelPatch("build_char_000_none", skel, atlas.encodeToByteArray(), emptyList()).apply(base(), logical, codec) }
            if (++done == 3) break
        }
        assertTrue("no base model with one page among the samples", done > 0)
    }

    @Test fun emipPackagesReplaceObjectsByTheirIds() {
        fun view(file: File) = SerializedFile.view(BundleFile.read(file).serializedNodes.single().data)
        val file = samples().sortedBy { it.length() }.first { file -> view(file).objects.any { it.classId == ClassId.MATERIAL } }
        val base = { BundleFile.read(file) }
        val sf = view(file)
        val target = sf.objects.first { it.classId == ClassId.MATERIAL }
        val changed = ParsedObject(sf, target).also { it.value["m_Name"] = UnityString.of("changed") }.encode()
        fun write(database: Boolean, payload: ByteArray, id: Long = target.pathId): File {
            val out = ByteBuffer.allocate(payload.size + 1000).order(ByteOrder.LITTLE_ENDIAN)
            fun text(value: String) { out.putShort(value.length.toShort()).put(value.toByteArray()) }
            out.put("EMIP".toByteArray()).put((if (database) 1 else 0).toByte())
            text("Name"); text("Maker"); text("What it does")
            out.putInt(1).put(1)
            text("C:\\mods\\${file.name}")
            out.putInt(1).putShort(4).put(0)
            text("CAB-1"); text("CAB-1")
            out.put(1).putLong(2)
            for (kind in listOf(0, 2)) {
                out.putShort(kind.toShort()).put(1).put(1).putInt(0).putLong(if (kind == 0) 77 else id).putInt(target.classId).putShort(-1).putInt(1).putInt(0).putLong(5)
                if (kind == 2) out.put(0).put(1).put(ByteArray(16)).put(0).put(0).putLong(payload.size.toLong()).put(payload)
            }
            return temp.newFile().apply { writeBytes(out.array().copyOf(out.position())) }
        }
        val pack = EmipPackage.read(write(false, changed))
        assertEquals(listOf("Name", "Maker", "What it does"), listOf(pack.name, pack.author, pack.description))
        val item = pack.targets.single()
        assertTrue(item.path.endsWith(file.name))
        val bytes = pack.apply(base(), item)!!
        assertEquals(setOf(target.pathId), BundleMerger.delta(base(), BundleFile.read(bytes)).delta)
        fun reason(block: () -> Unit) = assertThrows(UnityFormatException::class.java) { block() }.reason
        assertEquals(FormatReason.INCOMPATIBLE, reason { EmipPackage.read(write(true, changed)) })
        assertEquals(FormatReason.INCOMPATIBLE, reason { EmipPackage.read(write(false, changed.copyOf(changed.size - 4))).let { it.apply(base(), it.targets.single()) } })
        assertEquals(FormatReason.INCOMPATIBLE, reason { EmipPackage.read(write(false, changed, 12345)).let { it.apply(base(), it.targets.single()) } })
        assertEquals(FormatReason.DAMAGED, reason { EmipPackage.read(temp.newFile().apply { writeBytes("EMIP".toByteArray() + ByteArray(7) + byteArrayOf(-1, -1, -1, -1)) }) })
    }

    @Test fun resizingKeepsFlatAreasAndWeighsColoursByAlpha() {
        val flat = LooseArtwork.resize(LooseArtwork.Pixels(7, 5, IntArray(35) { -0x7F0A141E }), 3, 11)
        assertTrue(flat.argb.all { it == -0x7F0A141E })
        val edge = LooseArtwork.resize(LooseArtwork.Pixels(2, 1, intArrayOf(-1, 0x00FF0000)), 1, 1).argb.single()
        assertEquals("invisible red does not tint the edge", 0xFFFFFF, edge and 0xFFFFFF)
    }
}
