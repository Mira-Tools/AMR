package org.qaqrevival.amr.library

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.archivers.zip.ZipShort
import org.apache.commons.compress.archivers.zip.ZipSplitReadOnlySeekableByteChannel
import org.qaqrevival.amr.unity.NativeArchives
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The record at the end of a zip that says where its directory is, and the comment it carries. */
internal object ZipDirectory {
    /** @param absolute offsets count from the start of the file and not from the first entry, in a zip that follows something else. */
    class End(val comment: ByteArray, val absolute: Boolean)

    fun end(input: ArchiveInput): End? {
        val from = maxOf(0, input.size - 22 - 0xFFFF)
        val tail = input.bytes(from, (input.size - from).toInt())
        val data = ByteBuffer.wrap(tail).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (at in tail.size - 22 downTo 0) {
            if (tail[at] != 'P'.code.toByte() || data.getInt(at) != 0x06054b50) continue
            val length = data.getShort(at + 20).toInt() and 0xFFFF
            if (at + 22 + length > tail.size) continue
            val size = data.getInt(at + 12).toLong() and 0xFFFFFFFFL
            val offset = data.getInt(at + 16).toLong() and 0xFFFFFFFFL
            return End(tail.copyOfRange(at + 22, at + 22 + length), offset > 0 && offset + size == from + at)
        }
        return null
    }

    /** Names and comments without the UTF-8 mark are often GBK, from Windows tools. */
    fun text(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        String(bytes, Charset.forName("GB18030"))
    }
}

/** A zip read through its directory, including ZipCrypto and WinZip AES entries. */
internal class ZipReader(private val input: ArchiveInput) : Closeable {
    class PasswordRequired : IOException("Password required")

    private val zip: ZipFile = ZipFile.builder()
        .setSeekableByteChannel(if (ArchiveVolumes.isCut(input.volumeNames)) input.channel() else ZipSplitReadOnlySeekableByteChannel(input.volumeChannels()))
        .setIgnoreLocalFileHeader(true).get()

    /** Files in the order their data is stored. */
    val entries: List<ZipArchiveEntry> = zip.entriesInPhysicalOrder.toList().filter { !it.isDirectory && !name(it).endsWith("/") }

    fun name(entry: ZipArchiveEntry): String = if (entry.generalPurposeBit.usesUTF8ForNames() ||
        entry.nameSource == ZipArchiveEntry.NameSource.UNICODE_EXTRA_FIELD || entry.rawName == null) entry.name
    else ZipDirectory.text(entry.rawName)

    fun encrypted(entry: ZipArchiveEntry) = entry.generalPurposeBit.usesEncryption()

    /** The entry's contents; reading to the end fails when they do not match its checksum. */
    fun open(entry: ZipArchiveEntry, password: String?): InputStream {
        val data = if (encrypted(entry)) decrypted(entry, password ?: throw PasswordRequired())
        else when (entry.method) {
            93, 95 -> native(entry)
            else -> zip.getInputStream(entry)
        }
        // A WinZip AES entry of the second version carries no checksum; its own code has been compared.
        return Checked(data, if (entry.crc <= 0 && encrypted(entry)) -1 else entry.crc, entry.size)
    }

    private fun native(entry: ZipArchiveEntry): InputStream {
        val kind = if (entry.method == 93) NativeArchives.Compression.ZSTD else NativeArchives.Compression.XZ
        if (!NativeArchives.available || input.volumes != 1) throw IOException("Unsupported compression method ${entry.method}")
        zip.getRawInputStream(entry).close() // Finds the offset of the data.
        return NativeArchives.open(kind, input.slice(entry.dataOffset, entry.compressedSize).spans(), 256L shl 20)
            ?: throw IOException("Damaged entry ${entry.name}")
    }

    private fun decrypted(entry: ZipArchiveEntry, password: String): InputStream {
        var method = entry.method
        val aes = if (method == 99) entry.getExtraField(ZipShort(0x9901))?.centralDirectoryData?.takeIf { it.size >= 7 }
            ?: throw IOException("Unsupported encryption") else null
        if (aes != null) method = (aes[5].toInt() and 0xFF) or ((aes[6].toInt() and 0xFF) shl 8)
        // Tools disagree about how a password in Chinese becomes bytes.
        val candidates = listOf(password.toByteArray(), password.toByteArray(Charset.forName("GB18030"))).distinctBy { it.toList() }
        val plain = candidates.firstNotNullOfOrNull { secret ->
            val raw = zip.getRawInputStream(entry).buffered(64 * 1024)
            val result = if (aes != null) AesStream.open(raw, entry.compressedSize, aes[4].toInt(), secret)
            else CryptoStream.open(raw, secret, if (entry.generalPurposeBit.usesDataDescriptor()) null else (entry.crc ushr 24).toInt())
            if (result == null) raw.close()
            result
        } ?: throw PasswordRequired()
        return when (method) {
            0 -> plain
            // An inflater without a zlib header wants one byte past the end.
            8 -> object : InflaterInputStream(SequenceInputStream(plain, ByteArrayInputStream(ByteArray(1))), Inflater(true), 64 * 1024) {
                override fun close() {
                    super.close()
                    inf.end()
                }
            }
            else -> throw IOException("Unsupported compression method $method in an encrypted entry")
        }
    }

    override fun close() = zip.close()

    private class Checked(private val source: InputStream, private val expected: Long, private val size: Long) : InputStream() {
        private val crc = CRC32()
        private var count = 0L
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val n = source.read(buffer, offset, length)
            if (n > 0) {
                crc.update(buffer, offset, n)
                count += n
                // The space was measured by what the archive says; more than that never stops in time by itself.
                if (size in 0 until count) throw IOException("Longer than stated")
            } else if (n < 0 && (expected >= 0 && crc.value != expected || size >= 0 && count != size)) throw IOException("Checksum mismatch")
            return n
        }

        override fun close() = source.close()
    }

    /** The cipher of PKZIP: three keys moved on by every plain byte. */
    private class CryptoStream(private val source: InputStream, secret: ByteArray) : InputStream() {
        private var a = 0x12345678
        private var b = 0x23456789
        private var c = 0x34567890

        init { for (byte in secret) advance(byte.toInt() and 0xFF) }

        private fun step(crc: Int, value: Int) = (crc ushr 8) xor TABLE[(crc xor value) and 0xFF]
        private fun advance(plain: Int) {
            a = step(a, plain)
            b = (b + (a and 0xFF)) * 134775813 + 1
            c = step(c, b ushr 24)
        }

        private fun decode(value: Int): Int {
            val t = c and 0xFFFF or 2
            val plain = value xor ((t * (t xor 1)) ushr 8 and 0xFF)
            advance(plain)
            return plain
        }

        override fun read(): Int = source.read().let { if (it < 0) it else decode(it) }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val n = source.read(buffer, offset, length)
            for (i in offset until offset + n) buffer[i] = decode(buffer[i].toInt() and 0xFF).toByte()
            return n
        }

        override fun close() = source.close()

        companion object {
            private val TABLE = IntArray(256) { i ->
                var r = i
                repeat(8) { r = if (r and 1 != 0) (r ushr 1) xor 0xEDB88320.toInt() else r ushr 1 }
                r
            }

            /** Null when the last byte of the header does not match. An entry whose checksum follows it has only the time there. */
            fun open(source: InputStream, secret: ByteArray, check: Int?): InputStream? {
                val stream = CryptoStream(source, secret)
                var last = 0
                repeat(12) { last = stream.read() }
                if (last < 0) throw EOFException()
                return stream.takeIf { check == null || last == check }
            }
        }
    }

    /** WinZip AES: counter mode with a little-endian counter, and a code over the encrypted bytes at the end. */
    private class AesStream(private val source: InputStream, private var left: Long, key: ByteArray, authentication: ByteArray) : InputStream() {
        private val cipher = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }
        private val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(authentication, "HmacSHA1")) }
        private val counters = ByteArray(BLOCKS * 16)
        private val pad = ByteArray(BLOCKS * 16)
        private var used = pad.size
        private var counter = 1L

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (left == 0L) return -1
            val n = source.read(buffer, offset, minOf(length.toLong(), left).toInt())
            if (n < 0) throw EOFException()
            mac.update(buffer, offset, n)
            for (i in offset until offset + n) {
                if (used == pad.size) refill()
                buffer[i] = (buffer[i].toInt() xor pad[used++].toInt()).toByte()
            }
            left -= n
            if (left == 0L) {
                val code = mac.doFinal()
                for (i in 0 until CODE) if (source.read() != code[i].toInt() and 0xFF) throw IOException("Checksum mismatch")
            }
            return n
        }

        private fun refill() {
            for (block in 0 until BLOCKS) {
                for (i in 0 until 8) counters[block * 16 + i] = (counter ushr (8 * i)).toByte()
                counter++
            }
            cipher.doFinal(counters, 0, counters.size, pad)
            used = 0
        }

        override fun close() = source.close()

        companion object {
            private const val BLOCKS = 1024
            private const val CODE = 10

            /** Null when the two check bytes say the password is another one. */
            fun open(source: InputStream, size: Long, strength: Int, secret: ByteArray): InputStream? {
                if (strength !in 1..3) throw IOException("Unsupported encryption")
                val length = 8 + strength * 8
                val salt = ByteArray(length / 2)
                val check = ByteArray(2)
                java.io.DataInputStream(source).run { readFully(salt); readFully(check) }
                val derived = derive(secret, salt, length * 2 + 2)
                if (derived[length * 2] != check[0] || derived[length * 2 + 1] != check[1]) return null
                return AesStream(source, size - salt.size - 2 - CODE, derived.copyOf(length), derived.copyOfRange(length, length * 2))
            }

            /** PBKDF2 with HMAC-SHA1 and 1000 rounds, over bytes: the platform's takes characters and picks their encoding. */
            private fun derive(secret: ByteArray, salt: ByteArray, size: Int): ByteArray {
                val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(if (secret.isEmpty()) ByteArray(1) else secret, "HmacSHA1")) }
                val out = ByteArray((size + 19) / 20 * 20)
                for (block in 1..out.size / 20) {
                    mac.update(salt)
                    var u = mac.doFinal(byteArrayOf(0, 0, 0, block.toByte()))
                    val sum = u.copyOf()
                    repeat(999) {
                        u = mac.doFinal(u)
                        for (i in sum.indices) sum[i] = (sum[i].toInt() xor u[i].toInt()).toByte()
                    }
                    sum.copyInto(out, (block - 1) * 20)
                }
                return out.copyOf(size)
            }
        }
    }
}
