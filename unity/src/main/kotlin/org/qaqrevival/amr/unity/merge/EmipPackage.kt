package org.qaqrevival.amr.unity.merge

import org.qaqrevival.amr.unity.assets.ClassId
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.io.FormatReason
import org.qaqrevival.amr.unity.io.UnityFormatException
import java.io.File
import java.io.RandomAccessFile

/**
 * An installer package of UABE and UABEA (`.emip`): objects to put into files of the game, by path
 * id. The layout follows UABEA's `Emip.cs` (MIT). Packages that carry a class database are refused.
 */
class EmipPackage private constructor(private val file: File, val name: String, val author: String, val description: String, val targets: List<Target>) {
    class Replacement internal constructor(val pathId: Long, val classId: Int, internal val offset: Long, internal val size: Int)
    /** @param path as it was on the maker's computer. */
    class Target(val path: String, val replacements: List<Replacement>)

    /** The game's bundle with the objects [target] replaces; null when it has nothing for it. */
    fun apply(base: BundleFile, target: Target): ByteArray? {
        val patch = BundlePatch(base)
        RandomAccessFile(file, "r").use { input ->
            for (item in target.replacements) {
                val bytes = ByteArray(item.size)
                input.seek(item.offset)
                input.readFully(bytes)
                val info = patch.file.objectByPathId(item.pathId)
                    ?: throw UnityFormatException("No object ${item.pathId} in the game's file", reason = FormatReason.INCOMPATIBLE)
                if (info.classId != item.classId && item.classId >= 0)
                    throw UnityFormatException("Object ${item.pathId} is a ${ClassId.name(info.classId)}", reason = FormatReason.INCOMPATIBLE)
                patch.replace(info, bytes)
            }
        }
        return if (patch.changed.isEmpty()) null else patch.build()
    }

    /** Little-endian fields read one by one; the payloads are passed over. */
    private class Reader(private val input: RandomAccessFile) {
        val position: Long get() = input.filePointer
        fun skip(count: Long) {
            if (count < 0 || count > input.length() - input.filePointer) damaged()
            input.seek(input.filePointer + count)
        }

        private fun number(bytes: Int): Long {
            var value = 0L
            for (i in 0 until bytes) value = value or (input.readUnsignedByte().toLong() shl (8 * i))
            return value
        }

        fun u8() = number(1).toInt()
        fun u16() = number(2).toInt()
        fun i32() = number(4).toInt()
        fun i64() = number(8)
        fun flag() = u8() != 0
        fun text(): String = ByteArray(u16()).also(input::readFully).toString(Charsets.UTF_8)
        fun count(value: Long): Int = if (value in 0..1_000_000) value.toInt() else damaged()
        fun damaged(): Nothing = throw UnityFormatException("Damaged emip package")
    }

    companion object {
        fun isPackage(head: ByteArray) = head.size >= 4 && String(head, 0, 4, Charsets.ISO_8859_1) == "EMIP"

        fun read(file: File): EmipPackage = RandomAccessFile(file, "r").use { input ->
            val head = ByteArray(4).also(input::readFully)
            if (!isPackage(head)) throw UnityFormatException("Not an emip package")
            val r = Reader(input)
            fun unsupported(what: String): Nothing = throw UnityFormatException("Unsupported emip package: $what", reason = FormatReason.INCOMPATIBLE)
            val database = r.flag()
            val name = r.text()
            val author = r.text()
            val description = r.text()
            if (database) unsupported("class database")

            fun asset(kind: Int, out: MutableList<Replacement>) {
                r.u8()
                r.i32()
                val pathId = r.i64()
                val classId = r.i32()
                r.u16()
                r.skip(r.count(r.i32().toLong()) * 12L)
                when (kind) {
                    0 -> Unit // Removes an object. What the game loads stays where it is.
                    2 -> {
                        if (r.flag()) unsupported("unknown flag")
                        if (r.flag()) r.skip(16)
                        if (r.flag()) r.skip(16)
                        if (r.flag()) unsupported("class database")
                        val size = r.i64()
                        if (size !in 0..Int.MAX_VALUE.toLong()) r.damaged()
                        out += Replacement(pathId, classId, r.position, size.toInt())
                        r.skip(size)
                    }
                    else -> unsupported("replacer $kind")
                }
            }
            val targets = List(r.count(r.i32().toLong())) {
                r.flag()
                val path = r.text()
                val replacements = ArrayList<Replacement>()
                repeat(r.count(r.i32().toLong())) {
                    val kind = r.u16()
                    when (r.u8()) {
                        0 -> {
                            r.text()
                            r.text()
                            r.flag()
                            val count = r.count(r.i64())
                            if (kind != 4) unsupported("bundle replacer $kind")
                            repeat(count) {
                                val inner = r.u16()
                                if (r.u8() != 1) r.damaged()
                                asset(inner, replacements)
                            }
                        }
                        1 -> asset(kind, replacements)
                        else -> r.damaged()
                    }
                }
                Target(path, replacements)
            }
            EmipPackage(file, name, author, description, targets)
        }
    }
}
