package org.qaqrevival.amr.unity.bundle

import org.qaqrevival.amr.unity.NativeKernels
import org.qaqrevival.amr.unity.compress.Codecs
import org.qaqrevival.amr.unity.compress.CompressionType
import org.qaqrevival.amr.unity.compress.Lz4
import org.qaqrevival.amr.unity.compress.Lzma
import org.qaqrevival.amr.unity.io.ByteReader
import org.qaqrevival.amr.unity.io.ByteWriter
import org.qaqrevival.amr.unity.io.FormatReason
import org.qaqrevival.amr.unity.io.UnityFormatException
import org.qaqrevival.amr.unity.serialized.ByteRegion
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

internal data class StreamRange(val path: String, val offset: Long, val size: Long, val serialized: Boolean = false)

/** The exact bytes to install, in file order. Stored blocks may borrow their input
 * until the write completes. Only callers needing a contiguous file pay for one. */
class BundleOutput internal constructor(
    internal val header: ByteArray, internal val blocks: LinkedHashMap<Int, ByteRegion>, val size: Int,
) {
    constructor(bytes: ByteArray) : this(bytes, linkedMapOf(), bytes.size)

    fun writeTo(out: OutputStream) {
        out.write(header)
        for (block in blocks.values) out.write(block.bytes, block.offset, block.size)
    }

    fun digest(md: MessageDigest): ByteArray {
        md.update(header)
        for (block in blocks.values) md.update(block.bytes, block.offset, block.size)
        return md.digest()
    }

    fun toByteArray(): ByteArray {
        if (blocks.isEmpty()) return header
        val out = header.copyOf(size)
        for ((at, block) in blocks) System.arraycopy(block.bytes, block.offset, out, at, block.size)
        return out
    }
}

/** One file stored inside a UnityFS archive (a SerializedFile, `.resS` or `.resource`). */
class BundleNode(
    var path: String,
    var flags: Int,
    var data: ByteArray,
) {
    /** Directory size, also available when a file-backed read skips the node. */
    internal var expandedSize = data.size

    /** Flag 4 marks SerializedFiles. */
    val isSerializedFile: Boolean get() = flags and 4 != 0

    override fun toString(): String = "BundleNode($path, flags=$flags, ${data.size} bytes)"
}

/** UnityFS archive. Only requested nodes are retained after a read. */
class BundleFile(
    val formatVersion: Int,
    val playerVersion: String,
    val engineVersion: String,
    /** Header flags of the source archive. */
    val flags: Int,
    val nodes: MutableList<BundleNode>,
    /** Compression the source used for its data blocks (first block). */
    val dataCompression: Int,
) {
    fun node(path: String): BundleNode? = nodes.firstOrNull { it.path == path }

    val serializedNodes: List<BundleNode> get() = nodes.filter { it.isSerializedFile }

    /** True when the engine version uses the 2020.3.34+/2021.3.2+/2022.1.1+ flag layout. */
    val usesNewFlags: Boolean get() = isNewFlagLayout(engineVersion)

    fun write(compression: Int = CompressionType.LZ4, blockSize: Int = DEFAULT_BLOCK_SIZE): ByteArray =
        pack(compression, emptyMap(), blockSize).toByteArray()

    internal fun pack(
        compression: Int, segments: Map<BundleNode, List<ByteRegion>>, blockSize: Int = DEFAULT_BLOCK_SIZE,
    ): BundleOutput {
        require(compression == CompressionType.NONE || compression == CompressionType.LZ4 || compression == CompressionType.LZ4HC) {
            "Only uncompressed or LZ4 output is supported"
        }
        require(blockSize > 0)
        val directory = ArrayList<Triple<Long, Long, BundleNode>>()
        var total = 0L
        for (node in nodes) {
            val size = segments[node]?.sumOf { it.size.toLong() } ?: node.data.size.toLong()
            directory += Triple(total, size, node)
            total += size
        }
        if (total > Int.MAX_VALUE - 64) throw UnityFormatException("Bundle too large")

        // Blocks are cut straight from the nodes, one block's worth at a time: joining the nodes
        // first would hold a large bundle (a voice mod runs to a hundred megabytes) twice.
        class Block(val uncompressed: Int, val payload: ByteArray, val flags: Int, val offset: Int = 0, packed: Int = payload.size) {
            val size = if (flags == 0) uncompressed else packed
        }
        val blocks = ArrayList<Block>()
        val capacity = minOf(blockSize, total.toInt())
        val encoder = if (compression == CompressionType.NONE) null else Lz4.Encoder(capacity)
        val buffer by lazy(LazyThreadSafetyMode.NONE) { ByteArray(capacity) }
        var filled = 0
        fun emit(data: ByteArray, start: Int, size: Int, staged: Boolean = false) {
            val packed = encoder?.compressIfSmaller(data, start, size)
            blocks += when {
                packed != null -> Block(size, packed, compression)
                staged -> Block(size, data.copyOf(size), 0)
                else -> Block(size, data, 0, start)
            }
        }
        fun append(data: ByteArray, offset: Int, length: Int, last: Boolean) {
            var at = offset
            val end = offset + length
            while (at < end) {
                val count = minOf(blockSize - filled, end - at)
                if (filled == 0 && (count == blockSize || last)) {
                    emit(data, at, count)
                } else {
                    System.arraycopy(data, at, buffer, filled, count)
                    filled += count
                    if (filled == blockSize) {
                        emit(buffer, 0, filled, staged = true)
                        filled = 0
                    }
                }
                at += count
            }
        }
        if (encoder != null && blockSize == DEFAULT_BLOCK_SIZE && NativeKernels.available) {
            val pieces = nodes.flatMap { segments[it] ?: listOf(ByteRegion(it.data)) }.filter { it.size > 0 }
            parallelBlocks(pieces, blockSize) { size, payload, packed ->
                blocks += if (packed) Block(size, payload.bytes, compression, payload.offset, payload.size) else Block(size, payload.bytes, 0, payload.offset)
            }
        } else for ((index, node) in nodes.withIndex()) {
            val last = index == nodes.lastIndex
            val slices = segments[node]
            if (slices == null) append(node.data, 0, node.data.size, last)
            else for ((i, slice) in slices.withIndex()) {
                append(slice.bytes, slice.offset, slice.size, last && i == slices.lastIndex)
            }
        }
        if (filled != 0) emit(buffer, 0, filled, staged = true)
        if (blocks.isEmpty()) blocks += Block(0, ByteArray(0), 0)

        val info = ByteWriter(256 + nodes.size * 64, bigEndian = true)
        info.zeros(16)
        info.i32(blocks.size)
        for (block in blocks) {
            info.u32(block.uncompressed.toLong())
            info.u32(block.size.toLong())
            info.u16(block.flags)
        }
        info.i32(directory.size)
        for ((nodeOffset, nodeSize, node) in directory) {
            info.i64(nodeOffset)
            info.i64(nodeSize)
            info.i32(node.flags)
            info.cstring(node.path)
        }
        val infoRaw = info.toByteArray()
        val infoCompression = if (compression == CompressionType.NONE) CompressionType.NONE else CompressionType.LZ4
        val infoPacked = when {
            encoder == null -> infoRaw
            infoRaw.size <= capacity -> encoder.compress(infoRaw, 0, infoRaw.size)
            else -> Lz4.compress(infoRaw)
        }

        val newFlags = isNewFlagLayout(engineVersion)
        val padAtStart = newFlags && (flags and FLAG_PADDING_AT_START) != 0
        var headerFlags = infoCompression or FLAG_COMBINED
        if (padAtStart) headerFlags = headerFlags or FLAG_PADDING_AT_START

        val head = ByteWriter(128 + infoPacked.size, bigEndian = true)
        head.cstring(SIGNATURE)
        head.i32(formatVersion)
        head.cstring(playerVersion)
        head.cstring(engineVersion)
        val sizeAt = head.size
        head.i64(0)
        head.u32(infoPacked.size.toLong())
        head.u32(infoRaw.size.toLong())
        head.i32(headerFlags)
        if (formatVersion >= 7) head.align(16)
        head.bytes(infoPacked)
        if (padAtStart) head.align(16)
        val size = head.size.toLong() + blocks.sumOf { it.size.toLong() }
        if (size > Int.MAX_VALUE - 64) throw UnityFormatException("Bundle too large")
        head.patchI64(sizeAt, size)
        val payloads = LinkedHashMap<Int, ByteRegion>(blocks.size)
        var at = head.size
        for (block in blocks) {
            payloads[at] = ByteRegion(block.payload, block.offset, block.size)
            at += block.size
        }
        return BundleOutput(head.toByteArray(), payloads, at)
    }

    /** Cuts the joined [pieces] into blocks, a few megabytes at a time on several threads. A block that does
     * not get smaller borrows its source, or a copy when it crosses pieces. */
    private fun parallelBlocks(pieces: List<ByteRegion>, blockSize: Int, emit: (Int, ByteRegion, Boolean) -> Unit) {
        val window = blockSize * 64
        var piece = 0
        var inside = 0
        while (piece < pieces.size) {
            val part = ArrayList<ByteRegion>()
            var filled = 0
            while (piece < pieces.size && filled < window) {
                val source = pieces[piece]
                val count = minOf(window - filled, source.size - inside)
                part += ByteRegion(source.bytes, source.offset + inside, count)
                filled += count
                inside += count
                if (inside == source.size) {
                    piece++
                    inside = 0
                }
            }
            val sizes = IntArray((filled + blockSize - 1) / blockSize)
            val spans = IntArray(part.size * 2) { if (it % 2 == 0) part[it / 2].offset else part[it / 2].size }
            val packed = NativeKernels.compressBlocks(Array(part.size) { part[it].bytes }, spans, blockSize, sizes)
                ?: throw UnityFormatException("Cannot compress bundle")
            var at = 0
            var from = 0
            var start = 0
            for ((i, size) in sizes.withIndex()) {
                val length = minOf(blockSize, filled - i * blockSize)
                // Follow the pieces to where this block begins.
                while (start + part[from].size <= i * blockSize) start += part[from++].size
                if (size > 0) {
                    emit(length, ByteRegion(packed, at, size), true)
                    at += size
                    continue
                }
                val offset = i * blockSize - start
                val source = part[from]
                if (source.size - offset >= length) {
                    emit(length, ByteRegion(source.bytes, source.offset + offset, length), false)
                    continue
                }
                val joined = ByteArray(length)
                var done = 0
                var k = from
                var skip = offset
                while (done < length) {
                    val count = minOf(length - done, part[k].size - skip)
                    System.arraycopy(part[k].bytes, part[k].offset + skip, joined, done, count)
                    done += count
                    k++
                    skip = 0
                }
                emit(length, ByteRegion(joined), false)
            }
        }
    }

    companion object {
        const val SIGNATURE = "UnityFS"
        const val DEFAULT_BLOCK_SIZE = 0x20000
        const val FLAG_COMBINED = 0x40
        const val FLAG_INFO_AT_END = 0x80
        const val FLAG_PADDING_AT_START = 0x200

        fun isUnityFs(head: ByteArray): Boolean =
            head.size >= 8 && String(head, 0, 7, Charsets.US_ASCII) == SIGNATURE && head[7] == 0.toByte()

        /** Unity changed the meaning of 0x200 in 2020.3.34, 2021.3.2 and 2022.1.1. */
        fun isNewFlagLayout(engineVersion: String): Boolean {
            val match = Regex("""^(\d+)\.(\d+)\.(\d+)""").find(engineVersion) ?: return false
            val (major, minor, patch) = match.destructured.toList().map { it.toInt() }
            return when {
                major < 2020 -> false
                major == 2020 -> minor > 3 || (minor == 3 && patch >= 34)
                major == 2021 -> minor > 3 || (minor == 3 && patch >= 2)
                major == 2022 -> minor > 1 || (minor == 1 && patch >= 1)
                else -> true
            }
        }

        /**
         * Where the archive ends inside [bytes]: at the size its header declares. Files met in the
         * wild carry more after that (a mod saved over a longer file), and an archive that keeps
         * its directory "at the end" keeps it at the declared end, where Unity looks for it.
         */
        private fun endOf(size: Int, declared: Long): Int = if (declared in 1..size.toLong()) declared.toInt() else size

        /** Reads only the directory (node names), without decompressing data blocks. */
        fun readNodeNames(bytes: ByteArray): List<String> {
            val reader = ByteReader(bytes, bigEndian = true)
            if (reader.cstring(16) != SIGNATURE) throw UnityFormatException("Not a UnityFS bundle")
            val format = reader.i32()
            reader.cstring(64)
            reader.cstring(64)
            val declared = reader.i64()
            val infoCompressedSize = reader.i32()
            val infoSize = reader.i32()
            val flags = reader.i32()
            if (format >= 7) reader.align(16)
            val infoOffset = if (flags and FLAG_INFO_AT_END != 0) endOf(bytes.size, declared) - infoCompressedSize else reader.position
            val info = Codecs.decompress(flags and 0x3F, bytes, infoOffset, infoCompressedSize, infoSize)
            val infoReader = ByteReader(info, bigEndian = true)
            infoReader.skip(16)
            val blockCount = infoReader.i32()
            infoReader.skip(blockCount * 10)
            val nodeCount = infoReader.i32()
            return List(nodeCount) {
                infoReader.skip(20)
                infoReader.cstring()
            }
        }

        /**
         * @param skip nodes to leave empty, by path and flags: a check that only needs the
         *   serialized files of a large bundle does not have to unpack its resources.
         */
        fun read(bytes: ByteArray, skip: ((path: String, flags: Int) -> Boolean)? = null): BundleFile =
            read(BundleInput(bytes), skip)

        /** Seek past skipped resources. The packed archive never has to fit beside the nodes. */
        fun read(file: File, skip: ((path: String, flags: Int) -> Boolean)? = null): BundleFile =
            RandomAccessFile(file, "r").use { read(BundleInput(it), skip) }

        /** Read just the byte ranges referenced by a preview. Each slice is
         * treated as a node by the same cross-block scatter as a full read. */
        internal fun readRanges(bytes: ByteArray, ranges: List<StreamRange>, retained: Long): Map<StreamRange, ByteArray> {
            if (ranges.isEmpty()) return emptyMap()
            val bundle = read(BundleInput(bytes), null, ranges = ranges, retained = retained)
            return ranges.indices.associate { ranges[it] to bundle.nodes[it].data }
        }

        internal fun readRanges(file: File, ranges: List<StreamRange>, scratch: BundleInput.Scratch): List<ByteArray> {
            if (ranges.isEmpty()) return emptyList()
            return RandomAccessFile(file, "r").use {
                read(BundleInput(it, scratch), null, ranges = ranges).nodes.map { node -> node.data }
            }
        }

        /** Re-read the emitted archive, checking serialized nodes against their
         * source ranges without retaining another uncompressed copy. */
        internal fun verifyNodes(output: BundleOutput, expected: Map<String, List<ByteRegion>>): Int {
            val checks = expected.mapValues { Check(it.value) }
            val result = read(BundleInput(output), { path, flags -> flags and 4 == 0 || path !in checks }, checks)
            for ((name, check) in checks) if (check.seen != check.size || check.seen == 0) {
                throw UnityFormatException("Missing or incomplete serialized file $name")
            }
            return result.nodes.size
        }

        private fun interface Sink {
            fun accept(block: ByteArray, start: Int, position: Int, length: Int)
        }

        /** Consume one stream in order without making a full copy of it. */
        internal fun visit(file: File, range: StreamRange, scratch: BundleInput.Scratch, consume: (ByteArray, Int, Int) -> Unit) {
            var seen = 0
            val sink = Sink { data, at, offset, size ->
                if (offset != seen) throw UnityFormatException("Non-contiguous stream")
                consume(data, at, size)
                seen += size
            }
            RandomAccessFile(file, "r").use {
                read(BundleInput(it, scratch), null, mapOf(range.path to sink), listOf(range))
            }
            if (seen.toLong() != range.size) throw UnityFormatException("Incomplete stream")
        }

        private class Check(private val parts: List<ByteRegion>) : Sink {
            val size = parts.sumOf { it.size }
            var seen = 0
            private var part = 0
            private var offset = 0
            private val compare = ByteArray(DEFAULT_BLOCK_SIZE)
            private var stored: ByteArray? = null

            override fun accept(block: ByteArray, start: Int, position: Int, length: Int) {
                if (seen != position || length > size - seen) throw UnityFormatException("Bad serialized node range")
                var at = start
                while (at < start + length) {
                    val range = parts[part]
                    val n = minOf(start + length - at, range.size - offset)
                    val expected = range.offset + offset
                    // ART has an intrinsic for whole-array equality. Avoid a
                    // virtual ByteBuffer.get for every byte of a large texture.
                    if (n == compare.size) {
                        System.arraycopy(range.bytes, expected, compare, 0, n)
                        val actual = if (block.size == n) block else {
                            val copy = stored ?: ByteArray(n).also { stored = it }
                            System.arraycopy(block, at, copy, 0, n)
                            copy
                        }
                        if (!compare.contentEquals(actual)) throw UnityFormatException("Serialized bytes changed at offset $seen")
                    } else for (i in 0 until n) {
                        if (block[at + i] != range.bytes[expected + i])
                            throw UnityFormatException("Serialized bytes changed at offset ${seen + i}")
                    }
                    seen += n
                    at += n
                    offset += n
                    if (offset == range.size) {
                        part++
                        offset = 0
                    }
                }
            }
        }

        /** Unpacks the blocks from [first] on that belong to one node as a whole, on several threads.
         * Returns how many there were; a single one is not worth the way there. */
        private inline fun unpackRun(
            source: ByteArray, nodeStart: Long, target: ByteArray, first: Int, position: Int, start: Long,
            sizes: IntArray, packedSizes: IntArray, flags: IntArray, alone: (Long, Long) -> Boolean,
        ): Int {
            val table = ArrayList<Int>()
            var at = position
            var out = start
            var i = first
            while (i < sizes.size) {
                val packed = packedSizes[i]
                val size = sizes[i]
                val kind = when (flags[i] and 0x3F) {
                    CompressionType.NONE -> 0
                    CompressionType.LZ4, CompressionType.LZ4HC -> 1
                    CompressionType.LZ4AK, CompressionType.LZ4AK_ALT -> 2
                    else -> break
                }
                if (packed <= 0 || size <= 0 || packed > source.size - at || out < nodeStart || out + size > nodeStart + target.size || !alone(out, out + size)) break
                table += at
                table += packed
                table += (out - nodeStart).toInt()
                table += size
                table += kind
                at += packed
                out += size
                i++
            }
            if (i - first < 4) return 0
            if (!NativeKernels.decodeBlocks(source, target, table.toIntArray())) throw UnityFormatException("Invalid LZ4 block")
            return i - first
        }

        private fun read(
            input: BundleInput, skip: ((String, Int) -> Boolean)?, checks: Map<String, Sink>? = null,
            ranges: List<StreamRange>? = null, retained: Long = 0,
        ): BundleFile {
            val reader = input.header()
            val signature = reader.cstring(16)
            if (signature != SIGNATURE) throw UnityFormatException("Not a UnityFS bundle ($signature)")
            val format = reader.i32()
            val player = reader.cstring(64)
            val engine = reader.cstring(64)
            val declared = reader.i64()
            val infoCompressedSize = reader.i32()
            val infoSize = reader.i32()
            val flags = reader.i32()
            if (format >= 7) reader.align(16)
            val newFlags = isNewFlagLayout(engine)
            // UnityCN-encrypted archives: 0x1400 in the new layout, 0x200 in the old one.
            val encrypted = if (newFlags) flags and 0x1400 != 0 else flags and FLAG_PADDING_AT_START != 0
            if (encrypted) throw UnityFormatException("Encrypted bundles are not supported", reason = FormatReason.ENCRYPTED)
            val atEnd = flags and FLAG_INFO_AT_END != 0
            val infoOffset = if (atEnd) endOf(input.size, declared) - infoCompressedSize else reader.position
            if (infoSize.toLong() + infoCompressedSize > Runtime.getRuntime().maxMemory() / 3)
                throw UnityFormatException("Bundle directory exceeds memory budget", reason = FormatReason.MEMORY)
            val info = input.decode(flags and 0x3F, infoOffset, infoCompressedSize, infoSize)
            var position = if (atEnd) reader.position else infoOffset + infoCompressedSize
            val infoReader = ByteReader(info, bigEndian = true)
            infoReader.skip(16)
            val blockCount = infoReader.i32()
            if (blockCount < 0 || blockCount > 1_000_000) throw UnityFormatException("Bad block count $blockCount")
            val uncompressedSizes = IntArray(blockCount)
            val compressedSizes = IntArray(blockCount)
            val blockFlags = IntArray(blockCount)
            for (i in 0 until blockCount) {
                uncompressedSizes[i] = infoReader.i32()
                compressedSizes[i] = infoReader.i32()
                blockFlags[i] = infoReader.u16()
            }
            val nodeCount = infoReader.i32()
            if (nodeCount < 0 || nodeCount > 100_000) throw UnityFormatException("Bad node count $nodeCount")
            data class Entry(val offset: Long, val size: Long, val flags: Int, val path: String)
            val directory = List(nodeCount) {
                Entry(infoReader.i64(), infoReader.i64(), infoReader.i32(), infoReader.cstring())
            }
            val entries = if (ranges == null) directory else {
                val sources = directory.associateBy { it.path }
                ranges.map { range ->
                    val node = sources[range.path] ?: throw UnityFormatException("Unknown stream")
                    if ((node.flags and 4 != 0) != range.serialized) throw UnityFormatException("Unexpected node type")
                    if (range.offset < 0 || range.size <= 0 || range.size > node.size || range.offset > node.size - range.size)
                        throw UnityFormatException("Stream outside resource")
                    node.copy(offset = node.offset + range.offset, size = range.size)
                }
            }
            if (newFlags && (flags and FLAG_PADDING_AT_START) != 0) position = (position + 15) and -16

            val total = uncompressedSizes.sumOf { it.toLong() and 0xFFFFFFFFL }
            if (total > Int.MAX_VALUE - 64) throw UnityFormatException("Bundle data too large ($total)")
            var requested = retained
            val sizes = IntArray(entries.size) { i ->
                val entry = entries[i]
                if (entry.offset < 0 || entry.size < 0 || entry.offset > total - entry.size) {
                    throw UnityFormatException("Node ${entry.path} outside data")
                }
                if (skip?.invoke(entry.path, entry.flags) == true) 0 else {
                    if (checks == null) requested += entry.size
                    entry.size.toInt()
                }
            }
            // Check expanded size, including overlapping nodes, before allocating any payload.
            if (requested > Runtime.getRuntime().maxMemory() * 7 / 8)
                throw UnityFormatException("Bundle nodes exceed memory budget ($requested bytes)", reason = FormatReason.MEMORY)
            val nodes = entries.mapIndexed { i, entry ->
                BundleNode(entry.path, entry.flags, ByteArray(if (checks == null) sizes[i] else 0)).also {
                    it.expandedSize = entry.size.toInt()
                }
            }.toMutableList()
            // Every block goes straight into the nodes it belongs to; the data is never held as one stream beside them.
            var out = 0L
            val direct = if (checks == null) input.whole() else null
            var ready = 0
            for (i in 0 until blockCount) {
                val packed = compressedSizes[i]
                val size = uncompressedSizes[i]
                if (direct != null && i >= ready) {
                    val node = entries.indices.singleOrNull { sizes[it] > 0 && entries[it].offset < out + size && entries[it].offset + entries[it].size > out }
                    if (node != null) ready = i + unpackRun(direct, node.let(entries::get).offset, nodes[node].data, i, position, out,
                        uncompressedSizes, compressedSizes, blockFlags) { from, to -> entries.indices.all { it == node || sizes[it] == 0 || entries[it].offset >= to || entries[it].offset + entries[it].size <= from } }
                }
                if (i < ready) {
                    position += packed
                    out += size
                    continue
                }
                if (position < 0 || packed < 0 || size < 0 || packed > input.size - position) throw UnityFormatException("Truncated block $i")
                val end = out + size
                val wanted = entries.indices.filter { sizes[it] > 0 && entries[it].offset < end && entries[it].offset + entries[it].size > out }
                if (wanted.isNotEmpty()) {
                    val type = blockFlags[i] and 0x3F
                    fun copyRange(block: ByteArray, start: Int, position: Long, count: Int) {
                        for (k in wanted) {
                            val from = maxOf(entries[k].offset, position)
                            val to = minOf(entries[k].offset + entries[k].size, position + count)
                            if (from >= to) continue
                            val src = start + (from - position).toInt()
                            val dst = (from - entries[k].offset).toInt()
                            val length = (to - from).toInt()
                            if (checks == null) System.arraycopy(block, src, nodes[k].data, dst, length)
                            else checks.getValue(entries[k].path).accept(block, src, dst, length)
                        }
                    }
                    when (type) {
                        CompressionType.NONE -> {
                            if (packed != size) throw UnityFormatException("Stored block size mismatch")
                            if (checks != null && ranges != null) {
                                val scratch = input.buffer(DEFAULT_BLOCK_SIZE)
                                val entry = entries.single()
                                var start = maxOf(out, entry.offset)
                                val stop = minOf(end, entry.offset + entry.size)
                                while (start < stop) {
                                    val count = minOf(stop - start, scratch.size.toLong()).toInt()
                                    input.copy(position + (start - out).toInt(), scratch, 0, count)
                                    copyRange(scratch, 0, start, count)
                                    start += count
                                }
                            } else if (checks != null) {
                                val block = input.block(position, packed)
                                copyRange(block.bytes, block.offset, out, size)
                            } else for (k in wanted) {
                                val entry = entries[k]
                                val from = maxOf(entry.offset, out)
                                val to = minOf(entry.offset + entry.size, end)
                                input.copy(position + (from - out).toInt(), nodes[k].data,
                                    (from - entry.offset).toInt(), (to - from).toInt())
                            }
                        }
                        CompressionType.LZMA -> {
                            // Legacy bundles may put every node in a single large block.
                            val scratch = ByteArray(minOf(size, DEFAULT_BLOCK_SIZE))
                            Lzma.readBlock({ input.stream(position, packed) }, size) { stream ->
                                var at = 0
                                while (at < size) {
                                    val count = minOf(scratch.size, size - at)
                                    stream.readFully(scratch, 0, count)
                                    copyRange(scratch, 0, out + at, count)
                                    at += count
                                }
                            }
                        }
                        CompressionType.LZ4, CompressionType.LZ4HC, CompressionType.LZ4AK, CompressionType.LZ4AK_ALT -> {
                            val ak = type == CompressionType.LZ4AK || type == CompressionType.LZ4AK_ALT
                            if (maxOf(packed, size) <= 1024 * 1024) {
                                copyRange(input.lz4(position, packed, size, ak), 0, out, size)
                            } else {
                                var offset = out
                                Lz4.readLargeBlock(input.stream(position, packed), size, ak) { chunk, start, count ->
                                    copyRange(chunk, start, offset, count)
                                    offset += count
                                }
                            }
                        }
                        else -> throw UnityFormatException("Unsupported compression type $type")
                    }
                }
                position += packed
                out = end
            }
            val dataCompression = if (blockCount > 0) blockFlags[0] and 0x3F else CompressionType.NONE
            return BundleFile(format, player, engine, flags, nodes, dataCompression)
        }
    }
}
