package org.qaqrevival.amr.unity

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.qaqrevival.amr.unity.assets.BundleContents
import org.qaqrevival.amr.unity.assets.ClassId
import org.qaqrevival.amr.unity.assets.ParsedObject
import org.qaqrevival.amr.unity.audio.AudioDecoder
import org.qaqrevival.amr.unity.audio.Fsb5
import org.qaqrevival.amr.unity.audio.SoundFile
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.io.FormatReason
import org.qaqrevival.amr.unity.io.UnityFormatException
import org.qaqrevival.amr.unity.merge.BundleMerger
import org.qaqrevival.amr.unity.merge.MergeLayer
import org.qaqrevival.amr.unity.merge.SoundPatch
import org.qaqrevival.amr.unity.serialized.SerializedFile
import org.qaqrevival.amr.unity.serialized.int
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class SoundPatchTest {
    /** A sine for each channel. [bits] 32 is floating point. */
    private fun wav(bits: Int, rate: Int, channels: Int, frames: Int, extensible: Boolean = false): ByteArray {
        val align = channels * bits / 8
        val format = if (extensible) 40 else 16
        val out = ByteBuffer.allocate(12 + 8 + format + 8 + 6 + 8 + frames * align).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray()).putInt(out.capacity() - 8).put("WAVEfmt ".toByteArray()).putInt(format)
        out.putShort((if (extensible) 0xFFFE else if (bits == 32) 3 else 1).toShort()).putShort(channels.toShort()).putInt(rate).putInt(rate * align)
        out.putShort(align.toShort()).putShort(bits.toShort())
        if (extensible) out.putShort(22).putShort(bits.toShort()).putInt(3).putShort((if (bits == 32) 3 else 1).toShort()).put(ByteArray(14))
        // A chunk of odd length is followed by a byte that belongs to nothing.
        out.put("LIST".toByteArray()).putInt(5).put(ByteArray(6))
        out.put("data".toByteArray()).putInt(frames * align)
        for (i in 0 until frames) for (c in 0 until channels) {
            val value = sin(i * 440 * 2 * PI / rate) * 0.5 / (c + 1)
            when (bits) {
                8 -> out.put((value * 127 + 128).toInt().toByte())
                16 -> out.putShort((value * 32767).toInt().toShort())
                24 -> (value * 8388607).toInt().let { v -> out.put(v.toByte()).put((v shr 8).toByte()).put((v shr 16).toByte()) }
                else -> out.putFloat(value.toFloat())
            }
        }
        return out.array().copyOf(out.position())
    }

    @Test fun uncompressedSoundsBecomeBanksOfTheSameSamples() {
        for (bits in listOf(8, 16, 24, 32)) for ((rate, channels) in listOf(32000 to 1, 44100 to 2, 37800 to 2, 48000 to 6)) {
            val sound = SoundFile.read(wav(bits, rate, channels, 4321, extensible = channels > 2))
            assertEquals(listOf(rate, channels, 4321L, 0, 16), listOf(sound.frequency, sound.channels, sound.frames, sound.compression, sound.bits))
            val bank = Fsb5.read(sound.data)
            val sample = bank.samples.single()
            assertEquals(listOf(Fsb5.MODE_PCM16, rate, channels, 4321L), listOf(bank.mode, sample.frequency, sample.channels, sample.sampleCount))
            // Sample headers and data end on 32 bytes, as in the game's own banks.
            assertEquals(0, (60 + ByteBuffer.wrap(sound.data).order(ByteOrder.LITTLE_ENDIAN).getInt(12)) % 32)
            assertEquals(0, sample.data.size % 32)
            val pcm = ByteBuffer.wrap(sample.data).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until 4321) for (c in 0 until channels) {
                val expected = sin(i * 440 * 2 * PI / rate) * 0.5 / (c + 1) * 32767
                assertEquals("$bits bits, frame $i", expected, pcm.getShort((i * channels + c) * 2).toDouble(), if (bits == 8) 520.0 else 2.0)
            }
        }
        assertTrue(SoundFile.read(wav(16, 44100, 1, 44100)).seconds == 1f)
    }

    @Test fun mpegIsMeasuredFrameByFrame() {
        fun frame(fill: Int) = ByteArray(417) { fill.toByte() }.also { byteArrayOf(-1, -5, -112, 0).copyInto(it) }
        val info = frame(0).also { "Xing".toByteArray().copyInto(it, 36) }
        val tag = "ID3".toByteArray() + byteArrayOf(3, 0, 0, 0, 0, 1, 72) + ByteArray(200)
        val sound = SoundFile.read(tag + info + (1..20).map { frame(it) }.reduce(ByteArray::plus) + "TAG".toByteArray() + ByteArray(125))
        assertEquals(listOf(44100, 2, 20 * 1152, 3), listOf(sound.frequency, sound.channels, sound.frames.toInt(), sound.compression))
        for (bad in listOf("fLaC", "OggS", "RIFFxxxxWAVE")) {
            val e = assertThrows(UnityFormatException::class.java) { SoundFile.read(bad.toByteArray() + ByteArray(80)) }
            assertEquals(FormatReason.SOUND, e.reason)
        }
    }

    /** On a voice bundle of the game under -Pamr.bundles: one clip as WAV, one as Ogg, the rest untouched, through a merge. */
    @Test fun clipsAreReplacedByNameAndSurviveAMerge() {
        val file = System.getProperty("amr.bundles")?.let { File(it, "audio/sound_beta_2") }
            ?.walk()?.firstOrNull { it.extension == "ab" && it.length() in 200_000..6_000_000 && SoundPatch.clips(BundleFile.read(it)).size > 2 }
        assumeTrue("set -Pamr.bundles", file != null)
        fun base() = BundleFile.read(file!!)
        val before = SoundPatch.clips(base())
        val names = before.keys.toList()
        val decoder = AudioDecoder { File("../app/src/main/assets").listFiles()!!.first { it.name.startsWith("vorbis") }.inputStream() }
        val ogg = decoder.decode(before.getValue(names[1]))!!
        assertEquals("ogg", ogg.extension)
        val sample = Fsb5.read(before.getValue(names[1])).samples.single()
        val vorbis = SoundFile.read(ogg.bytes)
        assertEquals(listOf(sample.frequency, sample.channels, sample.sampleCount), listOf(vorbis.frequency, vorbis.channels, vorbis.frames))

        val sounds = mapOf(names[0] to SoundFile.read(wav(24, 32000, 1, 64000)), names[1] to vorbis, "not_there" to vorbis)
        val (bytes, taken) = SoundPatch.apply(base(), sounds)!!
        assertEquals(setOf(names[0], names[1]), taken)
        val delta = BundleMerger.delta(base(), BundleFile.read(bytes))
        assertEquals(2, delta.replaced)
        assertEquals(0, delta.added)
        val merged = BundleMerger.merge(base(), listOf(MergeLayer("m", BundleFile.read(bytes), delta.delta))).bytes!!
        for (result in listOf(bytes, merged)) {
            val after = SoundPatch.clips(BundleFile.read(result))
            assertEquals(names, after.keys.toList())
            assertArrayEquals(sounds.getValue(names[0]).data, after.getValue(names[0]))
            assertArrayEquals(ogg.bytes, after.getValue(names[1]))
            for (name in names.drop(2)) assertArrayEquals(name, before.getValue(name), after.getValue(name))
            val contents = BundleContents.read(BundleFile.read(result))
            val entry = contents.sounds.single { it.name.equals(names[0], true) }
            assertEquals(listOf(2f, 1, 32000), listOf(entry.seconds, entry.channels, entry.frequency))
            assertEquals("wav", decoder.decode(contents.audioData(entry.ref)!!)!!.extension)
        }
        val sf = SerializedFile.view(BundleFile.read(merged).serializedNodes.single().data)
        val formats = sf.objects.filter { it.classId == ClassId.AUDIO_CLIP }.map { ParsedObject(sf, it) }.associate { it.name.lowercase() to it.value.int("m_CompressionFormat") }
        assertEquals(0, formats[names[0]])
        assertEquals(1, formats[names[1]])
    }
}
