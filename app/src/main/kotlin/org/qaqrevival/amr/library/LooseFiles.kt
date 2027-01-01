package org.qaqrevival.amr.library

import org.qaqrevival.amr.unity.audio.SoundFile
import java.io.File

/** What can be imported without a bundle around it, told from the names of the files. */
internal object LooseFiles {
    const val EMIP = "emip"
    private val sounds = SoundFile.EXTENSIONS
    private val atlas = Regex("""(?i)\.atlas(\.(txt|bytes))?$""")

    private val pieces = listOf(".png", ".jpg", ".jpeg", ".webp", ".skel", ".skel.txt", ".skel.bytes", ".json", ".ini")

    /** Pictures and videos an archive may be hiding behind. */
    val disguises = setOf("png", "jpg", "jpeg", "webp", "mp4", "m4v", "mov")

    fun isSound(file: File) = file.extension.lowercase() in sounds
    fun isAtlas(file: File) = atlas.containsMatchIn(file.name)
    /** Of no use alone: what stands beside it says what it is for. */
    fun isPiece(file: File) = isSound(file) || isAtlas(file) || LoosePng.key(file) != null ||
        file.name.lowercase().let { name -> pieces.any(name::endsWith) }

    /** Meant for the game whatever else is there. Other pictures may as well be covers. */
    fun usable(file: File) = LoosePng.isColor(file) || isSound(file) || isAtlas(file) || file.extension.equals(EMIP, true)
}
