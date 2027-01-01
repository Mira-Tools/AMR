package org.qaqrevival.amr.unity.audio

import org.qaqrevival.amr.unity.io.FormatReason
import org.qaqrevival.amr.unity.io.UnityFormatException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A recording as an AudioClip can hold it. The game's player opens a clip as an FMOD bank first
 * and by its own signature when it is none, so Ogg Vorbis, MPEG and WAV files work as they are.
 *
 * @param compression Unity's `AudioCompressionFormat`: 0 PCM, 1 Vorbis, 3 MP3.
 */
class SoundFile private constructor(
    val data: ByteArray, val channels: Int, val frequency: Int, val bits: Int, val frames: Long, val compression: Int,
) {
    val seconds: Float get() = (frames.toDouble() / frequency).toFloat()

    companion object {
        val EXTENSIONS = setOf("wav", "ogg", "mp3", "fsb")

        fun read(bytes: ByteArray): SoundFile = when {
            starts(bytes, 0, "FSB5") -> bank(bytes)
            starts(bytes, 0, "RIFF") && starts(bytes, 8, "WAVE") -> wav(bytes)
            starts(bytes, 0, "OggS") -> ogg(bytes)
            starts(bytes, 0, "ID3") || bytes.size > 4 && frame(bytes, 0) != null -> mpeg(bytes)
            else -> throw unsupported("Unknown sound format")
        }.also { if (it.frames <= 0 || it.channels !in 1..8 || it.frequency !in 1000..192_000) throw unsupported("Empty or unusual sound") }

        private fun unsupported(message: String) = UnityFormatException(message, reason = FormatReason.SOUND)
        private fun starts(bytes: ByteArray, at: Int, text: String) = bytes.size >= at + text.length && text.indices.all { bytes[at + it] == text[it].code.toByte() }
        private fun u16(bytes: ByteArray, at: Int) = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)
        private fun i32(bytes: ByteArray, at: Int) = u16(bytes, at) or (u16(bytes, at + 2) shl 16)

        private fun bank(bytes: ByteArray): SoundFile {
            val bank = Fsb5.read(bytes)
            val sample = bank.samples.firstOrNull() ?: throw unsupported("Empty bank")
            val compression = when (bank.mode) { Fsb5.MODE_VORBIS -> 1; Fsb5.MODE_MPEG -> 3; else -> 0 }
            return SoundFile(bytes, sample.channels, sample.frequency, 16, sample.sampleCount, compression)
        }

        /** Uncompressed samples become 16-bit ones in a bank, which is what Unity writes; other codecs stay in their file. */
        private fun wav(bytes: ByteArray): SoundFile {
            var at = 12
            var format = -1
            var known = -1L
            while (at + 8 <= bytes.size) {
                val size = i32(bytes, at + 4).toLong() and 0xFFFFFFFFL
                val body = at + 8
                // Recorders that stop early leave the size of the last chunk open.
                val length = minOf(size, (bytes.size - body).toLong()).toInt()
                when {
                    starts(bytes, at, "fmt ") && length >= 16 -> format = body
                    starts(bytes, at, "fact") && length >= 4 -> known = i32(bytes, body).toLong() and 0xFFFFFFFFL
                    starts(bytes, at, "data") -> {
                        if (format < 0) throw unsupported("WAV without a format")
                        val channels = u16(bytes, format + 2)
                        val frequency = i32(bytes, format + 4)
                        val bits = u16(bytes, format + 14)
                        val tag = u16(bytes, format).let { if (it == 0xFFFE && body > format + 26) u16(bytes, format + 24) else it }
                        if (channels == 0) throw unsupported("WAV without channels")
                        if (tag == 1 && bits in setOf(8, 16, 24, 32) || tag == 3 && bits in setOf(32, 64)) {
                            val pcm = pcm16(bytes, body, length / (channels * bits / 8) * channels, bits, tag == 3)
                            val frames = (pcm.size / 2 / channels).toLong()
                            return SoundFile(Fsb5Writer.pcm16(pcm, frequency, channels), channels, frequency, 16, frames, 0)
                        }
                        val rate = i32(bytes, format + 8)
                        val frames = if (known > 0) known else if (rate > 0) length.toLong() * frequency / rate else 0
                        return SoundFile(bytes, channels, frequency, 16, frames, 0)
                    }
                }
                at = body + length + (length and 1)
            }
            throw unsupported("WAV without samples")
        }

        private fun pcm16(bytes: ByteArray, at: Int, count: Int, bits: Int, float: Boolean): ByteArray {
            if (bits == 16) return bytes.copyOfRange(at, at + count * 2)
            val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val output = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until count) output.putShort(when {
                bits == 8 -> ((bytes[at + i].toInt() and 0xFF) - 128) shl 8
                bits == 24 -> (bytes[at + i * 3 + 1].toInt() and 0xFF) or (bytes[at + i * 3 + 2].toInt() shl 8)
                float && bits == 32 -> Math.round(input.getFloat(at + i * 4).coerceIn(-1f, 1f) * 32767f)
                float -> Math.round(input.getDouble(at + i * 8).coerceIn(-1.0, 1.0) * 32767.0).toInt()
                else -> input.getInt(at + i * 4) shr 16
            }.toShort())
            return output.array()
        }

        /** The identification header is the first packet; the position on the last page is the length. */
        private fun ogg(bytes: ByteArray): SoundFile {
            val body = 27 + (bytes.getOrElse(26) { 0 }.toInt() and 0xFF)
            if (bytes.size < body + 30 || bytes[body].toInt() != 1 || !starts(bytes, body + 1, "vorbis")) throw unsupported("Not Ogg Vorbis")
            val channels = bytes[body + 11].toInt() and 0xFF
            val frequency = i32(bytes, body + 12)
            val serial = i32(bytes, 14)
            var at = bytes.size - 27
            while (at > 0) {
                if (bytes[at] == 'O'.code.toByte() && starts(bytes, at, "OggS") && i32(bytes, at + 14) == serial) {
                    val position = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getLong(at + 6)
                    if (position > 0) return SoundFile(bytes, channels, frequency, 16, position, 1)
                }
                at--
            }
            throw unsupported("Ogg stream without an end")
        }

        private class Frame(val size: Int, val samples: Int, val frequency: Int, val channels: Int, val side: Int)

        private val RATES = intArrayOf(44100, 48000, 32000)
        private val BITS_1 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
        private val BITS_2 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)

        /** A layer III frame header at [at]; null when there is none. */
        private fun frame(bytes: ByteArray, at: Int): Frame? {
            if (at + 4 > bytes.size || bytes[at].toInt() and 0xFF != 0xFF) return null
            val b = bytes[at + 1].toInt() and 0xFF
            val c = bytes[at + 2].toInt() and 0xFF
            val version = b shr 3 and 3
            if (b and 0xE0 != 0xE0 || version == 1 || b shr 1 and 3 != 1) return null
            val rate = (if (version == 3) BITS_1 else BITS_2).getOrNull(c shr 4)?.takeIf { it > 0 } ?: return null
            val frequency = (RATES.getOrNull(c shr 2 and 3) ?: return null) shr when (version) { 3 -> 0; 2 -> 1; else -> 2 }
            val samples = if (version == 3) 1152 else 576
            val mono = bytes[at + 3].toInt() and 0xC0 == 0xC0
            val side = if (version == 3) (if (mono) 17 else 32) else if (mono) 9 else 17
            return Frame(samples / 8 * rate * 1000 / frequency + (c shr 1 and 1), samples, frequency, if (mono) 1 else 2, side)
        }

        private fun mpeg(bytes: ByteArray): SoundFile {
            var at = 0
            if (starts(bytes, 0, "ID3") && bytes.size > 10) {
                at = 10 + (6..9).fold(0) { size, i -> size shl 7 or (bytes[i].toInt() and 0x7F) }
            }
            // Two frames in a row, so that a stray byte is not taken for the first.
            while (at < bytes.size - 4) {
                val frame = frame(bytes, at)
                if (frame != null && (at + frame.size >= bytes.size || frame(bytes, at + frame.size) != null)) break
                at++
            }
            val first = frame(bytes, at) ?: throw unsupported("No MPEG frames")
            var frames = 0L
            val info = at + 4 + first.side
            // The first frame of most encoders holds no sound but the number of frames.
            val tagged = starts(bytes, info, "Xing") || starts(bytes, info, "Info")
            var next = if (tagged) at + first.size else at
            while (true) {
                val frame = frame(bytes, next) ?: break
                frames += frame.samples
                next += frame.size
            }
            return SoundFile(bytes, first.channels, first.frequency, 16, frames, 3)
        }
    }
}

/** Writes FMOD sample banks of one uncompressed sound, laid out as the banks in the game's own files are. */
object Fsb5Writer {
    private val FREQUENCIES = mapOf(8000 to 1, 11000 to 2, 11025 to 3, 16000 to 4, 22050 to 5, 24000 to 6, 32000 to 7, 44100 to 8, 48000 to 9)
    private const val HEADER = 60
    private const val ALIGNMENT = 32

    /** @param pcm interleaved 16-bit little-endian samples. */
    fun pcm16(pcm: ByteArray, frequency: Int, channels: Int): ByteArray {
        val frames = (pcm.size / 2 / channels).toLong()
        require(channels in 1..255 && frames in 1 until (1L shl 30))
        // What the packed sample header has no room for follows it in chunks.
        val chunks = buildList {
            if (channels > 2) add(1 to byteArrayOf(channels.toByte()))
            if (frequency !in FREQUENCIES) add(2 to ByteArray(4) { (frequency ushr (8 * it)).toByte() })
        }
        fun padded(size: Int) = (size + ALIGNMENT - 1) / ALIGNMENT * ALIGNMENT
        val samples = padded(HEADER + 8 + chunks.sumOf { 4 + it.second.size }) - HEADER
        val size = padded(pcm.size)
        val out = ByteBuffer.allocate(HEADER + samples + size).order(ByteOrder.LITTLE_ENDIAN)
        out.put("FSB5".toByteArray())
        for (value in intArrayOf(1, 1, samples, 0, size, Fsb5.MODE_PCM16, 1, 0)) out.putInt(value)
        out.put(java.security.MessageDigest.getInstance("MD5").digest(pcm)).putLong(0)
        val rate = (FREQUENCIES[frequency] ?: FREQUENCIES.getValue(44100)).toLong()
        out.putLong((if (chunks.isEmpty()) 0L else 1L) or (rate shl 1) or ((if (channels == 2) 1L else 0L) shl 5) or (frames shl 34))
        chunks.forEachIndexed { i, (type, body) ->
            out.putInt((if (i < chunks.lastIndex) 1 else 0) or (body.size shl 1) or (type shl 25)).put(body)
        }
        out.position(HEADER + samples)
        out.put(pcm)
        return out.array()
    }
}
