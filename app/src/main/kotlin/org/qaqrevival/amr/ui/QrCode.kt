package org.qaqrevival.amr.ui

/**
 * A QR code of a short text, in byte mode with medium error correction, as ISO/IEC 18004 has it.
 * Versions 1 to 6 are enough for an address (106 bytes).
 */
class QrCode private constructor(val size: Int, private val dark: BooleanArray) {
    operator fun get(x: Int, y: Int): Boolean = dark[y * size + x]

    companion object {
        /** Error correction bytes per block, and the data bytes of every block, by version at level M. */
        private val ecc = intArrayOf(10, 16, 26, 18, 24, 16)
        private val blocks = arrayOf(intArrayOf(16), intArrayOf(28), intArrayOf(44), intArrayOf(32, 32), intArrayOf(43, 43), IntArray(4) { 27 })

        fun of(text: String): QrCode {
            val data = text.toByteArray(Charsets.UTF_8)
            val version = (1..blocks.size).firstOrNull { data.size + 2 <= blocks[it - 1].sum() }
            requireNotNull(version) { "Too long for a code" }
            return Builder(version).build(codewords(version, data))
        }

        private fun codewords(version: Int, data: ByteArray): ByteArray {
            val plan = blocks[version - 1]
            val capacity = plan.sum()
            val bits = java.util.BitSet()
            var length = 0
            fun put(value: Int, count: Int) { for (i in count - 1 downTo 0) bits.set(length++, value ushr i and 1 == 1) }
            put(4, 4)
            put(data.size, 8)
            for (b in data) put(b.toInt() and 255, 8)
            length = minOf(length + 4, capacity * 8)
            length = (length + 7) / 8 * 8
            var pad = 0xEC
            while (length < capacity * 8) { put(pad, 8); pad = pad xor (0xEC xor 0x11) }
            val all = ByteArray(capacity) { i -> (0..7).fold(0) { byte, bit -> byte shl 1 or (if (bits[i * 8 + bit]) 1 else 0) }.toByte() }
            val count = ecc[version - 1]
            val generator = generator(count)
            var at = 0
            val parts = plan.map { size -> all.copyOfRange(at, at + size).also { at += size } }
            val checks = parts.map { remainder(it, generator) }
            val out = java.io.ByteArrayOutputStream()
            for (i in 0 until plan.max()) for (part in parts) if (i < part.size) out.write(part[i].toInt())
            for (i in 0 until count) for (check in checks) out.write(check[i].toInt())
            return out.toByteArray()
        }

        private fun times(a: Int, b: Int): Int {
            var z = 0
            for (i in 7 downTo 0) z = (z shl 1) xor ((z ushr 7) * 0x11D) xor ((b ushr i and 1) * a)
            return z
        }

        private fun generator(degree: Int): IntArray {
            val result = IntArray(degree).also { it[degree - 1] = 1 }
            var root = 1
            repeat(degree) {
                for (j in result.indices) {
                    result[j] = times(result[j], root)
                    if (j + 1 < result.size) result[j] = result[j] xor result[j + 1]
                }
                root = times(root, 2)
            }
            return result
        }

        private fun remainder(data: ByteArray, generator: IntArray): ByteArray {
            val result = IntArray(generator.size)
            for (b in data) {
                val factor = (b.toInt() and 255) xor result[0]
                System.arraycopy(result, 1, result, 0, result.size - 1)
                result[result.size - 1] = 0
                for (i in result.indices) result[i] = result[i] xor times(generator[i], factor)
            }
            return ByteArray(result.size) { result[it].toByte() }
        }
    }

    private class Builder(version: Int) {
        private val size = version * 4 + 17
        private val dark = BooleanArray(size * size)
        private val fixed = BooleanArray(size * size)
        private val aligned = version > 1

        private fun set(x: Int, y: Int, value: Boolean) {
            dark[y * size + x] = value
            fixed[y * size + x] = true
        }

        fun build(data: ByteArray): QrCode {
            for (i in 0 until size) { set(6, i, i % 2 == 0); set(i, 6, i % 2 == 0) }
            for ((x, y) in listOf(3 to 3, size - 4 to 3, 3 to size - 4)) for (dy in -4..4) for (dx in -4..4) {
                val far = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                if (x + dx in 0 until size && y + dy in 0 until size) set(x + dx, y + dy, far != 2 && far != 4)
            }
            // Up to version 6 there is one alignment mark, by the corner without a large one.
            if (aligned) for (dy in -2..2) for (dx in -2..2) set(size - 7 + dx, size - 7 + dy, maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1)
            format(0)
            place(data)
            val best = (0..7).minBy { mask -> flip(mask); format(mask); penalty().also { flip(mask) } }
            flip(best)
            format(best)
            return QrCode(size, dark)
        }

        private fun format(mask: Int) {
            // Level M is 00 in the format bits.
            var rest = mask
            repeat(10) { rest = (rest shl 1) xor ((rest ushr 9) * 0x537) }
            val bits = (mask shl 10 or rest) xor 0x5412
            fun bit(i: Int) = bits ushr i and 1 == 1
            for (i in 0..5) set(8, i, bit(i))
            set(8, 7, bit(6)); set(8, 8, bit(7)); set(7, 8, bit(8))
            for (i in 9..14) set(14 - i, 8, bit(i))
            for (i in 0..7) set(size - 1 - i, 8, bit(i))
            for (i in 8..14) set(8, size - 15 + i, bit(i))
            set(8, size - 8, true)
        }

        private fun place(data: ByteArray) {
            var i = 0
            var right = size - 1
            while (right >= 1) {
                if (right == 6) right = 5
                for (step in 0 until size) for (j in 0..1) {
                    val x = right - j
                    val y = if ((right + 1) and 2 == 0) size - 1 - step else step
                    if (!fixed[y * size + x] && i < data.size * 8) {
                        dark[y * size + x] = data[i ushr 3].toInt() ushr (7 - (i and 7)) and 1 == 1
                        i++
                    }
                }
                right -= 2
            }
        }

        private fun flip(mask: Int) {
            for (y in 0 until size) for (x in 0 until size) if (!fixed[y * size + x]) {
                val on = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> (x / 3 + y / 2) % 2 == 0
                    5 -> x * y % 2 + x * y % 3 == 0
                    6 -> (x * y % 2 + x * y % 3) % 2 == 0
                    else -> ((x + y) % 2 + x * y % 3) % 2 == 0
                }
                if (on) dark[y * size + x] = !dark[y * size + x]
            }
        }

        private fun penalty(): Int {
            var score = 0
            for (across in listOf(true, false)) for (a in 0 until size) {
                val line = BooleanArray(size) { b -> if (across) dark[a * size + b] else dark[b * size + a] }
                var run = 1
                for (b in 1..size) {
                    if (b < size && line[b] == line[b - 1]) { run++; continue }
                    if (run >= 5) score += run - 2
                    run = 1
                }
                // The shape of a corner mark with light on one side of it.
                for (b in 0..size - 7) {
                    val mark = line[b] && !line[b + 1] && line[b + 2] && line[b + 3] && line[b + 4] && !line[b + 5] && line[b + 6]
                    if (!mark) continue
                    if ((1..4).all { b - it < 0 || !line[b - it] } || (7..10).all { b + it >= size || !line[b + it] }) score += 40
                }
            }
            for (y in 0 until size - 1) for (x in 0 until size - 1) {
                val c = dark[y * size + x]
                if (c == dark[y * size + x + 1] && c == dark[(y + 1) * size + x] && c == dark[(y + 1) * size + x + 1]) score += 3
            }
            val share = dark.count { it } * 100 / dark.size
            return score + kotlin.math.abs(share - 50) / 5 * 10
        }
    }
}
