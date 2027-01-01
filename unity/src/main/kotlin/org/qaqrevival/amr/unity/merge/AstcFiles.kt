package org.qaqrevival.amr.unity.merge

import org.qaqrevival.amr.unity.assets.ClassId
import org.qaqrevival.amr.unity.assets.StreamRefs
import org.qaqrevival.amr.unity.assets.Textures
import org.qaqrevival.amr.unity.assets.resourceMap
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.bundle.BundleInput
import org.qaqrevival.amr.unity.bundle.StreamRange
import org.qaqrevival.amr.unity.compress.CompressionType
import org.qaqrevival.amr.unity.serialized.ByteRegion
import org.qaqrevival.amr.unity.serialized.ObjectInfo
import org.qaqrevival.amr.unity.serialized.SerializedFile
import org.qaqrevival.amr.unity.serialized.TypeTreeValues
import java.io.File

/** Tells mods apart that hold textures as whole `.astc` files. Reads the beginning of each; one instance serves one thread. */
class AstcFiles {
    private val scratch = BundleInput.Scratch()

    fun found(file: File): Boolean {
        val bundle = BundleFile.read(file) { _, _ -> true }
        val node = bundle.serializedNodes.singleOrNull() ?: return false
        if (bundle.dataCompression == CompressionType.LZMA || node.expandedSize < HEADER) return solid(file)
        fun bytes(at: Int, size: Int) = StreamRange(node.path, at.toLong(), size.toLong(), serialized = true)
        fun read(ranges: List<StreamRange>) = BundleFile.readRanges(file, ranges, scratch)
        val size = SerializedFile.headerSize(read(listOf(bytes(0, HEADER))).single())
        val spans = HashMap<Long, StreamRange>()
        val table = SerializedFile.readTable(read(listOf(bytes(0, size))).single(), node.expandedSize) { type, id, start, count ->
            if (type == ClassId.TEXTURE_2D && count > 0) spans[id] = bytes(start, count)
        }
        val textures = table.objects.filter { it.pathId in spans }
        val heads = read(textures.map { spans.getValue(it.pathId).let { span -> span.copy(size = minOf(span.size, EDGE)) } })
        val streams = ArrayList<StreamRange>()
        for ((obj, head) in textures.zip(heads)) {
            val tree = table.typeOf(obj)?.typeTree ?: continue
            if (spans.getValue(obj.pathId).size > EDGE) {
                val pixels = TypeTreeValues.imageRange(tree, head, table.bigEndian) ?: continue
                if (Textures.isAstcFile(head, pixels.first)) return true
            } else {
                obj.data = head
                if (small(table, obj, streams)) return true
            }
        }
        return streams.isNotEmpty() && read(streams).any(Textures::isAstcFile)
    }

    /** Whether the pixels inside a small texture begin so. What it streams is added to [streams]. */
    private fun small(file: SerializedFile, obj: ObjectInfo, streams: MutableList<StreamRange>): Boolean {
        val tree = file.typeOf(obj)?.typeTree ?: return false
        val value = TypeTreeValues.read(tree, obj, file.bigEndian, borrowImageData = true)
        val inline = value["image data"] as? ByteRegion
        if (inline != null && inline.size > 0) return inline.size >= 4 && Textures.isAstcFile(inline.bytes, inline.offset)
        StreamRefs.find(tree.root, value).singleOrNull()?.takeIf { it.size >= 16 }?.let { streams += StreamRange(it.nodeName, it.offset, 16) }
        return false
    }

    /** One solid block has to be unpacked as a whole anyway. */
    private fun solid(file: File): Boolean {
        val bundle = BundleFile.read(file)
        val table = SerializedFile.view(bundle.serializedNodes.single().data)
        val resources = bundle.resourceMap()
        val streams = ArrayList<StreamRange>()
        return table.objects.any { it.classId == ClassId.TEXTURE_2D && small(table, it, streams) } ||
            streams.any { range -> resources[range.path]?.let { it.size >= range.offset + 16 && Textures.isAstcFile(it, range.offset.toInt()) } == true }
    }

    private companion object {
        const val HEADER = 48
        const val EDGE = 4096L
    }
}
