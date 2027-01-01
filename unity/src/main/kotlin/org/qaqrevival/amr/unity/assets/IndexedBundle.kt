package org.qaqrevival.amr.unity.assets

import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.bundle.BundleInput
import org.qaqrevival.amr.unity.bundle.StreamRange
import org.qaqrevival.amr.unity.compress.CompressionType
import org.qaqrevival.amr.unity.io.UnityFormatException
import org.qaqrevival.amr.unity.serialized.ByteRegion
import org.qaqrevival.amr.unity.serialized.SerializedFile
import org.qaqrevival.amr.unity.serialized.TypeTreeValues
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** A private import file. Keep the object table, rig and texture descriptors
 * across comparisons or cuts. Read pixel blocks only for the page being used. */
internal class IndexedBundle private constructor(val bundle: BundleFile, @Volatile var file: File) {
    private val length = file.length()
    private val modified = file.lastModified()
    private val node = bundle.serializedNodes.single()
    private val deferred = HashMap<Long, StreamRange>()
    private val images = HashMap<Long, StreamRange>()
    private val scratch = BundleInput.Scratch()
    lateinit var assets: SerializedFile
        private set

    private fun checkFile() {
        if (file.length() != length || file.lastModified() != modified) throw IOException("Import file changed")
    }

    @Synchronized private fun read(ranges: List<StreamRange>): List<ByteArray> {
        checkFile()
        return BundleFile.readRanges(file, ranges, scratch)
    }

    fun bytes(range: StreamRange) = read(listOf(range)).single()

    fun full(): BundleFile {
        checkFile()
        return BundleFile.read(file)
    }

    fun inline(id: Long) = images[id]?.let(::bytes)

    /** Consume the top mip in Unity's bottom-up order. Blocks can end inside a pixel. */
    @Synchronized fun previewRgba(id: Long, name: String, w: Int, h: Int, limit: Int): TextureData? {
        val span = imageSpan(id) ?: return null
        val bytes = w.toLong() * h * 4
        if (w !in 1..8192 || h !in 1..8192 || bytes > span.size || limit !in 1 until maxOf(w, h)) return null
        val sample = RgbaPreview(w, h, limit)
        checkFile()
        BundleFile.visit(file, span.copy(size = bytes), scratch, sample::append)
        return TextureData(id, name, sample.width, sample.height, TextureFormat.RGBA32, sample.pixels)
    }

    @Synchronized fun updateDigest(span: StreamRange, digest: MessageDigest, check: () -> Unit = {}) {
        checkFile()
        BundleFile.visit(file, span, scratch) { data, at, count ->
            check()
            digest.update(data, at, count)
        }
    }

    fun originalObject(id: Long) = deferred[id]?.takeIf { id in images }

    private fun imageSpan(id: Long): StreamRange? {
        images[id]?.let { return it }
        val obj = assets.objectByPathId(id) ?: return null
        val parsed = ParsedObject(assets, obj)
        val tree = parsed.tree ?: return null
        val value = parsed.metadata
        val data = value["image data"]
        if (data is ByteRegion && data.size > 0 || data is ByteArray && data.isNotEmpty()) return null
        val ref = StreamRefs.find(tree.root, value).singleOrNull() ?: return null
        return if (ref.size > 0) StreamRange(ref.nodeName, ref.offset, ref.size) else null
    }

    /** Compare Unity's bottom-up RGBA mip directly with decoded, top-down ARGB.
     * Blocks can split a row or a pixel. Even invisible RGB must match. */
    @Synchronized fun sameRgba(id: Long, width: Int, height: Int, pixels: IntArray): Boolean? {
        val span = imageSpan(id) ?: return null
        val bytes = pixels.size * 4L
        if (width.toLong() * height != pixels.size.toLong() || span.size < bytes) return false
        checkFile()
        var pos = (height - 1) * width
        var end = pixels.size
        var shift = 16
        var equal = true
        BundleFile.visit(file, span.copy(size = bytes), scratch) { block, start, length ->
            if (!equal) return@visit
            for (i in start until start + length) {
                if ((pixels[pos] ushr shift).toByte() != block[i]) {
                    equal = false
                    break
                }
                if (shift == 24) {
                    pos++
                    if (pos == end) {
                        end -= width
                        pos = end - width
                    }
                }
                shift = (shift - 8) and 31
            }
        }
        return equal
    }

    /** Equal stored pixels can establish similarity without ever allocating
     * either decoded surface. No page digest is used to discard a version. */
    fun sameImage(id: Long, peer: IndexedBundle, other: Long, check: () -> Unit): Boolean {
        val left = imageSpan(id) ?: return false
        val right = peer.imageSpan(other) ?: return false
        if (left.size != right.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        updateDigest(left, digest, check)
        val first = digest.digest()
        peer.updateDigest(right, digest, check)
        return first.contentEquals(digest.digest())
    }

    /** Only the editable copy for this part gets the full objects. */
    fun fillSelected(target: SerializedFile) {
        val selected = target.objects.filter { it.pathId in deferred }
        val payloads = read(selected.map { deferred.getValue(it.pathId) })
        selected.forEachIndexed { i, obj -> obj.data = payloads[i] }
    }

    private fun index(review: Boolean, largeOnly: Boolean): Boolean {
        fun range(at: Int, size: Int) = StreamRange(node.path, at.toLong(), size.toLong(), serialized = true)
        val headerSize = SerializedFile.headerSize(bytes(range(0, 48)))
        val spans = ArrayList<StreamRange>()
        assets = SerializedFile.readTable(bytes(range(0, headerSize)), node.expandedSize) { type, id, start, size ->
            val span = range(start, size)
            if (type == ClassId.TEXTURE_2D && size > BundleFile.DEFAULT_BLOCK_SIZE) deferred[id] = span
            spans += span
        }
        if (largeOnly && (assets.targetPlatform != BundleSummary.PLATFORM_ANDROID ||
                assets.objects.none { it.classId == ClassId.TEXTURE_2D })) return false
        if (assets.objects.mapTo(hashSetOf()) { it.pathId }.size != assets.objects.size)
            throw UnityFormatException("Duplicate object IDs in import")
        // Gather the small objects and the two ends of large textures in one
        // pass. This also avoids decoding a shared LZ4 block once per object.
        val reads = ArrayList<StreamRange>()
        for ((i, obj) in assets.objects.withIndex()) {
            val span = spans[i]
            if (span.size == 0L) continue
            if (obj.pathId !in deferred) reads += span
            else if (review) {
                reads += span.copy(size = EDGE)
                reads += span.copy(offset = span.offset + span.size - EDGE, size = EDGE)
            } else if (assets.typeOf(obj)?.typeTree?.root?.let(TypeTreeValues::containsPointer) != false) {
                // Dependency traversal must see any pointers in unusual texture layouts.
                deferred.remove(obj.pathId)
                reads += span
            }
        }
        val chunks = read(reads).iterator()
        for ((i, obj) in assets.objects.withIndex()) {
            if (spans[i].size == 0L) continue
            val span = deferred[obj.pathId]
            if (span == null) obj.data = chunks.next()
            else if (review) {
                val head = chunks.next()
                val tail = chunks.next()
                val pixels = try {
                    assets.typeOf(obj)?.typeTree?.let { TypeTreeValues.imageRange(it, head, assets.bigEndian) }
                } catch (_: UnityFormatException) { null }
                val trailing = if (pixels == null) -1 else span.size.toInt() - pixels.last - 1
                if (pixels == null || trailing !in 0..tail.size) {
                    obj.data = bytes(span)
                    continue
                }
                // Zero just the length field. The suffix (including stream
                // references) stays aligned because imageRange requires whole words.
                val descriptor = ByteArray(pixels.first + trailing)
                head.copyInto(descriptor, endIndex = pixels.first - 4)
                tail.copyInto(descriptor, pixels.first, tail.size - trailing)
                obj.data = descriptor
                // A mixed inline/stream object has to be rewritten for the
                // normalized digest. Keep the complete value for that rare layout.
                val parsed = ParsedObject(assets, obj)
                if (StreamRefs.find(checkNotNull(parsed.tree).root, parsed.metadata).any {
                        it.offset != 0L || it.size != 0L || it.path.isNotEmpty()
                    }) {
                    obj.data = bytes(span)
                    continue
                }
                images[obj.pathId] = span.copy(offset = span.offset + pixels.first, size = (pixels.last + 1 - pixels.first).toLong())
            }
        }
        return true
    }

    companion object {
        private const val EDGE = 4096L

        fun open(file: File, review: Boolean, largeOnly: Boolean = false): IndexedBundle? {
            val bundle = BundleFile.read(file) { _, _ -> true }
            val node = bundle.serializedNodes.singleOrNull() ?: return null
            if (largeOnly && bundle.nodes.sumOf { it.expandedSize.toLong() } < (8L shl 20)) return null
            // A solid LZMA block would need to be expanded from the start on every page.
            if (bundle.dataCompression == CompressionType.LZMA || node.expandedSize < 48) return null
            return IndexedBundle(bundle, file).takeIf { it.index(review, largeOnly) }
        }
    }
}
