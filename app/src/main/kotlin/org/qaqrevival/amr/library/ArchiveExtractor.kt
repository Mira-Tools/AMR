package org.qaqrevival.amr.library

import com.github.junrar.Archive
import com.github.junrar.ArchiveOptions
import com.github.junrar.UnrarCallback
import com.github.junrar.exception.CrcErrorException
import com.github.junrar.exception.RarException
import com.github.junrar.exception.UnsupportedDictionarySizeException
import com.github.junrar.io.SeekableReadOnlyByteChannel
import com.github.junrar.volume.Volume
import com.github.junrar.volume.VolumeManager
import kotlinx.coroutines.CancellationException
import org.apache.commons.compress.MemoryLimitException
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.qaqrevival.amr.unity.NativeArchives
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.CheckedOutputStream
import java.util.zip.GZIPInputStream

enum class ArchiveType { ZIP, SEVEN_ZIP, RAR, TAR, GZIP, BZIP2, XZ, ZSTD }

enum class ExtractFailure { NOT_ARCHIVE, TOO_MANY_FILES, TOO_LARGE, MEMORY, SPACE, MISSING_VOLUME, UNSUPPORTED, DAMAGED }

sealed interface ExtractResult {
    data class Ok(val password: String?) : ExtractResult
    data class NeedsPassword(val archive: String, val wrong: Boolean) : ExtractResult
    /**
     * @param value what the message names: the volume that is missing, or the bytes of space that are.
     * @param detail for the log.
     */
    data class Failed(val reason: ExtractFailure, val value: String = "", val detail: String = "") : ExtractResult
}

internal class ArchiveEntry(val name: String, val size: Long)

/** Follows an archive while it is unpacked. Both are called on the thread that unpacks. */
internal interface UnpackListener {
    /** Every file to come, where the archive says so beforehand. Asked again for each password tried. */
    fun expect(files: List<ArchiveEntry>) = Unit
    /** [file] is complete and its checksum right. */
    fun take(name: String, file: File) = Unit
}

/** The next [count] bytes, fewer when the stream ends before. */
internal fun InputStream.upTo(count: Int): ByteArray {
    val bytes = ByteArray(count)
    var size = 0
    while (size < count) {
        val n = read(bytes, size, count - size)
        if (n <= 0) break
        size += n
    }
    return if (size == count) bytes else bytes.copyOf(size)
}

/** Unpacks mod archives with zip-slip protection and size limits. */
internal object ArchiveExtractor {
    private const val MAX_ENTRIES = 50_000
    private const val MAX_TOTAL = 8L * 1024 * 1024 * 1024
    private const val BUFFER_SIZE = 128 * 1024
    private const val SPACE_MARGIN = 64L * 1024 * 1024

    /** What a decoder may use outside the Java heap; the app sets it from the memory the device has free. */
    @Volatile var nativeMemory: () -> Long = { 1L shl 30 }

    // Bound decoder workspaces, not the file or solid block size. Leave room for the
    // running app and for the decoder's own buffers on top of its dictionary.
    private fun heapBudget(): Long = Runtime.getRuntime().run {
        val available = maxMemory() - (totalMemory() - freeMemory())
        minOf(maxMemory() * 3 / 5, available - 16L * 1024 * 1024).coerceAtLeast(1024L)
    }

    fun typeOf(head: ByteArray): ArchiveType? {
        fun starts(at: Int, vararg expected: Int) =
            head.size >= at + expected.size && expected.indices.all { head[at + it].toInt() and 0xFF == expected[it] }
        return when {
            starts(0, 0x50, 0x4B, 0x03, 0x04) || starts(0, 0x50, 0x4B, 0x05, 0x06) || starts(0, 0x50, 0x4B, 0x07, 0x08) -> ArchiveType.ZIP
            starts(0, 0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C) -> ArchiveType.SEVEN_ZIP
            starts(0, 0x52, 0x61, 0x72, 0x21) -> ArchiveType.RAR
            starts(0, 0x1F, 0x8B, 0x08) -> ArchiveType.GZIP
            starts(0, 0x42, 0x5A, 0x68) && head.size > 9 && head[3] in '1'.code..'9'.code && starts(4, 0x31, 0x41, 0x59, 0x26) -> ArchiveType.BZIP2
            starts(0, 0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00) -> ArchiveType.XZ
            starts(0, 0x28, 0xB5, 0x2F, 0xFD) -> ArchiveType.ZSTD
            starts(257, 'u'.code, 's'.code, 't'.code, 'a'.code, 'r'.code) -> ArchiveType.TAR
            else -> null
        }
    }

    fun typeOf(file: File): ArchiveType? = runCatching {
        typeOf(file.inputStream().use { it.upTo(512) })
    }.getOrNull()

    /** Tries no password first, then each of [passwords]. */
    fun extract(
        input: ArchiveInput, target: File, passwords: Sequence<String>, memory: Long? = null,
        listener: UnpackListener = object : UnpackListener {}, check: () -> Unit = {},
    ): ExtractResult {
        val type = input.type ?: return ExtractResult.Failed(ExtractFailure.NOT_ARCHIVE)
        val attempts = sequenceOf<String?>(null) + passwords.distinct()
        var sawWrong = false
        for (password in attempts) {
            check()
            target.deleteRecursively()
            target.mkdirs()
            val destination = Destination(target, listener, check)
            // Once a file has come out right the password is, and what goes wrong afterwards is damage.
            fun wrong() = password != null && destination.finished == 0
            try {
                when (type) {
                    ArchiveType.ZIP -> zip(input, destination, password)
                    ArchiveType.SEVEN_ZIP -> if (NativeArchives.available) sevenZip(input, destination, password, memory ?: nativeMemory())
                        else sevenZipInJava(input, destination, password, memory ?: heapBudget())
                    ArchiveType.RAR -> rar(input, destination, password, memory ?: heapBudget())
                    else -> stream(input, type, destination, memory ?: nativeMemory())
                }
                return ExtractResult.Ok(password)
            } catch (_: OutOfMemoryError) {
                // Third-party header readers allocate directory metadata before
                // the first entry can be checked against our limits.
                destination.abandon()
                return ExtractResult.Failed(ExtractFailure.MEMORY)
            } catch (error: Exception) {
                destination.abandon()
                when (error) {
                    is CancellationException -> throw error
                    is Refused -> return ExtractResult.Failed(error.reason, error.value, error.message.orEmpty())
                    is MemoryLimitException, is UnsupportedDictionarySizeException -> return ExtractResult.Failed(ExtractFailure.MEMORY)
                    is PasswordNeeded, is ZipReader.PasswordRequired -> if (password != null) sawWrong = true
                    else -> {
                        if (full(error)) return ExtractResult.Failed(ExtractFailure.SPACE, detail = error.toString())
                        if (!wrong()) return ExtractResult.Failed(ExtractFailure.DAMAGED, detail = error.toString())
                        sawWrong = true
                    }
                }
            }
        }
        return ExtractResult.NeedsPassword(input.name, sawWrong)
    }

    private class PasswordNeeded : IOException("Password required")
    private class Refused(val reason: ExtractFailure, val value: String = "", detail: String = "") : IOException(detail)

    /** The storage filled up. The system only says so in words. */
    private fun full(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.take(6).any { "ENOSPC" in it.message.orEmpty() || "No space left" in it.message.orEmpty() }

    private class Destination(private val root: File, private val listener: UnpackListener, val check: () -> Unit) {
        private val prefix = root.canonicalPath + File.separator
        private val buffer = ByteArray(BUFFER_SIZE)
        private var folder = root
        private var entries = 0
        private var bytes = 0L
        private var current: Pair<String, File>? = null
        var finished = 0
            private set

        /** Known sizes are compared with the space there is before anything is written. */
        fun expect(files: List<ArchiveEntry>) {
            if (files.size > MAX_ENTRIES) throw Refused(ExtractFailure.TOO_MANY_FILES)
            val total = files.sumOf { maxOf(0, it.size) }
            if (total > MAX_TOTAL) throw Refused(ExtractFailure.TOO_LARGE)
            // The library keeps about as much as comes out; one file at a time is there twice.
            needs(total + (files.maxOfOrNull { it.size } ?: 0))
            listener.expect(files)
        }

        fun needs(size: Long) {
            val missing = size + SPACE_MARGIN - root.usableSpace
            if (missing > 0) throw Refused(ExtractFailure.SPACE, missing.toString(), "$missing bytes short")
        }

        /** Null for a name that leads outside. */
        fun entry(name: String, size: Long): File? {
            check()
            entries++
            if (entries > MAX_ENTRIES) throw Refused(ExtractFailure.TOO_MANY_FILES)
            if (size > MAX_TOTAL - bytes) throw Refused(ExtractFailure.TOO_LARGE)
            bytes += maxOf(0, size)
            val clean = name.replace('\\', '/').trimStart('/')
            if (clean.isEmpty() || clean.split('/').any { it == ".." }) return null
            val file = File(root, clean)
            if (!file.canonicalPath.startsWith(prefix)) return null
            val parent = file.parentFile ?: return null
            if (parent != folder) {
                parent.mkdirs()
                folder = parent
            }
            current = clean to file
            return file
        }

        fun done() {
            val (name, file) = current ?: return
            current = null
            finished++
            listener.take(name, file)
        }

        fun write(name: String, size: Long, open: () -> InputStream) {
            val file = entry(name, size) ?: return
            open().use { source -> save(file, source, limit = size < 0) }
            done()
        }

        fun save(file: File, source: InputStream, limit: Boolean = false) {
            file.outputStream().use { stream ->
                while (true) {
                    check()
                    val n = source.read(buffer)
                    if (n < 0) break
                    stream.write(buffer, 0, n)
                    // Only a stream that does not say how long it is can still pass the limit here.
                    if (limit) {
                        bytes += n
                        if (bytes > MAX_TOTAL) throw Refused(ExtractFailure.TOO_LARGE)
                    }
                }
            }
        }

        /** Takes back what a failed attempt left. What was handed on already belongs to the listener. */
        fun abandon() {
            if (finished == 0) root.deleteRecursively() else current?.second?.delete()
        }
    }

    private fun zip(input: ArchiveInput, destination: Destination, password: String?) {
        ZipReader(input).use { zip ->
            if (password == null && zip.entries.any(zip::encrypted)) throw PasswordNeeded()
            destination.expect(zip.entries.map { ArchiveEntry(zip.name(it), it.size) })
            for (entry in zip.entries) destination.write(zip.name(entry), entry.size) { zip.open(entry, password) }
        }
    }

    private fun sevenZip(input: ArchiveInput, destination: Destination, password: String?, memory: Long) {
        var failure: Throwable? = null
        fun <T> guarded(otherwise: T, block: () -> T): T = try {
            block()
        } catch (e: Throwable) {
            // Nothing is thrown through native code; the run ends and the reason is thrown after it.
            failure = e
            otherwise
        }
        val result = NativeArchives.sevenZip(input.spans(), password, memory, minOf(4, Runtime.getRuntime().availableProcessors()), object : NativeArchives.Listener {
            override fun list(names: Array<String>, sizes: LongArray) = guarded(false) {
                destination.expect(names.indices.map { ArchiveEntry(names[it], sizes[it]) })
                true
            }

            override fun entry(name: String, size: Long): String? = guarded(null) { destination.entry(name, size)?.path }
            override fun advance(bytes: Long): Boolean = failure == null && guarded(false) {
                if (bytes == 0L) destination.done() else destination.check()
                true
            }
        })
        failure?.let { throw it }
        when (result) {
            null -> return
            "password", "wrong" -> throw PasswordNeeded()
            "memory" -> throw Refused(ExtractFailure.MEMORY)
            "space" -> throw Refused(ExtractFailure.SPACE)
            "unsupported" -> throw Refused(ExtractFailure.UNSUPPORTED, detail = "7z method")
            else -> throw IOException(result.removePrefix("error: "))
        }
    }

    /** Only where the native library is not loaded: previews and tests on a computer. */
    private fun sevenZipInJava(input: ArchiveInput, destination: Destination, password: String?, memory: Long) {
        val builder = SevenZFile.builder().setSeekableByteChannel(input.channel()).setMaxMemoryLimitKiB((memory / 1024).toInt())
        if (password != null) builder.setPassword(password.toCharArray())
        try {
            builder.get().use { seven ->
                destination.expect(seven.entries.filter { !it.isDirectory && it.hasStream() }.map { ArchiveEntry(it.name, it.size) })
                while (true) {
                    val entry = seven.nextEntry ?: break
                    if (entry.isDirectory || !entry.hasStream()) continue
                    destination.write(entry.name, entry.size) {
                        object : InputStream() {
                            override fun read() = seven.read()
                            override fun read(buffer: ByteArray, offset: Int, length: Int) = seven.read(buffer, offset, length)
                        }
                    }
                }
            }
        } catch (_: PasswordRequiredException) {
            throw PasswordNeeded()
        }
    }

    private class RarVolume(private val archive: Archive, private val input: ArchiveInput) : Volume {
        override fun getArchive() = archive
        override fun getLength() = input.size
        override fun getChannel(): SeekableReadOnlyByteChannel = object : SeekableReadOnlyByteChannel {
            private val buffer = ByteBuffer.allocate(64 * 1024).apply { limit(0) }
            private var end = 0L
            override fun getPosition() = end - buffer.remaining()
            override fun setPosition(value: Long) {
                val start = end - buffer.limit()
                if (value in start..end) buffer.position((value - start).toInt())
                else { end = value; buffer.limit(0) }
            }

            private fun fill(): Boolean {
                buffer.clear()
                val n = input.read(end, buffer)
                buffer.flip()
                if (n > 0) end += n
                return n > 0
            }

            override fun read(): Int = if (buffer.hasRemaining() || fill()) buffer.get().toInt() and 0xFF else -1
            override fun read(target: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                if (!buffer.hasRemaining() && length < buffer.capacity() && !fill()) return -1
                if (buffer.hasRemaining()) {
                    val n = minOf(length, buffer.remaining())
                    buffer.get(target, offset, n)
                    return n
                }
                buffer.limit(0)
                return input.read(end, ByteBuffer.wrap(target, offset, length)).also { if (it > 0) end += it }
            }

            override fun readFully(target: ByteArray, count: Int): Int {
                var at = 0
                while (at < count) {
                    val n = read(target, at, count - at)
                    if (n <= 0) break
                    at += n
                }
                return at
            }

            override fun close() = Unit
        }
    }

    private fun rar(input: ArchiveInput, destination: Destination, password: String?, memory: Long) {
        val parts = if (ArchiveVolumes.isCut(input.volumeNames)) listOf(input) else List(input.volumes, input::volume)
        var next = 0
        var missing = false
        val volumes = VolumeManager { archive, _ ->
            if (next < parts.size) RarVolume(archive, parts[next++]) else null.also { missing = true }
        }
        val options = ArchiveOptions.builder().password(password?.toCharArray()).maxDictionarySize(memory)
            .unrarCallback(object : UnrarCallback {
                override fun isNextVolumeReady(nextVolume: Volume) = true
                override fun volumeProgressChanged(current: Long, total: Long) = destination.check()
            }).build()
        fun incomplete() = Refused(ExtractFailure.MISSING_VOLUME, ArchiveVolumes.next(input.volumeNames))
        try {
            Archive(volumes, options).use { rar ->
                if ((rar.isEncrypted || rar.isPasswordProtected) && password == null) throw PasswordNeeded()
                // Each volume only lists what is in it. Walk through all of them once, and come back to the first.
                val headers = rar.fileHeaders.toMutableList()
                for (part in parts.drop(1)) {
                    rar.setVolume(RarVolume(rar, part))
                    headers += rar.fileHeaders
                }
                if (headers.lastOrNull()?.isSplitAfter == true) throw incomplete()
                if (parts.size > 1) {
                    rar.setVolume(RarVolume(rar, parts[0]))
                    next = 1
                }
                destination.expect(headers.filter { !it.isDirectory && !it.isSplitBefore }.map { ArchiveEntry(it.fileName, it.fullUnpackSize) })
                while (true) {
                    val header = rar.nextFileHeader()
                    if (header == null) {
                        if (next >= parts.size) break
                        rar.setVolume(RarVolume(rar, parts[next++]))
                        continue
                    }
                    // The rest of a file that began in the volume before has been read with it.
                    if (header.isDirectory || header.isSplitBefore) continue
                    val out = destination.entry(header.fileName, header.fullUnpackSize) ?: continue
                    CheckedOutputStream(out.outputStream(), CRC32()).use { written ->
                        try {
                            rar.extractFile(header, written)
                        } catch (e: CrcErrorException) {
                            // junrar starts the sum anew in every volume of a RAR 4 set; the last one holds that of the whole file.
                            val last = headers.dropWhile { it.fileName != header.fileName }.firstOrNull { !it.isSplitAfter }
                            if (!header.isSplitAfter || last == null || last.fileName != header.fileName || last.fileCRC != written.checksum.value.toInt()) throw e
                        }
                    }
                    destination.done()
                }
            }
        } catch (e: RarException) {
            generateSequence<Throwable>(e) { it.cause }.firstOrNull { it is CancellationException }?.let { throw it }
            if (e is UnsupportedDictionarySizeException) throw e
            if (e is com.github.junrar.exception.MissingNextVolumeException || e is com.github.junrar.exception.MissingPreviousVolumeException) throw incomplete()
            if (e is com.github.junrar.exception.UnsupportedRarMethodException || e is com.github.junrar.exception.UnsupportedRarVersionException)
                throw Refused(ExtractFailure.UNSUPPORTED, detail = e.toString())
            if (password == null && (e is com.github.junrar.exception.WrongPasswordException || e is com.github.junrar.exception.UnsupportedRarEncryptedException ||
                    e is com.github.junrar.exception.InitDeciphererFailedException)) throw PasswordNeeded()
            if (missing && destination.finished == 0 && password == null) throw incomplete()
            throw e
        }
    }

    /** One compressed file, or a tar with or without compression around it. */
    private fun stream(input: ArchiveInput, type: ArchiveType, destination: Destination, memory: Long) {
        fun native(kind: NativeArchives.Compression) = NativeArchives.open(kind, input.spans(), memory) ?: throw IOException("Damaged ${kind.name} stream")
        // What comes out is not known beforehand; it is no less than what goes in.
        destination.needs(input.size)
        val source = BufferedInputStream(when (type) {
            ArchiveType.GZIP -> GZIPInputStream(input.stream(), BUFFER_SIZE)
            ArchiveType.BZIP2 -> BZip2CompressorInputStream(input.stream().buffered(BUFFER_SIZE), true)
            ArchiveType.XZ -> if (NativeArchives.available) native(NativeArchives.Compression.XZ) else XZInputStream(input.stream().buffered(BUFFER_SIZE))
            ArchiveType.ZSTD -> if (NativeArchives.available) native(NativeArchives.Compression.ZSTD) else throw Refused(ExtractFailure.UNSUPPORTED)
            else -> input.stream()
        }, BUFFER_SIZE)
        source.use {
            source.mark(1024)
            val head = source.upTo(512)
            source.reset()
            if (typeOf(head) != ArchiveType.TAR) {
                val name = File(input.name).name.replace(Regex("""\.(gz|bz2|xz|zst|zstd)$""", RegexOption.IGNORE_CASE), "").ifEmpty { "file" }
                destination.write(name, -1) { source }
                return
            }
            val tar = TarArchiveInputStream(source, "UTF-8")
            while (true) {
                val entry = tar.nextEntry ?: break
                if (!entry.isFile || !tar.canReadEntryData(entry)) continue
                destination.write(entry.name, entry.size) {
                    object : InputStream() {
                        override fun read() = tar.read()
                        override fun read(buffer: ByteArray, offset: Int, length: Int) = tar.read(buffer, offset, length)
                    }
                }
            }
        }
    }
}
