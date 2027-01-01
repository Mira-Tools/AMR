package org.qaqrevival.amr.unity

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.qaqrevival.amr.unity.assets.*
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.hd.HdCompute
import org.qaqrevival.amr.unity.hd.HdControl
import org.qaqrevival.amr.unity.hd.HdJob
import org.qaqrevival.amr.unity.hd.HdPages
import org.qaqrevival.amr.unity.hd.SpriteFit
import org.qaqrevival.amr.unity.hd.Upscaler
import org.qaqrevival.amr.unity.merge.*
import org.qaqrevival.amr.unity.serialized.*
import java.io.File
import kotlin.math.abs
import kotlin.math.sin

/** Unmodified Android bundles with made-up pixels: `-Pamr.native -Pamr.originals=<folder>`. Prints numbers only. */
class HdMergeTest {
    private val folder = System.getProperty("amr.originals")?.let(::File)?.takeIf { it.isDirectory }

    private fun read(file: File) = BundleFile.read(file.readBytes())
    private fun textures(bundle: BundleFile, file: SerializedFile) = file.objects.filter { it.classId == ClassId.TEXTURE_2D }
        .associate { it.pathId to checkNotNull(Textures.extract(file, it.pathId, bundle.resourceMap())) }

    /** Enlarges with Lanczos in place of a model: everything around it is the real thing. */
    private class Stub(var ready: Boolean = true) : HdPages, Upscaler {
        var pixels = 0L
        override fun enlarge(source: Raster, target: Raster, premultiplied: Boolean, regions: IntArray, control: HdControl): Boolean {
            source.resize(target.width, target.height).use { target.buffer().put(it.buffer()) }
            return true
        }

        override fun lookup(job: HdJob): PackedPage? = if (ready) HdCompute.page(job, this).also { pixels += job.sourcePixels } else null
    }

    /** What the two ways of drawing a sprite read, as a share of its page. */
    private fun mapping(file: SerializedFile, sprite: Map<String, Any?>): List<Float> {
        val rd = sprite.map("m_RD")!!
        val page = ParsedObject(file, file.objectByPathId(SpriteFit.page(sprite)!!)!!).metadata
        val w = page.int("m_Width")
        val h = page.int("m_Height")
        val m = rd["downscaleMultiplier"] as Float
        val r = rd.map("textureRect")!!
        fun f(v: Map<String, Any?>, k: String) = v[k] as Float
        val image = listOf(f(r, "x") / w, f(r, "y") / h, (f(r, "x") + f(r, "width")) / w, (f(r, "y") + f(r, "height")) / h).map { it * m }
        val uv = rd.map("uvTransform")!!
        val data = java.nio.ByteBuffer.wrap(rd.map("m_VertexData")!!["m_DataSize"] as ByteArray).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val count = rd.map("m_VertexData")!!.int("m_VertexCount")
        val us = List(count) { (data.getFloat(it * 12) * f(uv, "x") + f(uv, "y")) / w * m }
        val vs = List(count) { (data.getFloat(it * 12 + 4) * f(uv, "z") + f(uv, "w")) / h * m }
        return image + listOf(us.min(), vs.min(), us.max(), vs.max())
    }

    @Test fun enlargedArtworkKeepsEverySpriteInPlaceAndTouchesNothingElse() {
        assumeTrue(folder != null && NativeKernels.available)
        var sprites = 0
        var pixels = 0L
        var size = 0L
        var grown = 0L
        for ((n, file) in folder!!.listFiles()!!.filter { it.extension == "ab" }.sorted().withIndex()) {
            val base = read(file)
            val before = SerializedFile.read(base.serializedNodes.single().data)
            val old = textures(base, before)
            val stub = Stub()
            val start = System.nanoTime()
            val result = BundleMerger.merge(base, emptyList(), codec = TextureCodec(hd = stub), enhance = true)
            val time = (System.nanoTime() - start) / 1_000_000
            assertTrue(result.waiting.isEmpty())
            val out = BundleFile.read(result.bytes!!)
            val after = SerializedFile.read(out.serializedNodes.single().data)
            val new = textures(out, after)
            assertEquals(before.objects.map { it.pathId }, after.objects.map { it.pathId })
            val changed = hashSetOf<Long>()
            for ((id, t) in new) {
                val o = old.getValue(id)
                if (t.width == o.width) assertArrayEquals(o.data, t.data) else {
                    changed += id
                    val v = ParsedObject(after, after.objectByPathId(id)!!).metadata
                    assertTrue(maxOf(t.width, t.height) <= 4096 && t.width >= o.width * 1.25)
                    assertEquals(v.int("m_CompleteImageSize"), t.data.size)
                    assertTrue(v.int("m_MipCount") in 1..2)
                    if (v.int("m_MipCount") == 2) assertEquals(TextureFormat.chain(t.format, t.width, t.height), t.data.size.toLong())
                    if (v.int("m_MipCount") == 2) assertEquals(2, v.map("m_TextureSettings")!!.int("m_FilterMode"))
                }
            }
            var error = 0f
            for (obj in before.objects) {
                val next = after.objectByPathId(obj.pathId)!!
                if (obj.classId == ClassId.TEXTURE_2D) continue
                val a = if (obj.classId == ClassId.SPRITE) ParsedObject(before, obj).value else null
                if (a == null || SpriteFit.page(a) !in changed) {
                    assertArrayEquals(obj.data, next.data)
                    continue
                }
                sprites++
                val b = ParsedObject(after, next).value
                for (key in listOf("m_Rect", "m_Pivot", "m_Border", "m_Offset", "m_PixelsToUnits")) assertEquals(a[key], b[key])
                assertEquals(a.map("m_RD")!!["uvTransform"], b.map("m_RD")!!["uvTransform"])
                // Both ways of drawing now show the page from corner to corner.
                for ((i, v) in mapping(after, b).withIndex()) error = maxOf(error, abs(v - if (i % 4 < 2) 0f else 1f))
            }
            assertTrue("$error", error <= 1e-4f)
            pixels += stub.pixels
            size += file.length()
            grown += result.output!!.size
            fun mib(all: Map<Long, TextureData>) = all.values.sumOf { it.data.size.toLong() } / 1048576.0
            println("bundle %d: %d pages enlarged of %d, textures %.1f -> %.1f MiB, file %.1f -> %.1f MiB, sprite error %.1e, %d ms".format(
                n, result.enhancedPages, old.size, mib(old), mib(new), file.length() / 1048576.0, result.output!!.size / 1048576.0, error, time))
        }
        assertTrue(sprites > 0)
        // What the estimate in the app is based on.
        println("all: %.2f source pixels to enlarge for a byte of file, files grow to %.2f of their size".format(pixels.toDouble() / size, grown.toDouble() / size))
    }

    @Test fun aPageThatIsNotReadyIsReportedAndLeftAsItIs() {
        assumeTrue(folder != null && NativeKernels.available)
        val file = folder!!.listFiles()!!.filter { it.extension == "ab" }.min()
        val stub = Stub(ready = false)
        val codec = TextureCodec(hd = stub)
        val result = BundleMerger.merge(read(file), emptyList(), codec = codec, enhance = true)
        assertNull(result.output)
        assertTrue(result.waiting.isNotEmpty())
        assertEquals(result.waiting.map { it.digest }, BundleMerger.waitingPages(read(file), emptyList(), codec).map { it.digest })
    }

    /** A picture that covers more than the game's own must not be cut at the old outline. */
    @Test fun aReplacedPictureIsShownWholeAndAModsOwnSpriteIsKept() {
        assumeTrue(folder != null && NativeKernels.available)
        val file = folder!!.listFiles()!!.first { it.name.endsWith("char_4132_ascln.ab") }
        val base = SerializedFile.read(read(file).serializedNodes.single().data)
        val trimmed = base.objects.first { obj ->
            obj.classId == ClassId.SPRITE && ParsedObject(base, obj).value.let { it.map("m_RD")!!.map("textureRect")!!["width"] != it.map("m_Rect")!!["width"] }
        }
        val page = SpriteFit.page(ParsedObject(base, trimmed).value)!!
        fun mod(ownSprite: Boolean) = read(file).also { bundle ->
            val sf = SerializedFile.read(bundle.serializedNodes.single().data)
            val texture = ParsedObject(sf, sf.objectByPathId(page)!!)
            val ref = StreamRefs.find(texture.tree!!.root, texture.value).single { it.size > 0 }
            val data = bundle.resourceMap().getValue(ref.nodeName)
            for (i in 0 until 4096 step 16) data[ref.offset.toInt() + i] = (data[ref.offset.toInt() + i].toInt() xor 1).toByte()
            if (ownSprite) {
                val sprite = ParsedObject(sf, sf.objectByPathId(trimmed.pathId)!!)
                sprite.value.map("m_RD")!!.map("textureRect")!!["width"] = 77f
                sprite.info.data = sprite.encode()
                bundle.serializedNodes.single().data = sf.write()
            }
        }
        for (own in listOf(false, true)) {
            val result = BundleMerger.merge(read(file), listOf(MergeLayer("m", mod(own))))
            val out = SerializedFile.read(BundleFile.read(result.bytes!!).serializedNodes.single().data)
            val sprite = ParsedObject(out, out.objectByPathId(trimmed.pathId)!!).value
            val rect = sprite.map("m_RD")!!.map("textureRect")!!
            assertEquals(if (own) 77f else sprite.map("m_Rect")!!["width"], rect["width"])
            assertEquals(1f, sprite.map("m_RD")!!["downscaleMultiplier"])
            if (!own) assertEquals(4, sprite.map("m_RD")!!.map("m_VertexData")!!.int("m_VertexCount"))
        }
    }

    /** Every picture of a PC outfit pack changed. As RGBA32 it did not fit the memory set aside on a phone. */
    @Test fun aWholePcPackIsConvertedInASmallHeap() {
        val pc = System.getProperty("amr.bundles")?.let(::File)
        assumeTrue(folder != null && pc != null && NativeKernels.available)
        for (name in listOf("char_002_amiya.ab", "char_4132_ascln.ab")) {
            val source = File(pc, "skinpack/$name").takeIf { it.isFile } ?: continue
            fun mod() = read(source).also { bundle ->
                val sf = SerializedFile.read(bundle.serializedNodes.single().data)
                for (obj in sf.objects) if (obj.classId == ClassId.TEXTURE_2D) {
                    val texture = ParsedObject(sf, obj)
                    val ref = StreamRefs.find(texture.tree!!.root, texture.value).singleOrNull { it.size > 0 } ?: continue
                    val data = bundle.resourceMap().getValue(ref.nodeName)
                    val at = ref.offset.toInt() + ref.size.toInt() / 2 / 16 * 16
                    data[at] = (data[at].toInt() xor 0x33).toByte()
                }
            }
            val base = read(File(folder, name))
            val before = textures(base, SerializedFile.read(base.serializedNodes.single().data)).values.sumOf { it.data.size.toLong() }
            val codec = TextureCodec(StockTextures(File("../app/src/main/assets/stock_pc.bin").readBytes()))
            val delta = BundleMerger.delta(base, mod(), codec).delta
            val start = System.nanoTime()
            val result = BundleMerger.merge(base, listOf(MergeLayer("m", { mod() }, delta)), consume = true, codec = codec)
            val time = (System.nanoTime() - start) / 1_000_000
            val out = BundleFile.read(result.output!!.toByteArray())
            val sf = SerializedFile.read(out.serializedNodes.single().data)
            val after = textures(out, sf)
            assertTrue(after.values.none { TextureFormat.isDesktop(it.format) || it.pathId in delta && it.format == TextureFormat.RGBA32 })
            val plain = after.values.filter { it.pathId in delta }.sumOf { it.width.toLong() * it.height * if (it.format == TextureFormat.ASTC_6X6) 1 else 4 }
            println("%s: %d textures converted in %d ms, all textures %.1f -> %.1f MiB, the converted ones as RGBA32 %.1f MiB, heap %d MiB".format(
                name, delta.size, time, before / 1048576.0, after.values.sumOf { it.data.size.toLong() } / 1048576.0, plain / 1048576.0, Runtime.getRuntime().maxMemory() shr 20))
        }
    }

    @Test fun targetsAndContentKeys() {
        assertEquals(2048 to 1024, HdJob.target(1024, 512))
        assertEquals(4096 to 4096, HdJob.target(2560, 2560))
        assertNull(HdJob.target(3300, 3300))
        assertNull(HdJob.target(48, 48))
        fun page(seed: Int, name: String) = TextureData(1, name, 128, 128, TextureFormat.RGBA32, ByteArray(128 * 128 * 4) { (sin(it * .01 * seed) * 90).toInt().toByte() })
        fun job(t: TextureData, pma: Boolean = false) = HdJob.of(t, null, pma, false)!!
        assertEquals(job(page(1, "a")).digest, job(page(1, "b")).digest)
        assertNotEquals(job(page(1, "a")).digest, job(page(2, "a")).digest)
        assertNotEquals(job(page(1, "a")).digest, job(page(1, "a"), true).digest)
        assertEquals(2, job(page(1, "a")).levels)
    }

    @Test fun transparentPaddingLendsNoColourAndPremultipliedPagesStayBounded() {
        assumeTrue(NativeKernels.available)
        val n = 64
        // A red disc on black padding, soft at its edge.
        fun disc(premultiplied: Boolean) = IntArray(n * n) { i ->
            val d = kotlin.math.hypot(i % n - 31.5, i / n - 31.5)
            val a = ((24 - d) * 40).toInt().coerceIn(0, 255)
            (a shl 24) or ((if (premultiplied) 200 * a / 255 else if (a == 0) 0 else 200) shl 16)
        }
        for (premultiplied in listOf(false, true)) Raster.of(disc(premultiplied), n)!!.use { page ->
            assertEquals(premultiplied, page.looksPremultiplied())
            page.prepare(premultiplied)
            page.resize(n * 2, n * 2).use { big ->
                big.restore(premultiplied)
                for (p in big.pixels()) {
                    val a = p ushr 24
                    val red = p ushr 16 and 255
                    if (premultiplied) assertTrue(red <= a) else if (a > 12) assertTrue("$red at $a", red in 194..206)
                }
            }
        }
    }
}
