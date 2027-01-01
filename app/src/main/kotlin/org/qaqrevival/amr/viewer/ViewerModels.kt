package org.qaqrevival.amr.viewer

import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.flow.StateFlow
import org.qaqrevival.amr.catalog.StoryPortraits
import org.qaqrevival.amr.library.ContentTypes
import org.qaqrevival.amr.unity.assets.TextureData
import org.qaqrevival.amr.unity.audio.AudioDecoder
import org.qaqrevival.amr.unity.spine.SpineBatch

/** Files of all forms of an operator, in the viewer's content order. */
fun gameBundlePatterns(operatorIds: Set<String>): List<Regex> {
    val id = operatorIds.joinToString("|", "(?:", ")") { Regex.escape(it.lowercase()) }
    val story = StoryPortraits.stems(operatorIds).joinToString("|", "(?:", ")") { Regex.escape(it) }
    return listOf(
        Regex("chararts/$id\\.ab"),
        Regex("skinpack/$id\\.ab"),
        Regex("arts/dynchars/$id(_.*)?\\.ab"),
        Regex("avg/characters/(?:avg(?:new)?_(?:char_)?|char_)$story(_.*)?\\.ab"),
        Regex("audio/.*/voice_cn/$id(_.*)?\\.ab"),
        Regex("audio/.*/voice/$id(_.*)?\\.ab"),
        Regex("audio/.*/voice[^/]*/$id(_.*)?\\.ab"),
    )
}

/** Only the paths are stable. A voice pack can be installed between two visits to the same operator. */
internal class OperatorFiles(paths: Set<String>, val portraitOwners: Map<String, String>) {
    private class Entry(val rank: Int, val path: String)
    private val byId = HashMap<String, MutableList<Entry>>()
    private val portraits = HashMap<String, MutableList<Entry>>()
    private val assigned = HashMap<String, MutableList<Entry>>()

    init {
        for (path in paths) {
            val end = path.length - ".ab".length
            if (!path.endsWith(".ab")) continue
            if (path.startsWith("avg/characters/")) {
                val stem = path.substring(path.lastIndexOf('/') + 1, end)
                val owner = portraitOwners[stem]
                if (owner != null) assigned.getOrPut(owner) { ArrayList() }.add(Entry(STORY, path))
                else StoryPortraits.identity(stem)?.let { portraits.getOrPut(it) { ArrayList() }.add(Entry(STORY, path)) }
                continue
            }
            val rank = when {
                path.startsWith("chararts/") -> 0
                path.startsWith("skinpack/") -> 1
                path.startsWith("arts/dynchars/") -> 2
                path.startsWith("audio/") -> {
                    val folder = path.lastIndexOf('/', path.lastIndexOf('/') - 1) + 1
                    if (folder <= "audio/".length) continue
                    when {
                        path.startsWith("voice_cn/", folder) -> 4
                        path.startsWith("voice/", folder) -> 5
                        path.startsWith("voice", folder) -> 6
                        else -> continue
                    }
                }
                else -> continue
            }
            // Character ids contain exactly two underscores. Only animated
            // artwork and voice packs can append an outfit after the id.
            val start = when (rank) {
                0 -> "chararts/".length
                1 -> "skinpack/".length
                2 -> "arts/dynchars/".length
                else -> path.lastIndexOf('/') + 1
            }
            if (!path.startsWith("char_", start)) continue
            val limit = if (rank < 2) end else {
                val code = path.indexOf('_', start + "char_".length)
                if (code < 0) continue
                val suffix = path.indexOf('_', code + 1)
                if (suffix < 0) end else suffix
            }
            byId.getOrPut(path.substring(start, limit)) { ArrayList() }.add(Entry(rank, path))
        }
    }

    fun forOperator(operatorId: String, resourceIds: Set<String>): List<String> {
        val files = ArrayList<Entry>()
        for (id in resourceIds) byId[id.lowercase()]?.let(files::addAll)
        if (resourceIds.size == 1) {
            val stem = resourceIds.first().lowercase().removePrefix("char_")
            portraits[stem]?.let(files::addAll)
            for (alias in StoryPortraits.aliasesFor(stem)) portraits[alias]?.let(files::addAll)
        } else {
            for (stem in StoryPortraits.stems(resourceIds)) portraits[stem]?.let(files::addAll)
        }
        assigned[operatorId]?.let(files::addAll)
        files.sortWith(order)
        return files.map { it.path }
    }

    private companion object {
        const val STORY = 3
        val order = compareBy<Entry>({ it.rank }, { it.path })
    }
}

/**
 * What the viewer opens: a mod's files ([MOD]), the game's own files of one operator ([GAME]) or
 * one file of the game's ([BUNDLE]), or files picked in the system picker ([PICKED]).
 */
object ViewerTarget {
    const val MOD = "mod:"
    const val GAME = "game:"
    const val PICKED = "picked"
    /** One file of the game's as it is now, mods included, by game path. */
    const val BUNDLE = "bundle:"
    /** One file of the game's as the game shipped it, whatever mods are laid over it now. */
    const val ORIGINAL = "original:"
    /** Reconstruct the active layers without the optional texture enhancement. */
    const val BEFORE = "before:"

    fun mod(id: String) = MOD + id
    fun game(operatorId: String) = GAME + operatorId
    fun bundle(logical: String) = BUNDLE + logical
    fun original(logical: String) = ORIGINAL + logical

    /** A story, by its id; names what its pictures, backgrounds and portraits are asked for. */
    const val STORY = "story:"

    fun story(id: String) = STORY + id
}

/** One bundle the viewer can open; [read] loads it when it is shown. */
typealias EffectReader = suspend (Set<String>) -> org.qaqrevival.amr.unity.assets.BundleContents?

class ViewerFile(
    val key: String,
    /** The game path when known, else the file name. */
    val title: String,
    /** A [org.qaqrevival.amr.library.ContentTypes] key. */
    val type: String,
    val size: Long,
    /** The objects a mod's file is known to change, so its preview can open on one of them; empty when unknown. */
    val changed: Set<Long> = emptySet(),
    val effects: EffectReader? = null,
    val textureOnly: Boolean = false,
    val original: (suspend () -> ByteArray?)? = null,
    /** Local Mods can be unpacked a block at a time under the viewer's decode lock. */
    val local: (() -> org.qaqrevival.amr.unity.assets.BundleContents)? = null,
    /** The checksum already recorded by import, refresh or the game's manifest. */
    val revision: String? = null,
    /** Existing import thumbnail, if one was rendered for this animation. */
    val still: java.io.File? = null,
    val read: suspend () -> ByteArray,
) {
    val hasVisualPreview = type != ContentTypes.VOICE && type != ContentTypes.SOUND && type != ContentTypes.MUSIC
}

/** Decoded pixels, ARGB, top row first; [premultiplied] when the colours are already multiplied by alpha. */
class Pixels(val width: Int, val height: Int, val argb: IntArray, val premultiplied: Boolean = false)

/**
 * What the viewer needs from the platform: texture decoding, pictures,
 * drawing triangle meshes and playing sound.
 */
interface ViewerMedia {
    val audio: AudioDecoder

    /**
     * Decodes [texture] as stored, scaled down to at most [maxSide] pixels on its longer side;
     * null when its format is not handled. The values are not converted in any way.
     */
    fun decode(texture: TextureData, maxSide: Int): Pixels?

    /** The enlarged pages that are ready. Looking at one never computes it. */
    val hd: org.qaqrevival.amr.unity.hd.HdPages? get() = null

    /**
     * Reads a page with its mask straight into a picture; null where the platform goes through [decode].
     * @param spareMask the mask counts only where the page has no transparency of its own.
     * @param crop x, y, width and height of the part to show, in pixels of the page.
     */
    fun page(texture: TextureData, mask: TextureData?, spareMask: Boolean, premultiplied: Boolean, maxSide: Int, crop: IntArray? = null): ImageBitmap? = null

    fun image(pixels: Pixels): ImageBitmap

    /** Draws one batch of a Spine frame; positions are already in the canvas' current transform. */
    fun drawMesh(canvas: Canvas, image: ImageBitmap, batch: SpineBatch)

    /** Key of the sound now playing, or null. */
    val playing: StateFlow<String?>

    /** Whether the sound in [playing] is held where it is. */
    val paused: StateFlow<Boolean>

    /** Plays [parts] one after the other; with [loopLast] the last one repeats until stopped. */
    fun play(key: String, parts: List<AudioDecoder.Decoded>, loopLast: Boolean)

    fun pause()

    fun resume()

    /** Seconds into the sound now playing, counted over all its parts. */
    fun position(): Float

    /** Jumps the sound now playing to [seconds] from its start. */
    fun seek(seconds: Float)

    fun stop()
}
