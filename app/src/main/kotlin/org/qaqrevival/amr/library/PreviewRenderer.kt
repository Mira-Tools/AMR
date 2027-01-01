package org.qaqrevival.amr.library

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import org.qaqrevival.amr.unity.assets.BundleContents
import org.qaqrevival.amr.unity.assets.ClassId
import org.qaqrevival.amr.unity.assets.Raster
import org.qaqrevival.amr.unity.assets.SpineRole
import org.qaqrevival.amr.unity.assets.TextureData
import org.qaqrevival.amr.unity.assets.Textures
import org.qaqrevival.amr.unity.assets.resourceMap
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.merge.ImportBundle
import org.qaqrevival.amr.unity.serialized.SerializedFile
import org.qaqrevival.amr.viewer.SpineSnapshot
import org.qaqrevival.amr.viewer.ViewerDecode
import org.qaqrevival.amr.viewer.Pixels
import org.qaqrevival.amr.viewer.ViewerMedia

/**
 * Renders previews of what bundles show.
 */
object PreviewRenderer {
    private const val MAX_SIDE = 1280

    /**
     * Pictures of what [bundle] shows, up to [limit]: a still of animated artwork, else the
     * artwork pictures, else a still of a model. Atlas pages (the pieces a Spine skeleton is cut
     * into) are never picked.
     *
     * @param changed the objects a mod is known to change. Of an album's pictures, one that the
     * mod changes comes first: two mods for the same album that differ elsewhere would otherwise
     * both show its first picture, unchanged in either.
     */
    fun render(bundle: BundleFile, limit: Int, media: ViewerMedia, changed: Set<Long> = emptySet(), textureOnly: Boolean = false) =
        render(ImportBundle(bundle), limit, media, changed, textureOnly)

    fun render(bundle: ImportBundle, limit: Int, media: ViewerMedia, changed: Set<Long>, textureOnly: Boolean): List<Bitmap> {
        val contents = if (textureOnly) BundleContents.readTexturePatch(bundle.full(), changed)
            else runCatching { bundle.contents() }.getOrNull() ?: return renderTextures(bundle.full(), limit)
        val results = ArrayList<Bitmap>()
        fun spines(roles: Set<SpineRole>, changedOnly: Boolean = false) {
            for (entry in contents.spines.filter { it.role in roles }) {
                if (changedOnly && entry.pages.filterNotNull().none { it.color.pathId in changed || it.alpha?.pathId in changed }) continue
                if (results.size >= limit) return
                val still = runCatching {
                    SpineSnapshot.render(ViewerDecode.spine(contents, entry, media, pageSide = MAX_SIDE), media, MAX_SIDE)
                }.getOrNull()
                still?.asAndroidBitmap()?.let { results += it }
            }
        }
        spines(setOf(SpineRole.DYNAMIC))
        fun touched(image: org.qaqrevival.amr.unity.assets.ImageEntry) =
            image.texture.color.pathId in changed || image.texture.alpha?.pathId?.let { it in changed } == true
        if (changed.isNotEmpty() && contents.images.none(::touched))
            spines(setOf(SpineRole.FRONT, SpineRole.BACK, SpineRole.BATTLE, SpineRole.BASE), changedOnly = true)
        for (image in contents.images.filter { it.primary }.sortedWith(compareByDescending<org.qaqrevival.amr.unity.assets.ImageEntry> { touched(it) }.thenByDescending { score(it.name) })) {
            if (results.size >= limit) break
            runCatching { ViewerDecode.image(contents, image, MAX_SIDE, media) }.getOrNull()?.asAndroidBitmap()?.let { results += it }
        }
        contents.faces.firstOrNull()?.takeIf { results.size < limit }?.let { set ->
            runCatching { ViewerDecode.image(contents, set.body, MAX_SIDE, media) }.getOrNull()?.asAndroidBitmap()?.let { results += it }
        }
        if (results.isEmpty()) spines(setOf(SpineRole.FRONT, SpineRole.BATTLE, SpineRole.BASE, SpineRole.OTHER))
        return results.ifEmpty { if (!textureOnly && contents.spines.isEmpty()) renderTextures(bundle.full(), limit) else emptyList() }
    }

    /** Picks the most illustration-like textures of [bundle] and renders up to [limit] of them. */
    private fun renderTextures(bundle: BundleFile, limit: Int): List<Bitmap> {
        val resources = bundle.resourceMap()
        val results = ArrayList<Bitmap>()
        for (node in bundle.serializedNodes) {
            val sf = runCatching { SerializedFile.view(node.data) }.getOrNull() ?: continue
            val textures = sf.objects.filter { it.classId == ClassId.TEXTURE_2D }
                .mapNotNull { runCatching { Textures.extract(sf, it.pathId, resources) }.getOrNull() }
            val alphaByBase = textures.filter { it.isAlphaTexture }.associateBy { it.baseName.lowercase() }
            val candidates = textures.filter { !it.isAlphaTexture && it.width >= 128 && it.height >= 128 }
                .sortedWith(compareByDescending<TextureData> { score(it.name) }.thenByDescending { it.width.toLong() * it.height })
            for (texture in candidates) {
                if (results.size >= limit) return results
                val color = decode(texture) ?: continue
                val alpha = alphaByBase[texture.name.lowercase()]?.let { decode(it) }
                results += if (alpha != null) combine(color, alpha) else color
            }
        }
        return results
    }

    private fun score(name: String): Int {
        val n = name.lowercase()
        return when {
            // A name card's own picture, ahead of the strips and side panels cut for its layouts.
            n == "bg" -> 4
            n.startsWith("char_") || n.startsWith("illust_") -> 3
            n.startsWith("dyn_") || n.startsWith("avg_") || n.startsWith("bg_") -> 2
            n.startsWith("build_") || n.startsWith("front_") || n.startsWith("back_") -> 0
            else -> 1
        }
    }

    /** Decodes [texture], no larger than [maxSide] on its longer side. */
    fun decode(texture: TextureData, maxSide: Int = MAX_SIDE): Bitmap? {
        val pixels = decodeRaw(texture, maxSide) ?: return null
        return Bitmap.createBitmap(pixels.argb, pixels.width, pixels.height, Bitmap.Config.ARGB_8888)
    }

    /**
     * Decodes [texture] to ARGB values exactly as stored (no alpha conversion), no larger than
     * [maxSide] on its longer side.
     */
    fun decodeRaw(texture: TextureData, maxSide: Int): Pixels? {
        if (maxSide <= 0 || texture.width !in 1..8192 || texture.height !in 1..8192) return null
        val side = maxOf(texture.width, texture.height)
        val step = maxOf(1, side / maxSide)
        if (side <= step * maxSide) return Textures.decodeScaled(texture, step)?.let {
            Pixels(maxOf(1, texture.width / step), maxOf(1, texture.height / step), it)
        }
        return Raster.read(texture, step = step)?.use { read ->
            read.fitting(maxSide).use { Pixels(it.width, it.height, it.pixels()) }
        }
    }

    /** Arknights keeps alpha in a separate texture's red channel. */
    private fun combine(color: Bitmap, alpha: Bitmap): Bitmap {
        val w = color.width
        val h = color.height
        val a = if (alpha.width != w || alpha.height != h) Bitmap.createScaledBitmap(alpha, w, h, true) else alpha
        val c = IntArray(w * h)
        val m = IntArray(w * h)
        color.getPixels(c, 0, w, 0, 0, w, h)
        a.getPixels(m, 0, w, 0, 0, w, h)
        for (i in c.indices) c[i] = (((m[i] shr 16) and 0xFF) shl 24) or (c[i] and 0xFFFFFF)
        return Bitmap.createBitmap(c, w, h, Bitmap.Config.ARGB_8888)
    }
}
