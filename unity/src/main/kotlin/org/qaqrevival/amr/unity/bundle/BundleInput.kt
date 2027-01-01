package org.qaqrevival.amr.unity.bundle

import org.qaqrevival.amr.unity.NativeKernels
import org.qaqrevival.amr.unity.compress.Codecs
import org.qaqrevival.amr.unity.compress.CompressionType
import org.qaqrevival.amr.unity.compress.Lz4
import org.qaqrevival.amr.unity.io.ByteReader
import org.qaqrevival.amr.unity.io.UnityFormatException
import org.qaqrevival.amr.unity.serialized.ByteRegion
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.RandomAccessFile

/** A seekable source for one read. Streams share the cursor and are used sequentially. */
internal class BundleInput private constructor(
    private val bytes: ByteArray?, private val file: RandomAccessFile?, val size: Int,
    private val blocks: Map<Int, ByteRegion>? = null,
    private val scratch: Scratch = Scratch(),
) {
    class Scratch {
        var buffer = ByteArray(0)
        var decoded = ByteArray(0)
    }
    constructor(bytes: ByteArray) : this(bytes, null, bytes.size)
    // During verification the entire directory is in the header. Match each
    // payload against the offset and size read back from that directory.
    constructor(output: BundleOutput) : this(output.header, null, output.size, output.blocks)
    constructor(file: RandomAccessFile, scratch: Scratch = Scratch()) : this(null, file, file.length().let {
        if (it > Int.MAX_VALUE) throw UnityFormatException("Bundle too large")
        it.toInt()
    }, scratch = scratch)

    /** The complete archive when it is in memory and blocks can be unpacked side by side. */
    fun whole(): ByteArray? = bytes?.takeIf { blocks == null && NativeKernels.available }

    // Three bounded C strings (16, 64, 64), fixed fields and 16-byte alignment.
    fun header() = ByteReader(bytes ?: ByteArray(minOf(256, size)).also { copy(0, it, 0, it.size) })

    fun block(at: Int, length: Int): ByteRegion =
        blocks?.get(at)?.takeIf { it.size == length } ?: throw UnityFormatException("Bad output block at $at")

    fun copy(at: Int, dst: ByteArray, offset: Int, length: Int) {
        if (bytes != null) System.arraycopy(bytes, at, dst, offset, length)
        else {
            val source = checkNotNull(file)
            if (source.filePointer != at.toLong()) source.seek(at.toLong())
            source.readFully(dst, offset, length)
        }
    }

    fun buffer(length: Int): ByteArray {
        if (scratch.buffer.size < length) scratch.buffer = ByteArray(maxOf(BundleFile.DEFAULT_BLOCK_SIZE, length))
        return scratch.buffer
    }

    /** The caller scatters this block into its final nodes before asking for the next one. */
    fun lz4(at: Int, length: Int, expected: Int, ak: Boolean): ByteArray {
        if (scratch.decoded.size != expected) scratch.decoded = ByteArray(expected)
        val decoded = scratch.decoded
        if (blocks != null) {
            val src = block(at, length)
            return Lz4.decompressInto(src.bytes, src.offset, length, decoded, ak)
        }
        if (bytes != null) return Lz4.decompressInto(bytes, at, length, decoded, ak)
        val buffer = buffer(length)
        copy(at, buffer, 0, length)
        return Lz4.decompressInto(buffer, 0, length, decoded, ak)
    }

    fun decode(type: Int, at: Int, length: Int, expected: Int): ByteArray {
        if (at < 0 || length < 0 || length > size - at || expected < 0) throw UnityFormatException("Invalid block bounds")
        if (bytes != null) return Codecs.decompress(type, bytes, at, length, expected)
        if (type == CompressionType.NONE) {
            if (expected != length) throw UnityFormatException("Stored block size mismatch")
            return ByteArray(length).also { copy(at, it, 0, length) }
        }
        // The directory is read once. Do not retain its compressed data as block scratch.
        val packed = ByteArray(length)
        copy(at, packed, 0, length)
        return Codecs.decompress(type, packed, 0, length, expected)
    }

    fun stream(at: Int, length: Int): InputStream {
        if (blocks != null) {
            val src = block(at, length)
            return ByteArrayInputStream(src.bytes, src.offset, length)
        }
        if (bytes != null) return ByteArrayInputStream(bytes, at, length)
        val source = checkNotNull(file)
        source.seek(at.toLong())
        return object : InputStream() {
            private var left = length
            override fun read(): Int {
                if (left == 0) return -1
                left--
                return source.read()
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (left == 0) return -1
                return source.read(b, off, minOf(left, len)).also { if (it > 0) left -= it }
            }
        }.buffered(64 * 1024)
    }
}
