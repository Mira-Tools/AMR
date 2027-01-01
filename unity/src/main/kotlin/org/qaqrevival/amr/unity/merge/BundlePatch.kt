package org.qaqrevival.amr.unity.merge

import org.qaqrevival.amr.unity.assets.ClassId
import org.qaqrevival.amr.unity.assets.StreamRefs
import org.qaqrevival.amr.unity.assets.resourceMap
import org.qaqrevival.amr.unity.audio.SoundFile
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.bundle.BundleNode
import org.qaqrevival.amr.unity.compress.CompressionType
import org.qaqrevival.amr.unity.io.FormatReason
import org.qaqrevival.amr.unity.io.UnityFormatException
import org.qaqrevival.amr.unity.serialized.ByteRegion
import org.qaqrevival.amr.unity.serialized.ObjectInfo
import org.qaqrevival.amr.unity.serialized.SerializedFile
import org.qaqrevival.amr.unity.serialized.TypeTree
import org.qaqrevival.amr.unity.serialized.TypeTreeValues
import org.qaqrevival.amr.unity.serialized.int
import org.qaqrevival.amr.unity.serialized.list
import org.qaqrevival.amr.unity.serialized.long
import org.qaqrevival.amr.unity.serialized.map
import org.qaqrevival.amr.unity.serialized.string
import java.security.MessageDigest

/**
 * Changes objects of the game's own bundle and writes it again with everything else as it was.
 * The result is what an imported bundle would have been, and is measured, cut and merged like one.
 */
internal class BundlePatch(private val base: BundleFile) {
    private val node = base.serializedNodes.singleOrNull() ?: throw UnityFormatException("Expected one serialized file")
    val file: SerializedFile = SerializedFile.view(node.data).editableCopy()
    private val resources = base.resourceMap()
    private val payloads = HashMap<Long, ByteRegion>()
    val changed = LinkedHashSet<Long>()

    private fun tree(info: ObjectInfo): TypeTree = file.typeOf(info)?.typeTree ?: throw UnityFormatException("Missing type tree ${info.pathId}")
    fun objects(classId: Int): List<ObjectInfo> = file.objects.filter { it.classId == classId }
    fun read(info: ObjectInfo): MutableMap<String, Any?> = TypeTreeValues.read(tree(info), info, file.bigEndian, borrowImageData = true)

    /** @param stream replaces what the object keeps in a resource file. */
    fun write(info: ObjectInfo, value: Map<String, Any?>, stream: ByteArray? = null) {
        info.data = TypeTreeValues.write(tree(info), value, file.bigEndian, info.dataSize)
        changed += info.pathId
        if (stream != null) payloads[info.pathId] = ByteRegion(stream)
    }

    /** A new object of the type of [like], under an id that is the same whenever [name] is added again. */
    fun add(like: ObjectInfo, name: String, value: Map<String, Any?>): ObjectInfo {
        val digest = MessageDigest.getInstance("SHA-256").digest("${node.path}|$name".toByteArray())
        var id = digest.take(8).fold(0L) { sum, byte -> sum shl 8 or (byte.toLong() and 0xFF) }
        while (id == 0L || file.objectByPathId(id) != null) id++
        val info = ObjectInfo(id, like.typeIndex, like.classId, TypeTreeValues.write(tree(like), value, file.bigEndian))
        val at = file.objects.indexOfFirst { it.pathId > id }
        file.objects.add(if (at < 0) file.objects.size else at, info)
        changed += id
        return info
    }

    /** Takes [bytes] for the object as they are, once they prove to have its layout. */
    fun replace(info: ObjectInfo, bytes: ByteArray) {
        val before = StreamRefs.find(tree(info).root, read(info)).associateBy { it.nodeName }
        val value = try { TypeTreeValues.read(tree(info), bytes, file.bigEndian) } catch (e: UnityFormatException) {
            throw UnityFormatException("Object ${info.pathId} has another layout", e, FormatReason.INCOMPATIBLE)
        }
        for (ref in StreamRefs.find(tree(info).root, value)) if (ref.size > 0) {
            val known = before[ref.nodeName]
            if (known == null || known.offset != ref.offset || known.size != ref.size)
                throw UnityFormatException("Data of object ${info.pathId} is not in the package", reason = FormatReason.INCOMPATIBLE)
        }
        info.data = bytes
        changed += info.pathId
    }

    /** Has every container that loads [with] load [ids] as well. */
    fun preload(with: Long, ids: Collection<Long>) {
        val holder = objects(ClassId.ASSET_BUNDLE).singleOrNull() ?: throw UnityFormatException("Missing containers")
        val value = read(holder)
        val table = value.list("m_PreloadTable") ?: return
        fun pointer(id: Long): Any = linkedMapOf<String, Any?>("m_FileID" to 0L, "m_PathID" to id)
        for (item in value.list("m_Container").orEmpty()) {
            @Suppress("UNCHECKED_CAST")
            val asset = (item as Map<String, Any?>).map("second") ?: continue
            val from = asset.int("preloadIndex")
            val slice = table.subList(from, minOf(table.size, from + asset.int("preloadSize"))).toList()
            @Suppress("UNCHECKED_CAST")
            if (slice.none { (it as Map<String, Any?>).long("m_PathID") == with && it.int("m_FileID") == 0 }) continue
            asset["preloadIndex"] = table.size.toLong()
            asset["preloadSize"] = (slice.size + ids.size).toLong()
            table.addAll(slice)
            table.addAll(ids.map(::pointer))
        }
        holder.data = TypeTreeValues.write(tree(holder), value, file.bigEndian, holder.dataSize)
    }

    fun build(): ByteArray {
        val nodes = base.nodes.toMutableList()
        val segments = HashMap<BundleNode, List<ByteRegion>>()
        if (payloads.isNotEmpty()) for ((source, regions) in streams()) {
            val old = nodes.firstOrNull { it.path == source } ?: BundleNode(source, 0, ByteArray(0)).also(nodes::add)
            segments[old] = regions
        }
        val serialized = file.segments()
        segments[node] = serialized
        val output = BundleFile(base.formatVersion, base.playerVersion, base.engineVersion, base.flags, nodes, base.dataCompression)
            .pack(CompressionType.LZ4, segments)
        BundleFile.verifyNodes(output, mapOf(node.path to serialized))
        return output.toByteArray()
    }

    /** Lays the resource files out anew, so that what was replaced leaves nothing behind. */
    private fun streams(): Map<String, List<ByteRegion>> {
        class Layout { val parts = ArrayList<ByteRegion>(); var size = 0L }
        val layouts = LinkedHashMap<String, Layout>()
        val padding = ByteArray(ALIGNMENT)
        for (info in file.objects) {
            if (!StreamRefs.mayHaveStreams(info.classId)) continue
            val value = read(info)
            val refs = StreamRefs.find(tree(info).root, value)
            val payload = payloads[info.pathId]
            var moved = false
            for (ref in refs) {
                val data = payload?.takeIf { refs.size == 1 } ?: if (ref.size <= 0) continue else {
                    val source = resources[ref.nodeName] ?: throw UnityFormatException("Missing resource ${ref.nodeName}")
                    if (ref.offset < 0 || ref.offset > source.size - ref.size) throw UnityFormatException("Stream outside ${ref.nodeName}")
                    ByteRegion(source, ref.offset.toInt(), ref.size.toInt())
                }
                val name = ref.nodeName.ifEmpty { node.path + ".resource" }
                val layout = layouts.getOrPut(name) { Layout() }
                val offset = (layout.size + ALIGNMENT - 1) / ALIGNMENT * ALIGNMENT
                if (offset > layout.size) layout.parts += ByteRegion(padding, 0, (offset - layout.size).toInt())
                layout.parts += data
                layout.size = offset + data.size
                if (layout.size > Int.MAX_VALUE - 64) throw UnityFormatException("Resource file $name too large", reason = FormatReason.MEMORY)
                ref.path = "archive:/${node.path}/$name"
                ref.offset = offset
                ref.size = data.size.toLong()
                moved = true
            }
            if (moved) info.data = TypeTreeValues.write(tree(info), value, file.bigEndian, info.dataSize)
        }
        return layouts.mapValues { it.value.parts }
    }

    private companion object { const val ALIGNMENT = 16 }
}

/** Puts recordings in the place of the game's by the names of its clips. */
object SoundPatch {
    /** From this length on a clip is read while it plays instead of being held in memory whole. */
    private const val STREAMED_SECONDS = 20f
    private const val STREAMING = 2L

    /** The clips of a bundle by name in lower case, each with its encoded data. */
    fun clips(bundle: BundleFile): Map<String, ByteArray> {
        val file = SerializedFile.view(bundle.serializedNodes.singleOrNull()?.data ?: return emptyMap())
        val resources = bundle.resourceMap()
        return buildMap {
            for (info in file.objects) if (info.classId == ClassId.AUDIO_CLIP) {
                val tree = file.typeOf(info)?.typeTree ?: continue
                val value = TypeTreeValues.read(tree, info, file.bigEndian)
                val ref = StreamRefs.find(tree.root, value).singleOrNull() ?: continue
                val data = resources[ref.nodeName] ?: continue
                if (ref.size <= 0 || ref.offset < 0 || ref.offset > data.size - ref.size) continue
                put(value.string("m_Name").lowercase(), data.copyOfRange(ref.offset.toInt(), (ref.offset + ref.size).toInt()))
            }
        }
    }

    /** Null when [base] has none of the clips; names it does not have are left out of the result's second part. */
    fun apply(base: BundleFile, sounds: Map<String, SoundFile>): Pair<ByteArray, Set<String>>? {
        val patch = BundlePatch(base)
        val taken = LinkedHashSet<String>()
        for (info in patch.objects(ClassId.AUDIO_CLIP)) {
            val value = patch.read(info)
            val name = value.string("m_Name").lowercase()
            val sound = sounds[name] ?: continue
            if (value.map("m_Resource") == null) throw UnityFormatException("Unsupported AudioClip layout")
            value["m_Channels"] = sound.channels.toLong()
            value["m_Frequency"] = sound.frequency.toLong()
            value["m_BitsPerSample"] = sound.bits.toLong()
            value["m_Length"] = sound.seconds
            value["m_SubsoundIndex"] = 0L
            value["m_CompressionFormat"] = sound.compression.toLong()
            if (sound.seconds >= STREAMED_SECONDS) value["m_LoadType"] = STREAMING
            patch.write(info, value, sound.data)
            taken += name
        }
        return if (taken.isEmpty()) null else patch.build() to taken
    }
}
