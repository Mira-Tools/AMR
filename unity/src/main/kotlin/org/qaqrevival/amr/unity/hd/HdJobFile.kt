package org.qaqrevival.amr.unity.hd

import org.qaqrevival.amr.unity.assets.TextureData
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/** A job on its way to the process that computes it: the stored textures as they are, a few megabytes. */
object HdJobFile {
    private const val MAGIC = 0x414D524A

    fun write(file: File, job: HdJob) {
        file.parentFile?.mkdirs()
        DataOutputStream(file.outputStream().buffered()).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(job.width)
            out.writeInt(job.height)
            out.writeBoolean(job.premultiplied)
            out.writeBoolean(job.split)
            out.writeInt(job.regions.size)
            job.regions.forEach(out::writeInt)
            for (texture in listOf(job.color, job.mask)) {
                out.writeInt(texture?.width ?: 0)
                texture ?: continue
                out.writeInt(texture.height)
                out.writeInt(texture.format)
                val size = checkNotNull(texture.mipSize)
                out.writeInt(size)
                out.write(texture.region.bytes, texture.region.offset, size)
            }
        }
    }

    fun read(file: File): HdJob = DataInputStream(file.inputStream().buffered()).use { input ->
        if (input.readInt() != MAGIC) throw java.io.IOException("Not a page to enlarge")
        val width = input.readInt()
        val height = input.readInt()
        val premultiplied = input.readBoolean()
        val split = input.readBoolean()
        val count = input.readInt()
        if (count < 0 || count > file.length() / 4) throw java.io.IOException("Damaged page")
        val regions = IntArray(count) { input.readInt() }
        fun texture(): TextureData? {
            val w = input.readInt()
            if (w == 0) return null
            val h = input.readInt()
            val format = input.readInt()
            val size = input.readInt()
            if (size < 0 || size > file.length()) throw java.io.IOException("Damaged page")
            return TextureData(0, "", w, h, format, ByteArray(size).also(input::readFully))
        }
        HdJob(checkNotNull(texture()), texture(), premultiplied, split, width, height, regions)
    }
}
