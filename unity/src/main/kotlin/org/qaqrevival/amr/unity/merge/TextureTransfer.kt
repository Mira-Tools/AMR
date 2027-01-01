package org.qaqrevival.amr.unity.merge

import org.qaqrevival.amr.unity.ark.LogicalPath
import org.qaqrevival.amr.unity.assets.*
import org.qaqrevival.amr.unity.bundle.StreamRange
import org.qaqrevival.amr.unity.hd.HdJob
import org.qaqrevival.amr.unity.hd.HdPages
import org.qaqrevival.amr.unity.hd.SpriteFit
import org.qaqrevival.amr.unity.io.FormatReason
import org.qaqrevival.amr.unity.io.UnityFormatException
import org.qaqrevival.amr.unity.serialized.*
import org.qaqrevival.amr.unity.spine.SpineAtlas

/** What reading and writing textures needs besides the native library. [hd] holds the enlarged pages that
 * are ready; without it nothing is enlarged. Tests replace [decode] to need no library at all. */
class TextureCodec(
    val stock: StockTextures? = null,
    val stockPng: ((String, String, LooseArtwork.Pixels) -> Boolean)? = null,
    val hd: HdPages? = null,
    val decode: (TextureData) -> IntArray? = Textures::decodeSoftware,
) {
    /** The same with other enlarged pages. */
    fun with(hd: HdPages) = TextureCodec(stock, stockPng, hd, decode)

    internal fun pixels(texture: TextureData): IntArray? {
        if (texture.width !in 1..8192 || texture.height !in 1..8192 ||
            texture.width.toLong() * texture.height > TextureQuality.MAX_PIXELS) return null
        return decode(texture)?.takeIf { it.size == texture.width * texture.height }
    }
}

internal fun Int.isDesktopBlock() = TextureFormat.isDesktop(this)

/** The textures a page is made of, still as they were stored. */
internal class PageSource(val color: TextureData, val mask: TextureData?, val premultiplied: Boolean) {
    /** Whether the page can be read at all, told from its descriptors. */
    fun readable(codec: TextureCodec): Boolean {
        if (color.width.toLong() * color.height > TextureQuality.MAX_PIXELS) return false
        if (mask != null && mask.width.toLong() * color.height != mask.height.toLong() * color.width) return false
        if (!Raster.available) return pixels(codec) != null
        return color.mipSize != null && (mask == null || mask.mipSize != null)
    }

    fun pixels(codec: TextureCodec): Surface? {
        val rgb = codec.pixels(color) ?: return null
        if (mask != null) {
            if (mask.width.toLong() * color.height != mask.height.toLong() * color.width) return null
            val alpha = codec.pixels(mask) ?: return null
            Textures.applyAlphaInPlace(rgb, alpha, color.width, color.height, mask.width, mask.height)
        }
        return Surface(color.width, color.height, rgb, premultiplied && TextureQuality.looksPremultiplied(rgb))
    }

    fun raster(): Raster? = Raster.read(color, mask)

    /** The page with its longer side at most [limit]. */
    fun reduced(limit: Int): Surface? {
        val side = maxOf(color.width, color.height)
        val read = Raster.read(color, mask, maxOf(1, side / limit)) ?: return null
        val small = read.use { if (maxOf(it.width, it.height) <= limit) it.pixels() to (it.width to it.height) else {
            val w = maxOf(1, (it.width.toLong() * limit / maxOf(it.width, it.height)).toInt())
            val h = maxOf(1, (it.height.toLong() * limit / maxOf(it.width, it.height)).toInt())
            it.resize(w, h).use { r -> r.pixels() to (w to h) }
        } }
        val (pixels, size) = small
        return Surface(size.first, size.second, pixels, premultiplied && TextureQuality.looksPremultiplied(pixels))
    }

    /** Equal decoded pixels in the same alpha convention, whatever formats they were stored in. */
    fun shows(other: PageSource, codec: TextureCodec): Boolean {
        if (color.width != other.color.width || color.height != other.color.height) return false
        if (Raster.available) raster()?.use { a ->
            other.raster()?.use { b ->
                return a.sameAs(b) && (premultiplied == other.premultiplied || !a.looksPremultiplied())
            }
        }
        val a = pixels(codec) ?: return false
        val b = other.pixels(codec) ?: return false
        return a.pma == b.pma && TextureQuality.equivalent(a.data, a.w, a.h, b.data, b.w, b.h)
    }
}

/** A transferable page, including its explicit red-channel coverage texture if any. */
internal class Page(
    val pair: TexturePair, val spine: SpineEntry?, val fixed: Boolean, val primary: Boolean,
    internal val atlas: Lazy<SpineAtlas?>? = null, private val index: Int = 0,
) {
    val id = pair.color.pathId
    val mask = pair.alpha?.pathId
    val ids = setOfNotNull(id, mask)

    /** May get another resolution: artwork whose users go by shares of the page, not by its pixels. A
     * skeleton does when its atlas states the size its regions were measured at. */
    val scalable: Boolean
        get() = primary && !fixed && (spine == null || atlas?.value?.pages?.let { pages ->
            pages.isNotEmpty() && pages.all { it.width > 0 && it.height > 0 }
        } == true)

    fun enlargement(source: PageSource): HdJob? =
        if (!scalable) null else HdJob.of(source.color, source.mask, source.premultiplied, mask != null, atlas?.value, index)

    fun source(read: (Long) -> TextureData?): PageSource? {
        val color = read(id) ?: return null
        val coverage = if (mask == null) null else read(mask) ?: return null
        return PageSource(color, coverage, pair.premultiplied)
    }

    fun pixels(read: (Long) -> TextureData?, codec: TextureCodec): Surface? = source(read)?.pixels(codec)
}

class Surface(val w: Int, val h: Int, val data: IntArray, val pma: Boolean) {
    /** Unity mip 0 is bottom-up. A linked mask owns coverage, so leave the colour opaque. */
    fun encode(mask: Boolean, split: Boolean): ByteArray {
        val bytes = ByteArray(data.size * if (mask) 1 else 4)
        var pos = 0
        for (y in h - 1 downTo 0) for (x in 0 until w) {
            val p = data[y * w + x]
            if (!mask) {
                bytes[pos++] = (p ushr 16).toByte()
                bytes[pos++] = (p ushr 8).toByte()
                bytes[pos++] = p.toByte()
            }
            bytes[pos++] = if (split && !mask) -1 else (p ushr 24).toByte()
        }
        return bytes
    }

    /** Compressed for the phone. The uncompressed form is only for tests without the native library. */
    internal fun pack(split: Boolean): PackedPage {
        Raster.of(data, w)?.use { return it.encode(split) }
        return PackedPage(w, h, TextureFormat.RGBA32, encode(false, split), if (split) TextureFormat.R8 else 0,
            if (split) encode(true, true) else null)
    }
}

internal class Pages(
    file: SerializedFile, resources: Map<String, ByteArray>, slices: Map<StreamRange, ByteArray> = emptyMap(),
    index: IndexedBundle? = null,
) {
    val contents = BundleContents.read(listOf(file), resources, keepCompanions = true, slices = slices, index = index)
    val name = LogicalPath.of(contents.assetBundleName.orEmpty()).lowercase()
    val entries: Map<Long, Page>
    val names = file.objects.filter { it.classId == ClassId.TEXTURE_2D }.associate { it.pathId to ParsedObject(file, it).name }
    val named = names.keys.groupBy { names.getValue(it) }
    val shared: Set<Long>


    init {
        // Pages read by the pixel, which have to keep their size: sprite atlases, sliced and packed sprites.
        val packed = file.objects.any { it.classId == ClassId.SPRITE_ATLAS }
        val fixed = mutableSetOf<Long>()
        for (obj in file.objects) if (obj.classId == ClassId.SPRITE) {
            val sprite = ParsedObject(file, obj).value
            if (SpriteFit.rigid(sprite)) SpriteFit.page(sprite)?.let(fixed::add)
        }
        val pages = mutableListOf<Page>()
        for (spine in contents.spines) {
            val bounds = lazy {
                val text = contents.textBytes(spine.atlas)?.decodeToString()
                if (text == null) null else runCatching { SpineAtlas.parse(text) }.getOrNull()
            }
            for ((index, pair) in spine.pages.withIndex()) {
                if (pair != null) pages += Page(pair, spine, packed || pair.color.pathId in fixed, true, bounds, index)
            }
        }
        fun add(image: ImageEntry) {
            pages += Page(image.texture, null, packed || image.texture.color.pathId in fixed, image.primary)
        }
        contents.images.forEach(::add)
        for (set in contents.faces) {
            add(set.body)
            set.faces.forEach { add(it.image) }
        }
        val grouped = pages.groupBy { it.id }
        entries = grouped.mapNotNull { (id, uses) ->
            val page = uses.distinctBy { it.pair }.singleOrNull() ?: return@mapNotNull null
            if (page.pair.fallbackAlpha) return@mapNotNull null
            id to page
        }.toMap()
        shared = pages.filter { it.mask != null }.groupBy { it.mask!! }.filterValues { uses ->
            uses.distinctBy { it.id }.size > 1
        }.keys
    }

    fun read(id: Long): TextureData? = contents.texture(ObjectRef(0, id))
}

/** Texture-only transfer never imports a foreign material, script, shader or dependency.
 * Report source IDs for saved selections, and target IDs for ownership/conflicts. */
internal class TextureTransfer(
    private val base: SerializedFile, baseResources: Map<String, ByteArray>,
    private val mod: SerializedFile, modResources: Map<String, ByteArray>,
    private val codec: TextureCodec,
) {
    private val dst = Pages(base, baseResources)
    private val src = Pages(mod, modResources)
    private val sourceParts by lazy { BundleParts.read(mod)?.objects.orEmpty() }
    private val targetParts by lazy { BundleParts.read(base)?.objects.orEmpty() }

    private fun match(page: Page): Page? {
        val name = src.names[page.id]?.takeIf { it.isNotBlank() } ?: return null
        val target = if (dst.names[page.id] == name) page.id else {
            if (src.named[name]?.size != 1) return null
            dst.named[name]?.singleOrNull() ?: return null
        }
        return dst.entries[target]
    }

    private fun compatible(page: Page, target: Page): Boolean {
        val s = page.spine ?: return target.spine == null
        val d = target.spine ?: return false
        fun same(a: ObjectRef, b: ObjectRef): Boolean {
            val left = src.contents.textBytes(a) ?: return false
            val right = dst.contents.textBytes(b) ?: return false
            return left.contentEquals(right)
        }
        return s.name == d.name && page.pair.premultiplied == target.pair.premultiplied &&
            same(s.skel, d.skel) && same(s.atlas, d.atlas)
    }

    fun transfer(
        wanted: Set<Long>?, parts: Set<String>?,
        write: ((Page, PageSource) -> Unit)?,
    ): Set<Long> {
        if (src.name.isBlank() || src.name != dst.name || src.names.isEmpty()) {
            throw UnityFormatException("PC texture bundle has no matching Android asset bundle", reason = FormatReason.INCOMPATIBLE)
        }
        val changed = linkedSetOf<Long>()
        val claimed = hashSetOf<Long>()
        val selected = hashSetOf<String>()
        if (wanted != null && !src.names.keys.containsAll(wanted)) throw UnityFormatException("Missing selected texture")
        val known = codec.stock.takeUnless { mod.targetPlatform == 13 }
        // Never discard a changed, unresolved texture just because a different page matched.
        val pending = src.names.keys.filterTo(mutableSetOf()) { id ->
            (wanted == null || id in wanted) && (known == null || src.read(id)?.let { known.contains(src.name, it) } != true)
        }
        for (page in src.entries.values) {
            if (page.ids.none { it in pending }) continue
            val keys = parts?.filter { key -> sourceParts[key]?.any { it in page.ids } == true }
            if (keys != null && keys.isEmpty()) continue
            val target = match(page) ?: continue
            if (page.mask in src.shared || target.mask in dst.shared) continue
            val source = page.source(src::read)?.takeIf { it.readable(codec) } ?: continue
            val w = source.color.width
            val h = source.color.height
            val baseTexture = dst.read(target.id) ?: continue
            if (baseTexture.width.toLong() * h != baseTexture.height.toLong() * w) continue
            if (wanted == null && w == baseTexture.width && h == baseTexture.height && page.ids.none { id ->
                    id in pending && known != null && src.read(id)?.let { known.covers(src.name, it) } == true
                } && target.source(dst::read)?.let { source.shows(it, codec) } == true) {
                pending.removeAll(page.ids)
                continue
            }
            if ((target.fixed && (baseTexture.width != w || baseTexture.height != h)) ||
                !compatible(page, target) || target.ids.any { it in claimed }) continue
            if (keys != null) {
                if (keys.any { key -> targetParts[key]?.containsAll(target.ids) != true } ||
                    targetParts.any { (key, ids) -> key !in parts && ids.any { it in target.ids } } ||
                    sourceParts.any { (key, ids) -> key !in parts && ids.any { it in page.ids } }) {
                    throw UnityFormatException("Shared or relocated PC texture ${page.id}", reason = FormatReason.INCOMPATIBLE)
                }
                selected += keys
            }
            claimed += target.ids
            pending.removeAll(page.ids)
            changed += page.ids
            write?.invoke(target, source)
        }
        // An update can move an effect texture into a bundle operators share. The pages of a part's
        // models and its pictures have to be there; of the rest the game's own are used.
        if (changed.isNotEmpty()) pending.removeAll { id ->
            src.names[id] !in dst.named && src.entries.values.any { !it.primary && id in it.ids }
        }
        if (changed.isEmpty() && pending.isEmpty() && parts == null && src.contents.spines.any { spine ->
                dst.contents.spines.none { other ->
                    spine.name == other.name &&
                        src.contents.textBytes(spine.skel)?.contentEquals(dst.contents.textBytes(other.skel)) == true &&
                        src.contents.textBytes(spine.atlas)?.contentEquals(dst.contents.textBytes(other.atlas)) == true
                }
            }) throw UnityFormatException("PC skeleton or atlas differs without a transferable texture", reason = FormatReason.INCOMPATIBLE)
        if (parts != null && (parts.isEmpty() || !selected.containsAll(parts)) ||
            pending.any { id -> parts == null || parts.any { key -> id in sourceParts[key].orEmpty() } }) {
            throw UnityFormatException("Unmatched PC texture, unsupported format or incompatible atlas: ${pending.take(3)}", reason = FormatReason.INCOMPATIBLE)
        }
        return changed
    }
}
