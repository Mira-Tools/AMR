package org.qaqrevival.amr.unity.merge

import org.qaqrevival.amr.unity.assets.BundleContents
import org.qaqrevival.amr.unity.assets.ClassId
import org.qaqrevival.amr.unity.assets.SpineEntry
import org.qaqrevival.amr.unity.assets.SpineRole
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.io.FormatReason
import org.qaqrevival.amr.unity.io.UnityFormatException
import org.qaqrevival.amr.unity.serialized.ByteRegion
import org.qaqrevival.amr.unity.serialized.ObjectInfo
import org.qaqrevival.amr.unity.serialized.UnityString
import org.qaqrevival.amr.unity.serialized.int
import org.qaqrevival.amr.unity.serialized.list
import org.qaqrevival.amr.unity.serialized.long
import org.qaqrevival.amr.unity.serialized.map
import org.qaqrevival.amr.unity.serialized.string
import org.qaqrevival.amr.unity.spine.SkeletonBinary
import org.qaqrevival.amr.unity.spine.SkeletonJson
import org.qaqrevival.amr.unity.spine.SkeletonVersion
import org.qaqrevival.amr.unity.spine.SpineAtlas

/**
 * A changed skeleton and atlas with their pictures, put in the place of a model of the game. The
 * game's prefab, materials and shaders stay; pages it has no material for get a copy of its first.
 */
class ModelPatch(
    val key: String, val skeleton: ByteArray, val atlas: ByteArray,
    /** Per page of [atlas], in its order: the picture and the mask that comes with it, if any. */
    val pages: List<Pair<() -> LooseArtwork.Pixels, (() -> LooseArtwork.Pixels)?>>,
) {
    class Built(val bytes: ByteArray, val changed: Set<Long>)

    /** Null when the game already has this very model. */
    fun apply(base: BundleFile, logical: String, codec: TextureCodec): Built? {
        val original = BundleContents.read(base)
        val spine = find(original)
        if (skeleton.contentEquals(original.textBytes(spine.skel)) && atlas.contentEquals(original.textBytes(spine.atlas))) return null
        val text = atlas.decodeToString().removePrefix("\uFEFF")
        val layout = SpineAtlas.parse(text)
        if (layout.pages.isEmpty() || layout.pages.size != pages.size) throw UnityFormatException("$key: Atlas pages and pictures differ", reason = FormatReason.INCOMPATIBLE)
        validate(layout)

        val patch = BundlePatch(base)
        val names = addPages(patch, spine, layout.pages.size)
        val skelInfo = patch.file.objectByPathId(spine.skel.pathId)!!
        val skelValue = patch.read(skelInfo)
        val pristine = (skelValue["m_Script"] as UnityString).bytes
        skelValue["m_Script"] = SkeletonVersion.forGame(ByteRegion(skeleton), ByteRegion(pristine)) ?: skeleton
        // The runtime takes the encoding from the name of the asset and not from what is in it.
        val name = skelValue.string("m_Name")
        val json = skeleton.isJson()
        if (json != pristine.isJson()) skelValue["m_Name"] = UnityString.of(if (json) name.replace(".skel", "") else "$name.skel")
        patch.write(skelInfo, skelValue)
        val atlasInfo = patch.file.objectByPathId(spine.atlas.pathId)!!
        val atlasValue = patch.read(atlasInfo)
        atlasValue["m_Script"] = renamed(text, layout, names).encodeToByteArray()
        patch.write(atlasInfo, atlasValue)

        val inputs = pages.mapIndexed { i, (read, mask) -> LooseArtwork.Input(names[i], read, mask, named = true, free = true) }
        val patched = BundleFile.read(patch.build())
        val (bytes, textures) = BundleMerger.prepareArtwork(patched, logical, inputs, codec) ?: return Built(patched.write(), patch.changed)
        return Built(bytes, patch.changed + textures)
    }

    private fun ByteArray.isJson() = firstOrNull { it > 32 } == '{'.code.toByte()

    /** What cannot be read here would leave an operator without a body in the game. */
    private fun validate(layout: SpineAtlas) = try {
        if (skeleton.isJson()) SkeletonJson(layout).read(skeleton.decodeToString().removePrefix("\uFEFF"))
        else SkeletonBinary(layout).read(skeleton, requireComplete = true)
    } catch (e: Exception) {
        throw UnityFormatException("$key: ${e.message}", e, FormatReason.SPINE)
    }

    /** The one model [key] names. Front and back share their names inside the bundle and need the prefix. */
    private fun find(contents: BundleContents): SpineEntry {
        fun plain(name: String) = LooseArtwork.normalize(name)
        val wanted = plain(key)
        val prefixed = contents.spines.filter { spine ->
            val role = when (spine.role) {
                SpineRole.FRONT, SpineRole.BATTLE -> "front_"
                SpineRole.BACK -> "back_"
                SpineRole.BASE -> "build_"
                else -> ""
            }
            role.isNotEmpty() && role + plain(spine.name).removePrefix(role) == wanted
        }
        val found = prefixed.ifEmpty { contents.spines.filter { plain(it.name) == wanted } }.ifEmpty {
            contents.spines.filter { spine -> spine.pages.any { page -> page != null && contents.texture(page.color)?.name?.let(::plain) == wanted } }
        }
        return found.singleOrNull()
            ?: throw UnityFormatException("${if (found.isEmpty()) "Missing" else "Ambiguous"} model $key", reason = FormatReason.NO_TARGET)
    }

    /** The names of the textures of all pages, after adding what the game's atlas has too few of. */
    private fun addPages(patch: BundlePatch, spine: SpineEntry, count: Int): List<String> {
        fun name(id: Long) = patch.read(patch.file.objectByPathId(id)!!).string("m_Name")
        val names = spine.pages.take(count).map { page ->
            name((page ?: throw UnityFormatException("$key: Incomplete model", reason = FormatReason.INCOMPATIBLE)).color.pathId)
        }.toMutableList()
        if (names.isEmpty()) throw UnityFormatException("$key: Model without materials", reason = FormatReason.INCOMPATIBLE)
        if (names.size >= count) return names
        val holder = patch.objects(ClassId.MONO_BEHAVIOUR).single { info ->
            val value = patch.read(info)
            value.containsKey("atlasFile") && value.containsKey("materials") && value.map("atlasFile")?.long("m_PathID") == spine.atlas.pathId
        }
        val asset = patch.read(holder)
        val materials = asset.list("materials") ?: throw UnityFormatException("$key: Atlas without materials", reason = FormatReason.INCOMPATIBLE)
        @Suppress("UNCHECKED_CAST")
        val first = patch.file.objectByPathId((materials.first() as Map<String, Any?>).long("m_PathID"))!!
        val added = ArrayList<Long>()
        fun copyTexture(id: Long, name: String): ObjectInfo {
            val like = patch.file.objectByPathId(id)!!
            val value = patch.read(like)
            value["m_Name"] = UnityString.of(name)
            return patch.add(like, name, value).also { added += it.pathId }
        }
        while (names.size < count) {
            val page = names.first() + "_" + (names.size + 1)
            val material = patch.read(first)
            val base = material.string("m_Name")
            material["m_Name"] = UnityString.of("${base}_${names.size + 1}")
            for (item in material.map("m_SavedProperties")?.list("m_TexEnvs").orEmpty()) {
                @Suppress("UNCHECKED_CAST")
                val pair = item as Map<String, Any?>
                val texture = pair.map("second")?.map("m_Texture") ?: continue
                if (texture.long("m_PathID") == 0L || texture.int("m_FileID") != 0) continue
                when (pair.string("first")) {
                    "_MainTex" -> texture["m_PathID"] = copyTexture(texture.long("m_PathID"), page).pathId
                    "_AlphaTex" -> texture["m_PathID"] = copyTexture(texture.long("m_PathID"), "$page[alpha]").pathId
                }
            }
            val copy = patch.add(first, "material:$page", material)
            added += copy.pathId
            materials += linkedMapOf<String, Any?>("m_FileID" to 0L, "m_PathID" to copy.pathId)
            names += page
        }
        patch.write(holder, asset)
        patch.preload(holder.pathId, added)
        return names
    }

    /** The runtime finds the material of a page by the name of its texture, so the pages take the names those have. */
    private fun renamed(text: String, layout: SpineAtlas, names: List<String>): String {
        val lines = text.replace("\r", "").split('\n').toMutableList()
        var page = 0
        var fresh = true
        for (i in lines.indices) {
            if (lines[i].isBlank()) { fresh = true; continue }
            if (fresh && page < layout.pages.size) {
                check(lines[i].trim() == layout.pages[page].name)
                lines[i] = names[page++] + ".png"
            }
            fresh = false
        }
        return lines.joinToString("\n")
    }
}
