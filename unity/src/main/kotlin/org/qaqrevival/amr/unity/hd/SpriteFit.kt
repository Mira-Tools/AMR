package org.qaqrevival.amr.unity.hd

import org.qaqrevival.amr.unity.serialized.int
import org.qaqrevival.amr.unity.serialized.list
import org.qaqrevival.amr.unity.serialized.long
import org.qaqrevival.amr.unity.serialized.map
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A Sprite tells the game which pixels of a page to draw. Pictures in the interface take
 * `textureRect * downscaleMultiplier / page size`, the mesh takes
 * `(position * uvTransform) * downscaleMultiplier / page size`. The multiplier alone therefore makes
 * a Sprite fit a page of another size, and its rectangle, units, pivot and border stay as they are:
 * layout and the place of faces on story portraits are measured with those.
 */
internal object SpriteFit {
    private const val VERTEX_POSITION = 0
    private const val VERTEX_UV = 4
    private const val FLOAT = 0L

    /** Packed, turned or sliced: these read pixels in ways the multiplier does not cover. */
    fun rigid(sprite: Map<String, Any?>): Boolean {
        val render = sprite.map("m_RD") ?: return true
        val settings = (render["settingsRaw"] as? Number ?: return true).toInt()
        // Bit 0 packed, bits 2 to 5 the turn inside an atlas.
        if (settings and 1 != 0 || settings ushr 2 and 15 != 0 || "downscaleMultiplier" !in render) return true
        return sprite.map("m_Border").orEmpty().values.any { (it as? Float ?: 0f) != 0f }
    }

    fun page(sprite: Map<String, Any?>): Long? =
        sprite.map("m_RD")?.map("texture")?.takeIf { it.int("m_FileID") == 0 }?.long("m_PathID")?.takeIf { it != 0L }

    /** The page became [width] wide where the Sprite reckons with [expected]. */
    fun follow(sprite: Map<String, Any?>, width: Int, expected: Int) {
        val render = checkNotNull(sprite.map("m_RD"))
        render["downscaleMultiplier"] = (render["downscaleMultiplier"] as? Float ?: 1f) * width / expected
    }

    /**
     * Shows the whole picture. The game cuts a Sprite down to what its own picture covers, which
     * would cut a different picture at the outline of the old one. False when the mesh is laid out in
     * a way not known here; the Sprite is unchanged then.
     */
    fun whole(sprite: Map<String, Any?>): Boolean {
        val render = sprite.map("m_RD") ?: return false
        val rect = sprite.map("m_Rect") ?: return false
        val pivot = sprite.map("m_Pivot") ?: return false
        val uv = render.map("uvTransform") ?: return false
        val shown = render.map("textureRect") ?: return false
        val offset = render.map("textureRectOffset") ?: return false
        val vertices = render.map("m_VertexData") ?: return false
        @Suppress("UNCHECKED_CAST")
        val mesh = render.list("m_SubMeshes")?.firstOrNull() as? MutableMap<String, Any?> ?: return false
        val bounds = mesh.map("localAABB") ?: return false
        fun f(value: Map<String, Any?>, key: String) = value[key] as? Float ?: Float.NaN
        val w = f(rect, "width")
        val h = f(rect, "height")
        val units = sprite["m_PixelsToUnits"] as? Float ?: return false
        if (!(w > 0 && h > 0 && units > 0) || vertices["m_DataSize"] !is ByteArray || render["m_IndexBuffer"] !is ByteArray) return false

        val left = -f(pivot, "x") * w / units
        val bottom = -f(pivot, "y") * h / units
        val right = left + w / units
        val top = bottom + h / units
        val corners = listOf(left to top, right to top, left to bottom, right to bottom)
        val data = quad(vertices, corners) { x, y ->
            // Only read where a Sprite says its UVs are ready to use. The game works them out otherwise.
            (x * f(uv, "x") + f(uv, "y") - f(rect, "x")) / w to (y * f(uv, "z") + f(uv, "w") - f(rect, "y")) / h
        } ?: return false

        for (key in listOf("x", "y", "width", "height")) shown[key] = rect[key]
        offset["x"] = 0f
        offset["y"] = 0f
        vertices["m_VertexCount"] = 4L
        vertices["m_DataSize"] = data
        val indices = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        for (i in shortArrayOf(0, 1, 2, 2, 1, 3)) indices.putShort(i)
        render["m_IndexBuffer"] = indices.array()
        mesh["firstByte"] = 0L
        mesh["indexCount"] = 6L
        mesh["baseVertex"] = 0L
        mesh["firstVertex"] = 0L
        mesh["vertexCount"] = 4L
        bounds["m_Center"] = linkedMapOf<String, Any?>("x" to (left + right) / 2, "y" to (top + bottom) / 2, "z" to 0f)
        bounds["m_Extent"] = linkedMapOf<String, Any?>("x" to (right - left) / 2, "y" to (top - bottom) / 2, "z" to 0f)
        val meshes = checkNotNull(render.list("m_SubMeshes"))
        while (meshes.size > 1) meshes.removeAt(meshes.lastIndex)
        return true
    }

    private fun quad(
        vertices: Map<String, Any?>, corners: List<Pair<Float, Float>>, uv: (Float, Float) -> Pair<Float, Float>,
    ): ByteArray? {
        class Channel(val index: Int, val stream: Int, val offset: Int, val size: Int)
        val channels = vertices.list("m_Channels").orEmpty().mapIndexedNotNull { i, item ->
            @Suppress("UNCHECKED_CAST")
            val channel = item as Map<String, Any?>
            val size = channel.int("dimension") and 15
            if (size == 0) return@mapIndexedNotNull null
            if (channel.long("format") != FLOAT || i != VERTEX_POSITION && i != VERTEX_UV) return null
            Channel(i, channel.int("stream"), channel.int("offset"), size * 4)
        }
        if (channels.none { it.index == VERTEX_POSITION && it.size == 12 } || channels.any { it.index == VERTEX_UV && it.size != 8 }) return null
        val out = java.io.ByteArrayOutputStream()
        for (stream in channels.map { it.stream }.distinct().sorted()) {
            while (out.size() % 16 != 0) out.write(0)
            val parts = channels.filter { it.stream == stream }
            val stride = parts.maxOf { it.offset + it.size }
            val block = ByteBuffer.allocate(stride * corners.size).order(ByteOrder.LITTLE_ENDIAN)
            for ((row, corner) in corners.withIndex()) for (part in parts) {
                block.position(row * stride + part.offset)
                val (a, b) = if (part.index == VERTEX_POSITION) corner else uv(corner.first, corner.second)
                block.putFloat(a).putFloat(b)
                if (part.index == VERTEX_POSITION) block.putFloat(0f)
            }
            out.write(block.array())
        }
        return out.toByteArray()
    }
}
