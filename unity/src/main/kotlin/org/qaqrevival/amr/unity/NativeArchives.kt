package org.qaqrevival.amr.unity

import org.qaqrevival.amr.unity.io.FormatReason
import org.qaqrevival.amr.unity.io.UnityFormatException
import java.io.InputStream

/**
 * Archives and compressed streams read by the native library. The bytes come from [Spans]:
 * files or descriptors, whole or in part, one after another, so an archive is never copied first.
 */
object NativeArchives {
    val available: Boolean get() = NativeKernels.available

    /**
     * @param names a path, or `fd:` with the number of a descriptor that stays the caller's.
     * @param ranges offset and size of each.
     * @param key combined with the bytes when not null, repeating from the first.
     */
    class Spans(internal val names: Array<String>, internal val ranges: LongArray, internal val key: ByteArray? = null)

    /** Called on the thread that unpacks, from native code by name. */
    interface Listener {
        /** Every file in the order it comes; false ends the run. */
        fun list(names: Array<String>, sizes: LongArray): Boolean
        /** Where to write the file, or null to leave it out. */
        fun entry(name: String, size: Long): String?
        /** Bytes written since the last call; 0 once the file last asked about is complete and its checksum right. */
        fun advance(bytes: Long): Boolean
    }

    /** Null when everything was written, else `password`, `wrong`, `memory`, `space`, `unsupported`, `cancelled` or `error: …`. */
    fun sevenZip(source: Spans, password: String?, memory: Long, threads: Int, listener: Listener): String? =
        sevenZip(source.names, source.ranges, source.key, password, memory, threads, listener)

    private external fun sevenZip(
        names: Array<String>, spans: LongArray, key: ByteArray?, password: String?, memory: Long, threads: Int, listener: Listener,
    ): String?

    enum class Compression { XZ, ZSTD }

    /** Null when the stream does not begin as it should. */
    fun open(kind: Compression, source: Spans, memory: Long): InputStream? =
        handle(openStream(kind.ordinal + 1, source.names, source.ranges, source.key, memory))

    /** A raw LZMA stream after its five bytes of properties, as UnityFS stores a block. */
    internal fun lzma(data: ByteArray, offset: Int, length: Int, size: Int): InputStream? =
        handle(openLzma(data, offset, length, size.toLong()))

    private fun handle(value: Long): InputStream? = if (value == 0L) null else NativeStream(value)

    private external fun openStream(kind: Int, names: Array<String>, spans: LongArray, key: ByteArray?, memory: Long): Long
    private external fun openLzma(data: ByteArray, offset: Int, length: Int, size: Long): Long
    private external fun readStream(handle: Long, output: ByteArray, offset: Int, length: Int): Int
    private external fun closeStream(handle: Long)

    private class NativeStream(private var handle: Long) : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (handle == 0L) return -1
            return when (val count = readStream(handle, buffer, offset, length)) {
                0 -> -1
                in 1..length -> count
                else -> throw UnityFormatException("Damaged compressed data", reason = FormatReason.DAMAGED)
            }
        }

        override fun close() {
            val value = handle
            handle = 0
            if (value != 0L) closeStream(value)
        }
    }
}
