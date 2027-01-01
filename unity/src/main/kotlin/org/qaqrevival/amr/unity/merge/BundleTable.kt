package org.qaqrevival.amr.unity.merge

import org.qaqrevival.amr.unity.assets.AssetBundleInfo
import org.qaqrevival.amr.unity.assets.ClassId
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.bundle.BundleInput
import org.qaqrevival.amr.unity.bundle.StreamRange
import org.qaqrevival.amr.unity.compress.CompressionType
import org.qaqrevival.amr.unity.serialized.SerializedFile
import java.io.File

/** What a bundle holds, without any of it being read: the kind of every object, and on demand the assets it lists. */
internal class BundleTable private constructor(val classes: Map<Long, Int>, containers: () -> AssetBundleInfo?) {
    val containers by lazy(LazyThreadSafetyMode.NONE, containers)

    companion object {
        /** Null for a file that is not made of exactly one serialized file. */
        fun of(bytes: ByteArray): BundleTable? {
            val node = BundleFile.read(bytes) { _, flags -> flags and 4 == 0 }.serializedNodes.singleOrNull() ?: return null
            return of(SerializedFile.view(node.data))
        }

        private fun of(file: SerializedFile) = BundleTable(file.objects.associate { it.pathId to it.classId }) { AssetBundleInfo.read(file) }

        /** Reads a few blocks of [file], however large it is. */
        fun open(file: File, scratch: BundleInput.Scratch = BundleInput.Scratch()): BundleTable? {
            val bundle = BundleFile.read(file) { _, _ -> true }
            val node = bundle.serializedNodes.singleOrNull() ?: return null
            // One solid block has to be unpacked from its start for every range.
            if (bundle.dataCompression == CompressionType.LZMA || node.expandedSize < HEADER) {
                return BundleFile.read(file) { _, flags -> flags and 4 == 0 }.serializedNodes.single().let { of(SerializedFile.view(it.data)) }
            }
            fun bytes(at: Int, size: Int) =
                BundleFile.readRanges(file, listOf(StreamRange(node.path, at.toLong(), size.toLong(), serialized = true)), scratch).single()
            val size = SerializedFile.headerSize(bytes(0, HEADER))
            var at = 0
            var length = 0
            val table = SerializedFile.readTable(bytes(0, size), node.expandedSize) { type, _, start, count ->
                if (type == ClassId.ASSET_BUNDLE && length == 0) {
                    at = start
                    length = count
                }
            }
            return BundleTable(table.objects.associate { it.pathId to it.classId }) {
                val holder = table.objects.firstOrNull { it.classId == ClassId.ASSET_BUNDLE }?.takeIf { length > 0 }
                holder?.data = bytes(at, length)
                holder?.let { AssetBundleInfo.read(table) }
            }
        }

        private const val HEADER = 48
    }
}
