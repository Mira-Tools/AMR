package org.qaqrevival.amr.library

/**
 * An archive put behind a picture, a video or a program so that it can be posted where archives
 * are not allowed. The front part is walked by its own structure, which tells where it ends.
 */
internal object DisguisedArchive {
    /** Mira's mark between a video and a ZIP combined with [KEY]; the 7z inside opens with [PASSWORD]. */
    private val MARK = "QAQM0002".toByteArray()
    private val KEY = byteArrayOf(-91, -93, 127, -47, -114, 66, -71, 106, -16, 29, 83, -56, 116, 43, -26, -111)
    const val PASSWORD = "qsl"

    private const val BLOCK = 1 shl 20

    /** The archive in [input], or null. With [thorough] a file nothing is known about is searched as a whole. */
    fun find(input: ArchiveInput, thorough: Boolean): ArchiveInput? {
        if (input.volumes != 1 || input.size < 64) return null
        val head = input.bytes(0, 16)
        val end = when {
            starts(head, 0, 0x89, 'P'.code, 'N'.code, 'G'.code) -> png(input)
            starts(head, 0, 0xFF, 0xD8, 0xFF) -> jpeg(input)
            starts(head, 4, 'f'.code, 't'.code, 'y'.code, 'p'.code) -> mp4(input)
            starts(head, 0, 'R'.code, 'I'.code, 'F'.code, 'F'.code) -> number(head, 4, false) + 8
            else -> if (thorough) 0 else return null
        }
        if (end in 1 until input.size - 16) archiveAt(input, end)?.let { return it }
        // Whatever stands between the two, or a front part that does not follow its format.
        if (!thorough) return null
        return search(input, end.coerceIn(0, input.size))
    }

    private fun starts(data: ByteArray, at: Int, vararg expected: Int): Boolean =
        data.size >= at + expected.size && expected.indices.all { data[at + it].toInt() and 0xFF == expected[it] }

    private fun number(data: ByteArray, at: Int, big: Boolean): Long {
        var value = 0L
        for (i in 0 until 4) value = value shl 8 or (data[at + if (big) i else 3 - i].toLong() and 0xFF)
        return value
    }

    private fun archiveAt(input: ArchiveInput, offset: Long): ArchiveInput? {
        val head = input.bytes(offset, 16)
        if (head.size >= MARK.size && MARK.indices.all { head[it] == MARK[it] }) return input.tail(offset + MARK.size, KEY)
        return when (ArchiveExtractor.typeOf(head)) {
            // Some tools correct the offsets in the directory for what stands in front.
            ArchiveType.ZIP -> if (ZipDirectory.end(input)?.absolute == true) input.taken(ArchiveType.ZIP) else input.tail(offset)
            ArchiveType.SEVEN_ZIP, ArchiveType.RAR -> input.tail(offset)
            else -> null
        }
    }

    private fun png(input: ArchiveInput): Long {
        var at = 8L
        while (at + 12 <= input.size) {
            val chunk = input.bytes(at, 8)
            val next = at + 12 + number(chunk, 0, true)
            if (starts(chunk, 4, 'I'.code, 'E'.code, 'N'.code, 'D'.code)) return next
            at = next
        }
        return 0
    }

    /** Boxes one after another; a signature in place of a box is where the video ends. */
    private fun mp4(input: ArchiveInput): Long {
        var at = 0L
        while (at + 8 <= input.size) {
            val box = input.bytes(at, 16)
            if (at > 0 && archiveAt(input, at) != null) return at
            var size = number(box, 0, true)
            if (size == 1L && box.size == 16) size = number(box, 8, true) shl 32 or number(box, 12, true)
            if (size < 8 || (4..7).any { box[it] !in 32..126 && box[it].toInt() and 0xFF != 0xA9 }) return at
            at += size
        }
        return if (at < input.size) at else 0
    }

    /** Segments up to a scan, then coded data in which 0xFF is only followed by 0 or a restart mark. */
    private fun jpeg(input: ArchiveInput): Long {
        var at = 2L
        while (at + 4 <= input.size) {
            val mark = input.bytes(at, 4)
            if (mark[0].toInt() and 0xFF != 0xFF) return 0
            val kind = mark[1].toInt() and 0xFF
            if (kind == 0xD9) return at + 2
            if (kind == 0xFF) { at++; continue }
            at += 2 + ((mark[2].toInt() and 0xFF) shl 8 or (mark[3].toInt() and 0xFF))
            if (kind != 0xDA) continue
            scan@ while (true) {
                val data = input.bytes(at, BLOCK)
                if (data.size < 2) return 0
                for (i in 0 until data.size - 1) {
                    if (data[i] != (-1).toByte()) continue
                    val next = data[i + 1].toInt() and 0xFF
                    if (next != 0 && next !in 0xD0..0xD7 && next != 0xFF) {
                        at += i
                        break@scan
                    }
                }
                at += data.size - 1
            }
        }
        return 0
    }

    /** The first signature from [start] on that the rest of the file bears out. */
    private fun search(input: ArchiveInput, start: Long): ArchiveInput? {
        var at = start
        while (at < input.size) {
            val data = input.bytes(at, BLOCK)
            for (i in 0 until data.size - 7) {
                val hit = when (data[i]) {
                    'P'.code.toByte() -> starts(data, i, 'P'.code, 'K'.code, 3, 4)
                    '7'.code.toByte() -> starts(data, i, '7'.code, 'z'.code, 0xBC, 0xAF, 0x27, 0x1C)
                    'R'.code.toByte() -> starts(data, i, 'R'.code, 'a'.code, 'r'.code, '!'.code, 0x1A, 7)
                    'Q'.code.toByte() -> MARK.indices.all { data.getOrNull(i + it) == MARK[it] }
                    else -> false
                }
                if (hit) archiveAt(input, at + i)?.takeIf(::plausible)?.let { return it }
            }
            if (data.size < BLOCK) return null
            at += data.size - 7
        }
        return null
    }

    /** Four matching bytes also turn up by chance in a large video. */
    private fun plausible(archive: ArchiveInput): Boolean {
        if (archive.type == ArchiveType.ZIP) return ZipDirectory.end(archive) != null
        val head = archive.bytes(0, 32)
        if (head.size < 32) return false
        return when (archive.type) {
            ArchiveType.SEVEN_ZIP -> {
                fun long(at: Int) = number(head, at, false) or (number(head, at + 4, false) shl 32)
                val offset = long(12)
                val length = long(20)
                offset >= 0 && length > 0 && offset <= archive.size - 32 && length <= archive.size - 32 - offset
            }
            else -> true
        }
    }
}
