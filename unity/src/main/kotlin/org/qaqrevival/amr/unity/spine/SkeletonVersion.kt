package org.qaqrevival.amr.unity.spine

import org.qaqrevival.amr.unity.io.FormatReason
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
        if (source == null)
            throw UnityFormatException("Incompatible Spine format for game version ${target.version}", reason = FormatReason.SPINE)
        if (source.version == target.version) return null
        if (!supported(target.version) || !supported(source.version))
            throw UnityFormatException("Unsupported Spine conversion ${source.version} -> ${target.version}", reason = FormatReason.SPINE)

        fun validate(region: ByteRegion, header: Header) {
            if (header.json) SkeletonJson(null).read(String(region.bytes, region.offset, region.size, Charsets.UTF_8))
            else SkeletonBinary(null).read(region.bytes.copyOfRange(region.offset, region.offset + region.size), requireComplete = true)
        }
        try {
            validate(script, source)
            if (target.version.startsWith("4.")) validate(original, target)
        } catch (e: Exception) {
            throw UnityFormatException("Incompatible Spine ${source.version} -> ${target.version}", e, FormatReason.SPINE)
        }
        // A .skel may contain JSON even when its counterpart is binary. Keep
        // the Mod's encoding and write the game version in that encoding.
        val version = target.version.encodeToByteArray()
        if (!source.json && version.size >= 127) throw UnityFormatException("Invalid Spine version length")
        val tag = if (source.json) version else byteArrayOf((version.size + 1).toByte()) + version
        val tail = source.start + tag.size
        val result = ByteArray(tail + script.size - source.end)
        script.bytes.copyInto(result, 0, script.offset, script.offset + source.start)
        tag.copyInto(result, source.start)
        script.bytes.copyInto(result, tail, script.offset + source.end, script.offset + script.size)
        return result
    }
}
