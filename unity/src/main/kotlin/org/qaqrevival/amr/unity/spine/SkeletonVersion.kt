package org.qaqrevival.amr.unity.spine

import org.qaqrevival.amr.unity.io.UnityFormatException
import org.qaqrevival.amr.unity.serialized.ByteRegion

/** Some Mods carry a 4.3 editor tag on a game-format skeleton. The binary still
 * has two length-prefixed strings and 3.8 timelines, unlike native 4.x files. */
internal object SkeletonVersion {
    private val gameLayout = Regex("""(?:3\.8|4\.3)(?:\.\d+)?""")
    private val number = Regex("""\d+\.\d+(?:\.\d+)?""")
    private val jsonVersion = Regex(""""skeleton"\s*:\s*\{[^{}]*?"spine"\s*:\s*"(\d+\.\d+(?:\.\d+)?)"""")

    fun supported(version: String) = gameLayout.matches(version)

    private class Header(val version: String, val json: Boolean, val start: Int, val end: Int)

    private fun header(script: ByteRegion): Header? {
        // Read only the prefix of multi-megabyte TextAssets. Latin-1 keeps JSON
        // offsets in bytes even when names before the version contain UTF-8.
        val head = script.bytes.copyOfRange(script.offset, script.offset + minOf(4096, script.size))
        if (head.firstOrNull { it > 32 } == '{'.code.toByte()) {
            val match = jsonVersion.find(String(head, Charsets.ISO_8859_1))?.groups?.get(1) ?: return null
            return Header(match.value, true, match.range.first, match.range.last + 1)
        }
        val input = SkeletonBinary.Input(head)
        return try {
            input.string()
            val start = input.pos
            val version = input.string()?.takeIf(number::matches) ?: return null
            Header(version, false, start, input.pos)
        } catch (_: IllegalStateException) {
            null // An atlas or another TextAsset.
        }
    }

    /** null means the incoming payload can be reused unchanged. */
    fun forGame(script: ByteRegion, original: ByteRegion): ByteArray? {
        val target = header(original) ?: return null
        val source = header(script)
        if (source == null || source.json != target.json)
            throw UnityFormatException("Incompatible Spine format for game version ${target.version}")
        if (source.version == target.version) return null
        if (!supported(target.version) || !supported(source.version))
            throw UnityFormatException("Unsupported Spine conversion ${source.version} -> ${target.version}")

        fun validate(region: ByteRegion) {
            if (source.json) SkeletonJson(null).read(String(region.bytes, region.offset, region.size, Charsets.UTF_8))
            else SkeletonBinary(null).read(region.bytes.copyOfRange(region.offset, region.offset + region.size), requireComplete = true)
        }
        try {
            validate(script)
            if (target.version.startsWith("4.")) validate(original)
        } catch (e: Exception) {
            throw UnityFormatException("Incompatible Spine ${source.version} -> ${target.version}", e)
        }
        // Copy the original version including its binary length prefix. All
        // other bytes (including the Mod's hash and animation keys) stay put.
        val tail = source.start + target.end - target.start
        val result = ByteArray(tail + script.size - source.end)
        script.bytes.copyInto(result, 0, script.offset, script.offset + source.start)
        original.bytes.copyInto(result, source.start, original.offset + target.start, original.offset + target.end)
        script.bytes.copyInto(result, tail, script.offset + source.end, script.offset + script.size)
        return result
    }
}
