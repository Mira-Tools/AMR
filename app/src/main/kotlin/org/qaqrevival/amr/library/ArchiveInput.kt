package org.qaqrevival.amr.library

import org.qaqrevival.amr.unity.NativeArchives
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.FileChannel
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel

/**
 * The bytes of one archive, read where they are: a file, a descriptor the system's picker handed
 * out, several volumes one after another, or what follows a picture or video.
 */
internal class ArchiveInput private constructor(
    val name: String, private val parts: List<Part>, private val key: ByteArray? = null, type: ArchiveType? = null,
) : Closeable {
    /** A run of bytes of one open file. [native] is its path, or `fd:` with its descriptor. */
    private class Part(val name: String, val channel: FileChannel, val native: String, val start: Long, val size: Long, val owner: Closeable)

    val size: Long = parts.sumOf { it.size }
    val volumes: Int get() = parts.size
    val volumeNames: List<String> get() = parts.map { it.name }
    /** The kind of archive this is by its first bytes; null when it is none. */
    val type: ArchiveType? by lazy { type ?: ArchiveExtractor.typeOf(bytes(0, 512)) }

    /** For an archive that is read from the end and may begin with something else. */
    fun taken(type: ArchiveType) = ArchiveInput(name, parts, key, type)

    /** Bytes at [position], fewer at the end; -1 past it. */
    fun read(position: Long, buffer: ByteBuffer): Int {
        if (!buffer.hasRemaining()) return 0
        var at = position
        for (part in parts) {
            if (at >= part.size) {
                at -= part.size
                continue
            }
            val limit = buffer.limit()
            val first = buffer.position()
            buffer.limit(first + minOf(buffer.remaining().toLong(), part.size - at).toInt())
            val count = try { part.channel.read(buffer, part.start + at) } finally { buffer.limit(limit) }
            if (count <= 0) throw IOException("${part.name} is shorter than expected")
            if (key != null) for (i in 0 until count) {
                buffer.put(first + i, (buffer.get(first + i).toInt() xor key[((position + i) % key.size).toInt()].toInt()).toByte())
            }
            return count
        }
        return -1
    }

    /** Up to [count] bytes from [position]. */
    fun bytes(position: Long, count: Int): ByteArray {
        val length = minOf(count.toLong(), size - position).coerceAtLeast(0).toInt()
        val buffer = ByteBuffer.allocate(length)
        var at = position
        while (buffer.hasRemaining()) {
            val n = read(at, buffer)
            if (n < 0) break
            at += n
        }
        return buffer.array()
    }

    fun channel(): SeekableByteChannel = View()
    fun volumeChannels(): List<SeekableByteChannel> = parts.indices.map { volume(it).View() }

    /** One volume by itself. Closing it leaves the file open for the others. */
    fun volume(index: Int) = ArchiveInput(parts[index].name, listOf(parts[index]), key)

    /** What follows [offset], combined with [key] when there is one. Closing the whole closes it. */
    fun tail(offset: Long, key: ByteArray? = null): ArchiveInput = slice(offset, size - offset, key)

    fun slice(offset: Long, length: Long, key: ByteArray? = null): ArchiveInput {
        val part = parts.single()
        require(offset >= 0 && length >= 0 && offset <= part.size - length)
        return ArchiveInput(name, listOf(Part(part.name, part.channel, part.native, part.start + offset, length, part.owner)), key ?: this.key)
    }

    fun stream(): InputStream = object : InputStream() {
        private var at = 0L
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val count = read(at, ByteBuffer.wrap(buffer, offset, length))
            if (count > 0) at += count
            return count
        }
    }

    fun spans() = NativeArchives.Spans(
        parts.map { it.native }.toTypedArray(),
        LongArray(parts.size * 2) { if (it % 2 == 0) parts[it / 2].start else parts[it / 2].size }, key,
    )

    override fun close() = parts.forEach { runCatching { it.owner.close() } }

    private inner class View : SeekableByteChannel {
        private var at = 0L
        private var open = true
        override fun read(buffer: ByteBuffer): Int {
            if (!open) throw ClosedChannelException()
            val count = read(at, buffer)
            if (count > 0) at += count
            return count
        }

        override fun position() = at
        override fun position(value: Long): SeekableByteChannel = apply { at = value }
        override fun size() = size
        override fun isOpen() = open
        override fun close() { open = false }
        override fun write(source: ByteBuffer): Int = throw NonWritableChannelException()
        override fun truncate(value: Long): SeekableByteChannel = throw NonWritableChannelException()
    }

    companion object {
        fun of(file: File): ArchiveInput = of(listOf(file))

        fun of(files: List<File>): ArchiveInput = join(files.map { file ->
            val stream = file.inputStream()
            ArchiveInput(file.name, listOf(Part(file.name, stream.channel, file.path, 0, stream.channel.size(), stream)))
        })

        /** [owner] closes the file behind [channel]. The native side reads from [descriptor] by offset, without moving it. */
        fun of(name: String, channel: FileChannel, descriptor: Int, owner: Closeable) =
            ArchiveInput(name, listOf(Part(name, channel, "fd:$descriptor", 0, channel.size(), owner)))

        /** The volumes of one archive in their order. */
        fun join(inputs: List<ArchiveInput>): ArchiveInput =
            inputs.singleOrNull() ?: ArchiveInput(inputs.first().name, inputs.flatMap { it.parts })
    }
}
