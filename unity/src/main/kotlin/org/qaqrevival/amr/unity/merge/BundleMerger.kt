package org.qaqrevival.amr.unity.merge

import org.qaqrevival.amr.unity.assets.AssetBundleInfo
import org.qaqrevival.amr.unity.assets.ClassId
import org.qaqrevival.amr.unity.assets.IndexedBundle
import org.qaqrevival.amr.unity.assets.PackedPage
import org.qaqrevival.amr.unity.assets.ParsedObject
import org.qaqrevival.amr.unity.assets.StreamRefs
import org.qaqrevival.amr.unity.assets.TextureData
import org.qaqrevival.amr.unity.assets.TextureFormat
import org.qaqrevival.amr.unity.assets.Textures
import org.qaqrevival.amr.unity.serialized.int
import org.qaqrevival.amr.unity.assets.resourceMap
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.bundle.BundleNode
import org.qaqrevival.amr.unity.bundle.BundleOutput
import org.qaqrevival.amr.unity.bundle.StreamRange
import org.qaqrevival.amr.unity.hd.HdJob
import org.qaqrevival.amr.unity.hd.SpriteFit
import org.qaqrevival.amr.unity.compress.CompressionType
import org.qaqrevival.amr.unity.io.FormatReason
import org.qaqrevival.amr.unity.io.UnityFormatException
import org.qaqrevival.amr.unity.serialized.ByteRegion
import org.qaqrevival.amr.unity.serialized.FileIdentifier
import org.qaqrevival.amr.unity.serialized.LocalObjectIdentifier
import org.qaqrevival.amr.unity.serialized.ObjectInfo
import org.qaqrevival.amr.unity.serialized.SerializedFile
import org.qaqrevival.amr.unity.serialized.SerializedType
import org.qaqrevival.amr.unity.serialized.TypeTree
import org.qaqrevival.amr.unity.serialized.TypeTreeNode
import org.qaqrevival.amr.unity.serialized.TypeTreeValues
import org.qaqrevival.amr.unity.serialized.UnityString
import org.qaqrevival.amr.unity.serialized.list
import org.qaqrevival.amr.unity.serialized.long
import org.qaqrevival.amr.unity.serialized.map
import org.qaqrevival.amr.unity.serialized.string
import org.qaqrevival.amr.unity.spine.SkeletonVersion
import java.io.File
import java.security.MessageDigest

/** A mod bundle to lay over the current original. */
class MergeLayer(
    val id: String,
    val open: () -> BundleFile,
    /** Complete mod delta, independent of the current UI selection. */
    val delta: Set<Long>? = null,
    val parts: Set<String>? = null,
    /** A locally prepared PNG snapshot is only ever a source of these texture IDs. */
    val textureOnly: Boolean = false,
) {
    constructor(id: String, bundle: BundleFile, delta: Set<Long>? = null, parts: Set<String>? = null) :
        this(id, { bundle }, delta, parts)
}

class LayerReport(
    val id: String,
    /** Objects that replaced an object of the original. */
    val replaced: Int,
    /** Objects the original does not have. */
    val added: Int,
    /** Objects of the mod that equal the original and were left alone. */
    val identical: Int,
    /** Objects rewritten from an older type layout. */
    val converted: Int,
    val delta: Set<Long>,
    val warnings: List<String>,
    val completeDelta: Set<Long> = delta,
)

class Conflict(val pathId: Long, val name: String, val classId: Int, val layers: List<String>)

class MergeResult(
    /** Output bundle, or null when no layer changes anything. */
    val output: BundleOutput?,
    val layers: List<LayerReport>,
    val conflicts: List<Conflict>,
    /** Layers that still own at least one output object after all overrides. */
    val activeLayers: Set<String> = emptySet(),
    val enhancedPages: Int = 0,
    /** Pages that can be enlarged but are not computed yet. The bundle shows them as they are. */
    val waiting: List<HdJob> = emptyList(),
    /** Pages that are enlarged but did not fit in memory beside the rest of the bundle. */
    val unfit: Int = 0,
    /** Counts final edited objects once per file, including HD and excluding stream relocation. */
    val changedTypes: Map<String, Int> = emptyMap(),
) {
    val changed: Boolean get() = output != null
    val bytes: ByteArray? by lazy { output?.toByteArray() }
}

/** Delta of one mod against an original. */
class DeltaResult(val delta: Set<Long>, val replaced: Int, val added: Int, val identical: Int, val matchedFile: Boolean)

/**
 * Builds a game bundle from the **current** original and the objects mods change.
 *
 * Native objects keep their encoding. Windows textures are decoded into the target layout.
 * Objects the game added after the mod was made stay in place, which is what repairs a mod after
 * an update adds e.g. a new skin to the same bundle.
 */
object BundleMerger {
    private val STREAM_ALIGNMENT = 16
    private const val FACES = "spriteGroups"
    private const val TRILINEAR = 2L

    fun delta(base: BundleFile, mod: BundleFile, codec: TextureCodec = TextureCodec()): DeltaResult =
        delta(base, mod, codec, null)

    internal fun delta(base: BundleFile, mod: BundleFile, codec: TextureCodec, index: IndexedBundle?): DeltaResult {
        val pairs = pairFiles(base, mod)
        if (pairs.isEmpty()) return DeltaResult(emptySet(), 0, 0, 0, false)
        val baseResources = base.resourceMap()
        val modResources = mod.resourceMap()
        val result = HashSet<Long>()
        var replaced = 0
        var added = 0
        var identical = 0
        for ((baseNode, modNode) in pairs) {
            val baseSf = SerializedFile.view(baseNode.data)
            val modSf = index?.assets ?: SerializedFile.view(modNode.data)
            if (crossPlatform(baseSf, modSf)) {
                if (pairs.size != 1 || mod.serializedNodes.size != 1 || base.serializedNodes.size != 1)
                    throw UnityFormatException("Multiple serialized PC files")
                val changes = TextureTransfer(baseSf, baseResources, modSf, modResources, codec).transfer(null, null, null)
                result += changes
                replaced += changes.size
                identical += modSf.objects.count { it.classId == ClassId.TEXTURE_2D } - changes.size
                continue
            }
            val d = diff(modSf, modResources, baseSf, baseResources, codec, index)
            result += d.changed
            replaced += d.replaced
            added += d.added
            identical += d.identical
        }
        return DeltaResult(result, replaced, added, identical, true)
    }

    private fun crossPlatform(base: SerializedFile, mod: SerializedFile): Boolean {
        if (base.targetPlatform != 13 || mod.targetPlatform == 13) return false
        if (mod.targetPlatform !in setOf(5, 19)) throw UnityFormatException("Unsupported platform ${mod.targetPlatform}", reason = FormatReason.PLATFORM)
        return true
    }

    /**
     * @param consume empties the layers' bundles once their data has been taken over, so a large
     *   mod is not held beside the output while that is written. The layers are useless afterwards.
     * @param enhance installs the enlarged pages [codec] has ready and reports the ones it has not.
     */
    fun merge(base: BundleFile, layers: List<MergeLayer>, compression: Int = CompressionType.LZ4, consume: Boolean = false,
              codec: TextureCodec = TextureCodec(), enhance: Boolean = false, excludedParts: Set<String> = emptySet()): MergeResult =
        run(base, layers, compression, consume, codec, enhance, excludedParts, survey = false)

    /** The pages of the bundle [merge] would build that are still to be enlarged, without building it. */
    fun waitingPages(base: BundleFile, layers: List<MergeLayer>, codec: TextureCodec, excludedParts: Set<String> = emptySet()): List<HdJob> =
        run(base, layers, CompressionType.LZ4, false, codec, enhance = true, excludedParts, survey = true).waiting

    private fun run(base: BundleFile, layers: List<MergeLayer>, compression: Int, consume: Boolean, codec: TextureCodec,
                    enhance: Boolean, excludedParts: Set<String>, survey: Boolean): MergeResult {
        val baseResources = base.resourceMap()
        val reports = ArrayList<LayerReport>()
        val owners = HashMap<Pair<String, Long>, MutableList<String>>()
        val targets = LinkedHashMap<String, Target>()
        val layerWarnings = HashMap<String, MutableList<String>>()
        val budget = TextureBudget()

        for (layer in layers) {
            val warnings = layerWarnings.getOrPut(layer.id) { ArrayList() }
            val bundle = layer.open()
            val pairs = pairFiles(base, bundle)
            if (layer.parts != null && (pairs.size != 1 || base.serializedNodes.size != 1 || bundle.serializedNodes.size != 1)) {
                throw UnityFormatException("Incompatible part bundle layout", reason = FormatReason.INCOMPATIBLE)
            }
            if (pairs.isEmpty()) {
                warnings += "no-matching-file"
                reports += LayerReport(layer.id, 0, 0, 0, 0, emptySet(), warnings)
                continue
            }
            val modResources = bundle.resourceMap()
            val complete = HashSet<Long>()
            var replaced = 0
            var added = 0
            var identical = 0
            var converted = 0
            val used = HashSet<Long>()
            for ((baseNode, modNode) in pairs) {
                if (baseNode.path != modNode.path) warnings += "renamed-file:${modNode.path}->${baseNode.path}"
                val target = targets.getOrPut(baseNode.path) { Target(baseNode, SerializedFile.view(baseNode.data), baseResources, codec, budget) }
                val modSf = SerializedFile.view(modNode.data)
                // The serialized objects now own their payloads. The resource
                // nodes still supply streams and are released after the layer.
                if (consume) modNode.data = ByteArray(0)
                if (modSf.unityVersion != target.original.unityVersion) warnings += "unity-version:${modSf.unityVersion}->${target.original.unityVersion}"
                if (modSf.targetPlatform != target.original.targetPlatform) warnings += "platform:${modSf.targetPlatform}->${target.original.targetPlatform}"
                if (crossPlatform(target.original, modSf) || layer.textureOnly) {
                    if (layer.textureOnly && (layer.delta.isNullOrEmpty() || modSf.targetPlatform != 13 || target.original.targetPlatform != 13))
                        throw UnityFormatException("Missing PNG texture selection")
                    if (pairs.size != 1 || bundle.serializedNodes.size != 1 || base.serializedNodes.size != 1)
                        throw UnityFormatException("Multiple serialized PC files")
                    val transfer = TextureTransfer(target.original, baseResources, modSf, modResources, codec)
                    // A new partial selection may not have measured its complete delta yet.
                    val all = layer.delta ?: if (layer.parts != null) transfer.transfer(null, null, null) else null
                    val changed = transfer.transfer(all, layer.parts) { page, source ->
                        target.install(page, source)
                        for (id in page.ids) {
                            owners.getOrPut(baseNode.path to id) { ArrayList() } += layer.id
                            used += id
                        }
                        converted += page.ids.size
                        replaced += page.ids.size
                    }
                    complete += all ?: changed
                    identical += modSf.objects.count { it.classId == ClassId.TEXTURE_2D } - changed.size
                    continue
                }
                val measured = layer.delta?.let { wanted ->
                    val byPid = modSf.objects.associateBy { it.pathId }
                    val selected = wanted.filter { byPid[it] != null && byPid[it]!!.classId != ClassId.ASSET_BUNDLE }.toSet()
                    val baseIds = target.original.objects.associateBy { it.pathId }
                    Diff(selected, selected.count { baseIds.containsKey(it) }, selected.count { !baseIds.containsKey(it) }, modSf.objects.size - selected.size)
                } ?: diff(modSf, modResources, target.original, baseResources, codec)
                complete += measured.changed
                val links = textureDependencies(target.original, modSf, measured.changed)
                val masks = links.values.filterTo(mutableSetOf()) { it != 0L }
                val expanded = measured.changed + links.keys + masks
                val swap = PrefabSwap.plan(target.original, modSf, layer.parts, expanded) { obj, original ->
                    unchanged(modSf, obj, modResources, target.original, original, baseResources) ||
                        obj.classId == ClassId.TEXTURE_2D && sameArtwork(modSf, obj, modResources, target.original, baseResources, codec, null)
                }
                val selected = if (layer.parts == null) expanded + swap?.changed.orEmpty() else {
                    val modParts = BundleParts.read(modSf) ?: throw UnityFormatException("Missing mod containers")
                    val baseParts = target.parts ?: throw UnityFormatException("Missing game containers")
                    if (swap != null) modParts.admit(baseParts, target.original, modSf, layer.parts, swap.changed)
                    else modParts.select(baseParts, target.original, modSf, layer.parts, expanded)
                } + swap?.let { target.release(it) }.orEmpty()
                val additions = if (layer.parts == null && links.isEmpty()) measured.added
                    else selected.count { it !in target.originalIds }
                val changes = Diff(selected, selected.size - additions, additions, measured.identical - (selected - measured.changed).size)
                replaced += changes.replaced
                added += changes.added
                identical += changes.identical
                if (changes.changed.isEmpty()) continue
                val transplant = Transplant(target, modSf, modResources, layer.parts != null)
                for (obj in modSf.objects) {
                    if (obj.pathId !in changes.changed) continue
                    if (transplant.apply(obj)) converted++
                    owners.getOrPut(baseNode.path to obj.pathId) { ArrayList() } += layer.id
                    used += obj.pathId
                }
                // An unchanged prefab may reference a new script or texture. Extend only
                // its own preload slice, whether the input is a whole bundle or a cut.
                val listed = if (additions == 0) emptySet() else selected.filterTo(mutableSetOf()) { it !in target.originalIds }
                if (swap != null) {
                    transplant.swapContainers(swap)
                    transplant.fillFaces(swap)
                }
                if (layer.parts == null || swap == null && listed.isNotEmpty())
                    transplant.mergeAssetBundle(changes.changed, warnings, listed, swap?.paths.orEmpty())
                warnings += transplant.warnings
            }
            reports += LayerReport(layer.id, replaced, added, identical, converted, used, warnings.distinct(), complete)
            if (consume) bundle.nodes.clear()
        }

        val conflicts = owners.filter { it.value.distinct().size > 1 }.map { (key, ids) ->
            val target = targets[key.first]
            val obj = target?.sf?.objects?.firstOrNull { it.pathId == key.second }
            val name = obj?.let { runCatching { ParsedObject(target.sf, it).name }.getOrNull() }.orEmpty()
            Conflict(key.second, name, obj?.classId ?: 0, ids.distinct())
        }

        var enhanced = 0
        var waiting = emptyList<HdJob>()
        var unfit = 0
        if (enhance) {
            val node = base.serializedNodes.singleOrNull() ?: throw UnityFormatException("Expected a single artwork file")
            val target = targets.getOrPut(node.path) { Target(node, SerializedFile.view(node.data), baseResources, codec, budget) }
            waiting = target.enhance(excludedParts, survey)
            enhanced = target.enhanced
            unfit = target.unfit
        }
        if (survey) return MergeResult(null, reports, conflicts, waiting = waiting)
        for (target in targets.values) {
            target.convertTextures()
            target.fitSprites()
        }
        val changedTargets = targets.values.filter { it.changed }
        if (changedTargets.isEmpty()) return MergeResult(null, reports, conflicts, waiting = waiting, unfit = unfit)
        for (target in changedTargets) {
            target.matchSkeletonVersions()
            target.verifyNodes()
        }

        // Serialization releases the object table, so collect the small summary before writing.
        val types = changedTargets.asSequence().flatMap { target ->
            target.sf.objects.asSequence().filter { it.pathId in target.touched && it.pathId !in target.fitted }
        }.groupingBy { ClassId.name(it.classId) }.eachCount()
        val output = pack(base, changedTargets, compression)
        return MergeResult(output, reports, conflicts, owners.values.mapNotNull { it.lastOrNull() }.toSet(), enhanced, waiting, unfit, types)
    }

    /** Build a local, previewable MOD. Never open a writable game handle during import. */
    fun prepareArtwork(
        base: BundleFile, logical: String, inputs: List<LooseArtwork.Input>, codec: TextureCodec,
        rejected: ((String, Exception) -> Unit)? = null,
    ): LooseArtwork.Prepared? {
        val node = base.serializedNodes.singleOrNull() ?: throw UnityFormatException("Expected one serialized file")
        val file = SerializedFile.view(node.data)
        val resources = base.resourceMap()
        val pages = Pages(file, resources)
        if (file.targetPlatform != 13 || logical.lowercase() != pages.name) throw UnityFormatException("Unexpected Android artwork bundle", reason = FormatReason.INCOMPATIBLE)
        val target = Target(node, file, resources, codec, TextureBudget())
        val claimed = mutableSetOf<Long>()
        // Several sprites of one sheet are laid into it one after another. The sheet is compressed once, at the end.
        val sheets = LinkedHashMap<Long, Triple<Page, Surface, String>>()
        var transferable = true
        fun attempt(key: String, action: () -> Unit) = try {
            action()
        } catch (e: Exception) {
            if (rejected == null || e is java.util.concurrent.CancellationException) throw e
            rejected(key, e)
        }
        fun install(page: Page, surface: Surface) {
            // The mask of a page others use as well stays the game's; only the colours are new.
            val shared = page.mask != null && page.mask in pages.shared
            target.install(page, surface.pack(page.mask != null), colourOnly = shared)
            if (shared) transferable = false
        }
        for (input in inputs.sortedBy { it.key }) attempt(input.key) {
            val (page, region) = LooseArtwork.locate(pages, file, input)
            val sheet = sheets[page.id]?.second?.takeIf { region != null }
            if (sheet == null && page.ids.any { !claimed.add(it) }) throw UnityFormatException("Shared texture ${input.key}", reason = FormatReason.INCOMPATIBLE)
            val surface = LooseArtwork.prepare(pages, page, input, codec, region, sheet) ?: return@attempt
            if (region != null && pages.read(page.id)?.let(region::sheet) == true) sheets[page.id] = Triple(page, surface, input.key)
            else install(page, surface)
        }
        for ((page, surface, key) in sheets.values) attempt(key) { install(page, surface) }
        if (!target.changed) return null
        // What is transferred later is the pictures. Their sprites are fitted again then, here it is for the preview.
        val textures = target.touched.toSet()
        target.fitSprites()
        return LooseArtwork.Prepared(pack(base, listOf(target), CompressionType.LZ4).toByteArray(), textures, transferable)
    }

    /**
     * Cuts the parts [keys] out of [source]: a bundle of the same name holding every object of
     * theirs, what those objects refer to and the streams they use, and nothing of another part.
     * Laid over the game's file it gives what [source] gives with only [keys] taken from it.
     */
    fun cut(source: BundleFile, keys: Set<String>, compression: Int = CompressionType.LZ4): ByteArray = Cutter(source).cut(keys, compression)

    /** With [consume] the caller gives the serialized node to the cutter's read-only view. */
    class Cutter internal constructor(private val source: BundleFile, consume: Boolean, private val index: IndexedBundle?) {
        constructor(source: BundleFile, consume: Boolean = false) : this(source, consume, null)

        companion object {
            fun open(file: File): Cutter {
                val index = IndexedBundle.open(file, review = false) ?: return Cutter(BundleFile.read(file), consume = true)
                return Cutter(index.bundle, false, index)
            }
        }

        private val node = source.serializedNodes.singleOrNull() ?: throw UnityFormatException("Expected one serialized file")
        private val file = index?.assets ?: SerializedFile.view(node.data).also { if (consume) node.data = ByteArray(0) }
        private val resources = source.resourceMap()
        private val byId = file.objects.associateBy { it.pathId }
        val parts = BundleParts.read(file) ?: throw UnityFormatException("Missing containers")

        fun cut(keys: Set<String>, compression: Int = CompressionType.LZ4): ByteArray = cutOutput(keys, compression).toByteArray()

        fun cutOutput(keys: Set<String>, compression: Int = CompressionType.LZ4): BundleOutput {
            val kept = hashSetOf<Long>()
            val open = ArrayDeque<Long>()
            for (key in keys) open += parts.objects[key] ?: throw UnityFormatException("Missing part $key")
            while (open.isNotEmpty()) {
                val id = open.removeLast()
                val obj = byId[id] ?: continue
                if (obj.classId == ClassId.ASSET_BUNDLE || !kept.add(id)) continue
                val parsed = ParsedObject(file, obj)
                val root = (parsed.tree ?: throw UnityFormatException("Missing type tree $id")).root
                if (!TypeTreeValues.containsPointer(root)) continue
                val refs = mutableListOf<Pair<Int, Long>>()
                TypeTreeValues.collectPointers(root, parsed.metadata, refs)
                for ((at, ref) in refs) if (at == 0 && ref != 0L && ref !in kept) open += ref
            }
            val target = Target(node, file, resources, index = index)
            target.keepOnly(kept, parts.name, keys)
            index?.fillSelected(target.sf)
            return pack(source, listOf(target), compression) { segments ->
                verify(SerializedFile.viewSegments(segments), keys, kept)
            }
        }

        /** The cut is what gets kept, so it is read back before the file it came from is let go. */
        private fun verify(reread: SerializedFile, keys: Set<String>, kept: Set<Long>) {
            val remaining = kept.toMutableSet()
            var tables = 0
            for (obj in reread.objects) {
                val id = obj.pathId
                if (obj.classId == ClassId.ASSET_BUNDLE) {
                    tables++
                } else {
                    if (!remaining.remove(id) || byId[id]?.classId != obj.classId) throw UnityFormatException("Unexpected cut object $id")
                    if (!StreamRefs.mayHaveStreams(obj.classId) && !obj.contentEquals(byId.getValue(id)))
                        throw UnityFormatException("Cut changed object $id")
                }
            }
            if (tables != 1 || remaining.isNotEmpty()) throw UnityFormatException("Object count mismatch after cut")
            val now = BundleParts.read(reread)
            if (now == null || now.name != parts.name || now.objects != parts.objects.filterKeys { it in keys })
                throw UnityFormatException("Cut lost a part of ${parts.name}")
        }
    }

    private fun pack(base: BundleFile, changedTargets: List<Target>, compression: Int,
                     verifyCut: ((List<ByteRegion>) -> Unit)? = null): BundleOutput {
        val segments = HashMap<BundleNode, List<ByteRegion>>()
        val outNodes = base.nodes.toMutableList()
        for (target in changedTargets) {
            val resources = target.finish()
            val objects = target.serialize(verifyOriginal = verifyCut == null)
            verifyCut?.invoke(objects)
            segments[target.node] = objects
            for ((name, parts) in resources) {
                val node = outNodes.firstOrNull { it.path == name } ?: BundleNode(name, 0, ByteArray(0)).also(outNodes::add)
                segments[node] = parts
            }
        }
        val output = BundleFile(base.formatVersion, base.playerVersion, base.engineVersion, base.flags, outNodes, compression)
        val packed = output.pack(compression, segments)
        val serialized = segments.filterKeys { it.isSerializedFile }.mapKeys { it.key.path }
        val count = BundleFile.verifyNodes(packed, serialized)
        if (count < base.nodes.size) throw UnityFormatException("Merged bundle lost files")
        return packed
    }

    /** Android Mods carry the actual Material/Sprite as well as the texture.
     * A saved delta may predate a game update that added or removed a split
     * mask. Move the linked objects together without decoding ETC or ASTC. */
    private fun textureDependencies(base: SerializedFile, mod: SerializedFile, changed: Set<Long>): Map<Long, Long> {
        if (changed.isEmpty() || mod.objects.none { it.classId == ClassId.TEXTURE_2D && it.pathId in changed }) return emptyMap()
        fun binding(parsed: ParsedObject): Pair<Long, Long>? {
            if (parsed.tree == null) return null
            fun local(p: Map<String, Any?>?): Long? = if (p == null) 0L else p.long("m_PathID").takeIf { p.long("m_FileID") == 0L }
            if (parsed.info.classId == ClassId.SPRITE) {
                val rd = parsed.value.map("m_RD") ?: return null
                return (local(rd.map("texture")) ?: return null) to (local(rd.map("alphaTexture")) ?: return null)
            }
            val envs = parsed.value.map("m_SavedProperties")?.list("m_TexEnvs") ?: return null
            var colour = 0L
            var mask = 0L
            for (item in envs) {
                @Suppress("UNCHECKED_CAST")
                val pair = item as? Map<String, Any?> ?: continue
                val texture = pair.map("second")?.map("m_Texture")
                when (pair.string("first")) {
                    "_MainTex" -> colour = local(texture) ?: return null
                    "_AlphaTex" -> mask = local(texture) ?: return null
                }
            }
            return colour to mask
        }
        val byId = base.objects.associateBy { it.pathId }
        val links = mutableMapOf<Long, Long>()
        for (obj in mod.objects) {
            if (obj.classId != ClassId.MATERIAL && obj.classId != ClassId.SPRITE) continue
            val src = ParsedObject(mod, obj)
            val (colour, mask) = binding(src) ?: continue
            if (colour == 0L || colour !in changed) continue
            val original = byId[obj.pathId] ?: continue
            if (original.classId != obj.classId) continue
            val dst = ParsedObject(base, original)
            val (oldColour, oldMask) = binding(dst) ?: continue
            if (colour != oldColour || oldMask == mask || src.name != dst.name) continue
            if (mask != 0L && mod.objectByPathId(mask)?.classId != ClassId.TEXTURE_2D) continue
            links[obj.pathId] = mask
        }
        return links
    }

    private fun pairFiles(base: BundleFile, mod: BundleFile): List<Pair<BundleNode, BundleNode>> {
        val baseFiles = base.serializedNodes
        val modFiles = mod.serializedNodes
        val pairs = ArrayList<Pair<BundleNode, BundleNode>>()
        for (modNode in modFiles) {
            val match = baseFiles.firstOrNull { it.path.equals(modNode.path, ignoreCase = true) }
            if (match != null) pairs += match to modNode
        }
        if (pairs.isEmpty() && baseFiles.size == 1 && modFiles.size == 1) pairs += baseFiles[0] to modFiles[0]
        return pairs
    }

    private class Diff(val changed: Set<Long>, val replaced: Int, val added: Int, val identical: Int)

    private fun diff(mod: SerializedFile, modResources: Map<String, ByteArray>, base: SerializedFile, baseResources: Map<String, ByteArray>,
                     codec: TextureCodec, index: IndexedBundle? = null): Diff {
        val baseIds = base.objects.associateBy { it.pathId }
        val changed = LinkedHashSet<Long>()
        var replaced = 0
        var added = 0
        var identical = 0
        for (obj in mod.objects) {
            if (obj.classId == ClassId.ASSET_BUNDLE) continue
            val original = baseIds[obj.pathId]
            when {
                original == null -> {
                    changed += obj.pathId
                    added++
                }
                original.classId != obj.classId -> {
                    changed += obj.pathId
                    replaced++
                }
                unchanged(mod, obj, modResources, base, original, baseResources, index) -> identical++
                else -> {
                    changed += obj.pathId
                    replaced++
                }
            }
        }
        if (base.targetPlatform == 13 && changed.isNotEmpty()) {
            for (obj in mod.objects) {
                if (obj.classId != ClassId.TEXTURE_2D || obj.pathId !in changed ||
                    baseIds[obj.pathId]?.classId != ClassId.TEXTURE_2D) continue
                if (sameArtwork(mod, obj, modResources, base, baseResources, codec, index)) {
                    changed -= obj.pathId
                    identical++
                    replaced--
                }
            }
        }
        return Diff(changed, replaced, added, identical)
    }

    /** Whether [base] has the object of the mod already, in all that matters to the game. */
    private fun unchanged(mod: SerializedFile, obj: ObjectInfo, modResources: Map<String, ByteArray>,
                          base: SerializedFile, original: ObjectInfo, baseResources: Map<String, ByteArray>, index: IndexedBundle? = null): Boolean = when {
        // Equal headers can still point at different pixels.
        StreamRefs.mayHaveStreams(obj.classId) -> sameContent(mod, obj, modResources, base, original, baseResources, index)
        original.contentEquals(obj) -> true
        base.targetPlatform == 13 && obj.classId == ClassId.MONO_BEHAVIOUR -> runCatching {
            val left = ParsedObject(mod, obj)
            val right = ParsedObject(base, original)
            left.type?.scriptId.contentEquals(right.type?.scriptId) && SpineDefaults.same(left.value, right.value)
        }.getOrDefault(false)
        else -> false
    }

    private fun sameArtwork(mod: SerializedFile, obj: ObjectInfo, modResources: Map<String, ByteArray>,
                            base: SerializedFile, baseResources: Map<String, ByteArray>, codec: TextureCodec, index: IndexedBundle?): Boolean {
        val incoming = ParsedObject(mod, obj)
        val original = ParsedObject(base, base.objectByPathId(obj.pathId) ?: return false)
        if (incoming.tree == null || original.tree == null) return false
        val left = incoming.metadata
        val right = original.metadata
        if (left.string("m_Name").isBlank() || left.string("m_Name") != right.string("m_Name")) return false
        val width = left.int("m_Width")
        val height = left.int("m_Height")
        val format = left.int("m_TextureFormat")
        val sameSize = width == right.int("m_Width") && height == right.int("m_Height")
        if (sameSize && format == right.int("m_TextureFormat")) return false
        val name = AssetBundleInfo.read(mod)?.name ?: return false
        // Check geometry and the stock index before fetching a large image.
        val known = codec.stock?.covers(name, obj.pathId, left.string("m_Name"), format, width, height) == true
        if (!known && (!sameSize || left["m_ColorSpace"] != right["m_ColorSpace"] ||
                left["m_TextureSettings"] != right["m_TextureSettings"])) return false
        fun incomingTexture() = Textures.extract(mod, obj.pathId, if (index == null) modResources else emptyMap(), emptyMap(), index)
        if (known) return checkNotNull(codec.stock).contains(name, incomingTexture() ?: return false)
        val b = Textures.extract(base, obj.pathId, baseResources) ?: return false
        if (format == TextureFormat.RGBA32 && index != null) {
            index.sameRgba(obj.pathId, width, height, codec.pixels(b) ?: return false)?.let { return it }
        }
        return PageSource(incomingTexture() ?: return false, null, false).shows(PageSource(b, null, false), codec)
    }

    private fun sameContent(
        modFile: SerializedFile, mod: ObjectInfo, modResources: Map<String, ByteArray>,
        baseFile: SerializedFile, base: ObjectInfo, baseResources: Map<String, ByteArray>,
        index: IndexedBundle?,
    ): Boolean = runCatching {
        digest(modFile, mod, modResources, index).contentEquals(digest(baseFile, base, baseResources))
    }.getOrDefault(false)

    private fun digest(file: SerializedFile, obj: ObjectInfo, resources: Map<String, ByteArray>, index: IndexedBundle? = null): ByteArray {
        val parsed = ParsedObject(file, obj)
        val md = MessageDigest.getInstance("SHA-1")
        fun raw(): ByteArray {
            val span = index?.originalObject(obj.pathId)
            if (span != null) index.updateDigest(span, md) else obj.updateDigest(md)
            return md.digest()
        }
        val tree = parsed.tree ?: return raw()
        val value = parsed.metadata
        val refs = StreamRefs.find(tree.root, value)
        if (refs.all { it.offset == 0L && it.path.isEmpty() && it.size == 0L }) return raw()
        for (ref in refs) {
            val data = resources[ref.nodeName]
            if (index != null && data != null && ref.size > 0) {
                index.updateDigest(StreamRange(ref.nodeName, ref.offset, ref.size), md)
            } else if (ref.size > 0 && data != null && ref.offset + ref.size <= data.size) {
                md.update(data, ref.offset.toInt(), ref.size.toInt())
            }
            ref.offset = 0
            ref.path = ""
        }
        md.update(TypeTreeValues.write(tree, value, file.bigEndian, obj.dataSize))
        return md.digest()
    }

    /** Pending stream payload of an object, written when resources are rebuilt. */
    private class Streams(val payloads: List<ByteRegion?>)

    private class Override(val tree: TypeTree, val value: MutableMap<String, Any?>, val streams: Streams?)

    /** New textures stay in memory until the file is written, next to everything it keeps. */
    private class TextureBudget {
        private var remaining = minOf(192L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 4)
        fun fits(bytes: Long) = bytes <= remaining
        fun reserve(bytes: Long) {
            if (!fits(bytes)) throw UnityFormatException("Texture conversion exceeds memory budget", reason = FormatReason.MEMORY)
            remaining -= bytes
        }
    }

    /** One SerializedFile of the output, collecting changes from all layers. */
    private class Target(val node: BundleNode, val original: SerializedFile, val baseResources: Map<String, ByteArray>,
                         private val codec: TextureCodec = TextureCodec(), private val budget: TextureBudget = TextureBudget(),
                         private val index: IndexedBundle? = null) {
        val parts by lazy { BundleParts.read(original) }
        val originalIds by lazy { original.objects.mapTo(hashSetOf()) { it.pathId } }
        val sf: SerializedFile = original.editableCopy()
        val cabName: String = node.path
        val touched = HashSet<Long>()
        /** Sprites that only follow their picture; no Mod asked for them. */
        val fitted = HashSet<Long>()
        val restreamed = HashSet<Long>()
        val overrides = HashMap<Long, Override>()
        /** Pages taken from a PC Mod or a prepared picture, by both of their textures. They stay as they were
         * stored until the end: the enlargement starts from the best source, and nothing is converted twice. */
        private val borrowed = HashMap<Long, Pair<Page, PageSource>>()
        /** Width of each enlarged page before that, which a Mod's own Sprite still reckons with. */
        private val grown = HashMap<Long, Int>()
        val enhanced get() = grown.size
        var unfit = 0
            private set
        var changed = false
        /** Objects were taken out, and with them goes what they streamed. */
        private var trimmed = false
        private val released = HashSet<Long>()
        private val claimed = HashSet<Long>()

        /**
         * Lets the game's objects go that only the assets of [swap] used. Returns what the mod has to bring
         * because a part changed before let go of it.
         */
        fun release(swap: PrefabSwap): Set<Long> {
            val own = swap.members.values.flatMapTo(hashSetOf()) { it }
            val lost = own.filterTo(hashSetOf()) { it in released }
            claimed += own
            val gone = swap.gone - claimed
            if (gone.isNotEmpty()) {
                borrowed.values.removeAll { (page, _) -> page.ids.any(gone::contains) }
                overrides.keys.removeAll(gone)
                sf.objects.removeAll { it.pathId in gone }
                released += gone
                trimmed = true
                changed = true
            }
            return lost
        }

        /** Nodes of two versions of a prefab must never end up in one tree. */
        fun verifyNodes() {
            if (released.isNotEmpty() || sf.objects.any { it.pathId in touched && PrefabSwap.isNode(it.classId) }) PrefabSwap.verify(sf)
        }

        /** Resolve only winning replacements against the pristine object, never a previous layer. */
        fun matchSkeletonVersions() {
            for (obj in sf.objects) {
                if (obj.classId != ClassId.TEXT_ASSET || obj.pathId !in touched) continue
                val base = original.objectByPathId(obj.pathId)?.takeIf { it.classId == ClassId.TEXT_ASSET } ?: continue
                val sourceTree = original.typeOf(base)?.typeTree ?: continue
                val tree = sf.typeOf(obj)?.typeTree ?: continue
                val pristine = TypeTreeValues.read(sourceTree, base, original.bigEndian, "m_Script")["m_Script"] as? ByteRegion ?: continue
                val value = TypeTreeValues.read(tree, obj, sf.bigEndian, "m_Script")
                val script = value["m_Script"] as? ByteRegion ?: continue
                value["m_Script"] = SkeletonVersion.forGame(script, pristine) ?: continue
                obj.data = TypeTreeValues.write(tree, value, sf.bigEndian, obj.dataSize)
            }
        }

        fun serialize(verifyOriginal: Boolean = false): List<ByteRegion> {
            val bytes = sf.segments()
            if (verifyOriginal) verifyLayout(bytes)
            sf.objects.clear()
            overrides.clear()
            return bytes
        }

        /** Check the written table and every untouched object before packing.
         * verifyNodes then checks the decompressed bytes against these exact segments. */
        private fun verifyLayout(parts: List<ByteRegion>) {
            val remaining = original.objects.associateByTo(HashMap()) { it.pathId }
            val header = parts.first().bytes
            var offset = header.size
            var count = 0
            SerializedFile.inspectLayout(header, parts.sumOf { it.size }) { id, start, size ->
                val current = sf.objects.getOrNull(count++)
                offset = (offset + 7) and -8
                if (current == null || current.pathId != id || start != offset || current.dataSize != size)
                    throw UnityFormatException("Invalid object layout for $id")
                offset += size
                val prior = remaining.remove(id)
                if (prior != null && id !in touched && id !in restreamed && !prior.contentEquals(current))
                    throw UnityFormatException("Object $id changed unexpectedly")
            }
            remaining.keys.removeAll(released)
            if (remaining.isNotEmpty()) throw UnityFormatException("Merged bundle lost object ${remaining.keys.first()}")
            if (count != sf.objects.size) throw UnityFormatException("Object count mismatch after merge")
        }

        /** Leaves only [ids] in the file, listed under the containers that make up the parts [keys]. */
        fun keepOnly(ids: Set<Long>, bundle: String, keys: Set<String>) {
            val holder = sf.objects.singleOrNull { it.classId == ClassId.ASSET_BUNDLE } ?: throw UnityFormatException("Missing containers")
            val table = ParsedObject(sf, holder)
            val tree = table.tree ?: throw UnityFormatException("Missing type tree")
            val containers = table.value.list("m_Container") ?: throw UnityFormatException("Missing containers")
            containers.retainAll { item ->
                @Suppress("UNCHECKED_CAST")
                val pair = item as Map<String, Any?>
                val asset = pair.map("second")?.map("asset")
                asset != null && asset.int("m_FileID") == 0 && BundleParts.key(bundle, pair.string("first").lowercase()) in keys
            }
            packPreloads(table.value)
            holder.data = TypeTreeValues.write(tree, table.value, sf.bigEndian, holder.dataSize)
            sf.objects.retainAll { it.pathId in ids || it.classId == ClassId.ASSET_BUNDLE }
            if (sf.objects.any { StreamRefs.mayHaveStreams(it.classId) && sf.typeOf(it)?.typeTree == null }) throw UnityFormatException("Missing type tree")
            trimmed = true
        }

        private fun current(id: Long): TextureData? {
            val override = overrides[id] ?: return Textures.extract(sf, id, baseResources)
            val value = override.value
            val data = override.streams?.payloads?.singleOrNull() ?: when (val inline = value["image data"]) {
                is ByteRegion -> inline
                is ByteArray -> ByteRegion(inline)
                else -> return null
            }
            val (width, height, format) = listOf("m_Width", "m_Height", "m_TextureFormat").map(value::int)
            return TextureData(id, value.string("m_Name"), width, height, format, Textures.pixels(data, width, height, format))
        }

        fun install(page: Page, source: PageSource) {
            // Report an unusable target before another layer builds on it.
            for (id in page.ids) texture(id)
            val entry = page to source
            for (id in page.ids) {
                borrowed[id] = entry
                touched += id
            }
            changed = true
        }

        /** @param colourOnly leaves the mask alone: other pages use it as well. */
        fun install(page: Page, packed: PackedPage, colourOnly: Boolean = false) {
            budget.reserve(packed.bytes)
            installTexture(page.id, packed.width, packed.height, packed.format, packed.levels, ByteRegion(packed.color))
            if (!colourOnly) page.mask?.let {
                installTexture(it, packed.width, packed.height, packed.maskFormat, packed.levels, ByteRegion(checkNotNull(packed.mask)))
            }
        }

        private fun texture(id: Long): Pair<TypeTree, MutableMap<String, Any?>> {
            val obj = sf.objectByPathId(id) ?: throw UnityFormatException("Missing texture $id")
            val tree = sf.typeOf(obj)?.typeTree ?: throw UnityFormatException("Missing texture tree $id")
            val v = overrides[id]?.value ?: ParsedObject(sf, obj).metadata
            if ("image data" !in v || "m_TextureFormat" !in v || v.int("m_ImageCount") > 1 ||
                v.int("m_TextureDimension") !in setOf(0, 2) || StreamRefs.find(tree.root, v).size > 1)
                throw UnityFormatException("Unsupported Texture2D layout $id")
            return tree to v
        }

        private fun installTexture(id: Long, width: Int, height: Int, format: Int, levels: Int, own: ByteRegion) {
            val (tree, v) = texture(id)
            // The levels that are left out are zeros, which the game reads and never shows.
            val whole = if (levels > 1) TextureFormat.chain(format, width, height) ?: 0 else 0
            val data = if (whole <= own.size) own else ByteRegion(ByteArray(Math.toIntExact(whole)).also {
                System.arraycopy(own.bytes, own.offset, it, 0, own.size)
            })
            borrowed.remove(id)
            v["m_Width"] = width.toLong()
            v["m_Height"] = height.toLong()
            v["m_TextureFormat"] = format.toLong()
            v["m_CompleteImageSize"] = data.size.toLong()
            v["m_MipCount"] = levels.toLong()
            v["m_MipMap"] = levels > 1
            v["m_MipsStripped"] = 0L
            v["m_StreamingMipmaps"] = false
            v["m_PlatformBlob"] = ByteArray(0)
            // An enlarged page is mostly drawn smaller than it is. Blend towards the size the game ships.
            if (levels > 1) v.map("m_TextureSettings")?.set("m_FilterMode", TRILINEAR)
            val ref = StreamRefs.find(tree.root, v).singleOrNull()
            val streams = if (ref != null && ref.size > 0) {
                ref.size = data.size.toLong()
                v["image data"] = ByteArray(0)
                Streams(listOf(data))
            } else {
                v["image data"] = data
                null
            }
            overrides[id] = Override(tree, v, streams)
            touched += id
            changed = true
        }

        private fun source(page: Page): PageSource? = borrowed[page.id]?.second ?: page.source(::current)

        /** Installs what is ready and returns what is not. With [survey] it only tells. */
        fun enhance(excludedParts: Set<String>, survey: Boolean): List<HdJob> {
            val ready = codec.hd ?: return emptyList()
            if (sf.targetPlatform != 13) return emptyList()
            val layout = Pages(sf, baseResources)
            // A part the game no longer has cannot be told apart from the others any more.
            val left: (Long) -> Boolean = if (excludedParts.isEmpty()) { _ -> false } else {
                val known = parts ?: return emptyList()
                known.keeper(if ("*" in excludedParts) excludedParts else excludedParts.intersect(known.objects.keys)) ?: return emptyList()
            }
            val waiting = ArrayList<HdJob>()
            for (page in layout.entries.values.sortedByDescending { it.ids.any(touched::contains) }) {
                if (!page.scalable || page.mask in layout.shared || page.ids.any(left)) continue
                val source = source(page) ?: continue
                val job = page.enlargement(source) ?: continue
                val packed = ready.lookup(job)
                when {
                    packed == null -> waiting += job
                    survey -> continue
                    !budget.fits(packed.bytes) -> unfit++
                    else -> {
                        install(page, packed)
                        grown[page.id] = source.color.width
                    }
                }
            }
            return waiting
        }

        /** Whatever is still stored the way a PC reads it becomes ASTC. Formats of a phone are taken over as they are. */
        fun convertTextures() {
            for ((page, source) in borrowed.values.distinct()) {
                val textures = listOfNotNull(source.color, source.mask)
                if ((source.mask == null) == (page.mask == null) && textures.all { TextureFormat.isMobile(it.format) }) {
                    fun take(id: Long, tex: TextureData) {
                        val region = ByteRegion(tex.region.bytes, tex.region.offset, checkNotNull(tex.mipSize))
                        installTexture(id, tex.width, tex.height, tex.format, 1, region)
                    }
                    take(page.id, source.color)
                    page.mask?.let { take(it, checkNotNull(source.mask)) }
                } else {
                    install(page, convert(source, page.mask != null))
                }
            }
            borrowed.clear()
            if (sf.targetPlatform != 13) return
            // Some Android AB editors put BC blocks directly inside an Android header.
            for (obj in sf.objects) {
                if (obj.classId != ClassId.TEXTURE_2D || obj.pathId !in touched) continue
                val override = overrides[obj.pathId]
                val v = override?.value ?: ParsedObject(sf, obj).metadata
                // Others store a whole `.astc` file, header and all.
                if (TextureFormat.astcBlock(v.int("m_TextureFormat")) != null) {
                    val stored = override?.streams?.payloads?.singleOrNull() ?: when (val inline = v["image data"]) {
                        is ByteRegion -> inline
                        is ByteArray -> ByteRegion(inline)
                        else -> continue
                    }
                    Textures.unwrapAstc(stored, v.int("m_Width"), v.int("m_Height"))?.let { (format, pixels) ->
                        installTexture(obj.pathId, v.int("m_Width"), v.int("m_Height"), format, 1, pixels)
                    }
                    continue
                }
                if (!v.int("m_TextureFormat").isDesktopBlock()) continue
                val tex = current(obj.pathId) ?: throw UnityFormatException("Missing BC texture ${obj.pathId}")
                val packed = convert(PageSource(tex, null, false), false)
                budget.reserve(packed.bytes)
                installTexture(tex.pathId, packed.width, packed.height, packed.format, 1, ByteRegion(packed.color))
            }
        }

        private fun convert(source: PageSource, split: Boolean): PackedPage {
            source.raster()?.use { return it.encode(split) }
            return source.pixels(codec)?.pack(split) ?: throw UnityFormatException("Unsupported BC texture ${source.color.name}")
        }

        /**
         * Sprites whose page was replaced or enlarged. One the Mod brought itself stays the author's and
         * only follows an enlargement. The game's own shows the whole new picture, at any size.
         */
        fun fitSprites() {
            if (sf.targetPlatform != 13) return
            val pages = sf.objects.filter { it.classId == ClassId.TEXTURE_2D && it.pathId in touched }.mapTo(hashSetOf()) { it.pathId }
            if (pages.isEmpty()) return
            for (obj in sf.objects) {
                if (obj.classId != ClassId.SPRITE) continue
                val sprite = ParsedObject(sf, obj).takeIf { it.tree != null } ?: continue
                val page = SpriteFit.page(sprite.value)?.takeIf { it in pages } ?: continue
                if (SpriteFit.rigid(sprite.value)) continue
                val width = current(page)?.width ?: continue
                val own = obj.pathId in touched
                val expected = if (own) grown[page] ?: width
                    else original.objectByPathId(page)?.let { ParsedObject(original, it).metadata.int("m_Width") } ?: continue
                if (own && width == expected) continue
                if (width != expected) SpriteFit.follow(sprite.value, width, expected)
                if (!own) SpriteFit.whole(sprite.value)
                obj.data = sprite.encode()
                touched += obj.pathId
                if (!own) fitted += obj.pathId
            }
        }

        fun put(info: ObjectInfo) {
            // A later layer replaces one texture of a page taken before: the other one is still wanted.
            borrowed[info.pathId]?.let { (page, source) ->
                install(page, convert(source, page.mask != null))
                overrides.remove(info.pathId)
            }
            val index = sf.objects.indexOfFirst { it.pathId == info.pathId }
            if (index >= 0) {
                sf.objects[index] = info
            } else {
                // Keep the table sorted the way Unity writes it.
                val sorted = sf.objects.zipWithNext().all { (a, b) -> a.pathId <= b.pathId }
                if (sorted) {
                    val at = sf.objects.indexOfFirst { it.pathId > info.pathId }.let { if (it < 0) sf.objects.size else it }
                    sf.objects.add(at, info)
                } else {
                    sf.objects += info
                }
            }
            touched += info.pathId
            released -= info.pathId
            changed = true
        }

        /**
         * Rewrites stream data. When every stream-bearing object can be parsed the resource files are
         * rebuilt from the objects that still use them; otherwise new data is appended.
         */
        fun finish(): Map<String, List<ByteRegion>> {
            val streamObjects = sf.objects.filter { StreamRefs.mayHaveStreams(it.classId) }
            val needsWork = trimmed || overrides.values.any { it.streams != null } || streamObjects.any { it.pathId in overrides }
            if (!needsWork) {
                for ((pid, override) in overrides) encodeOverride(pid, override)
                return emptyMap()
            }
            val compact = streamObjects.all { sf.typeOf(it)?.typeTree != null }
            // Share the original and replacement ranges with the block writer. Even
            // a fully repacked .resS needs only its alignment gaps allocated here.
            class Layout(var size: Long = 0, val parts: ArrayList<ByteRegion> = ArrayList())
            val layouts = LinkedHashMap<String, Layout>()
            val padding = ByteArray(STREAM_ALIGNMENT)
            for ((name, data) in baseResources) {
                // Keep original nodes, even if nothing points into them any more.
                val layout = Layout()
                layouts[name] = layout
                if (!compact) {
                    layout.parts += ByteRegion(data)
                    layout.size = data.size.toLong()
                }
            }
            fun place(ext: String, payload: ByteRegion): Pair<String, Long> {
                val name = resourceName(ext)
                val layout = layouts.getOrPut(name) { Layout() }
                val offset = (layout.size + STREAM_ALIGNMENT - 1) / STREAM_ALIGNMENT * STREAM_ALIGNMENT
                if (offset > layout.size) layout.parts += ByteRegion(padding, 0, (offset - layout.size).toInt())
                layout.parts += payload
                layout.size = offset + payload.size
                if (layout.size > Int.MAX_VALUE - 64) throw UnityFormatException("Resource file $name too large")
                return name to offset
            }
            for (obj in streamObjects) {
                val override = overrides[obj.pathId]
                if (override != null) {
                    val refs = StreamRefs.find(override.tree.root, override.value)
                    val payloads = override.streams?.payloads.orEmpty()
                    refs.forEachIndexed { i, ref ->
                        if (ref.size <= 0) return@forEachIndexed
                        val payload = payloads.getOrNull(i)
                            ?: throw UnityFormatException("Stream data of object ${obj.pathId} is missing")
                        val (name, offset) = place(extensionOf(ref.nodeName), payload)
                        ref.offset = offset
                        ref.path = "archive:/$cabName/$name"
                    }
                    continue
                }
                if (!compact) continue
                val type = sf.typeOf(obj)?.typeTree ?: continue
                val value = TypeTreeValues.read(type, obj, sf.bigEndian, borrowImageData = true)
                val refs = StreamRefs.find(type.root, value)
                if (refs.none { it.size > 0 }) continue
                for (ref in refs) {
                    if (ref.size <= 0) continue
                    val source = baseResources[ref.nodeName] ?: continue
                    val payload = if (index != null) ByteRegion(index.bytes(StreamRange(ref.nodeName, ref.offset, ref.size)))
                    else {
                        if (ref.offset < 0 || ref.offset > source.size - ref.size) throw UnityFormatException("Stream outside ${ref.nodeName}")
                        ByteRegion(source, ref.offset.toInt(), ref.size.toInt())
                    }
                    val (name, offset) = place(extensionOf(ref.nodeName), payload)
                    ref.offset = offset
                    ref.path = "archive:/$cabName/$name"
                }
                val encoded = TypeTreeValues.write(type, value, sf.bigEndian, obj.dataSize)
                if (!obj.contentEquals(encoded, 0, encoded.size)) {
                    obj.data = encoded
                    restreamed += obj.pathId
                }
            }
            for ((pid, override) in overrides) encodeOverride(pid, override)
            return layouts.mapValues { it.value.parts }
        }

        private fun encodeOverride(pid: Long, override: Override) {
            val obj = sf.objects.first { it.pathId == pid }
            obj.data = TypeTreeValues.write(override.tree, override.value, sf.bigEndian, obj.dataSize)
        }

        private fun extensionOf(nodeName: String): String {
            val dot = nodeName.lastIndexOf('.')
            return if (dot >= 0) nodeName.substring(dot) else ".resS"
        }

        private fun resourceName(ext: String): String {
            val existing = baseResources.keys.firstOrNull { it.endsWith(ext, ignoreCase = true) && it.startsWith(cabName, ignoreCase = true) }
            return existing ?: "$cabName$ext"
        }
    }

    /** Copies objects of one mod file into a [Target]. */
    private class Transplant(val target: Target, val mod: SerializedFile, val modResources: Map<String, ByteArray>, val partial: Boolean) {
        val warnings = ArrayList<String>()
        private val externalMap = IntArray(mod.externals.size + 1)
        private var externalsDiffer = false
        private val scriptMap = HashMap<Int, Int>()

        init {
            for ((i, external) in mod.externals.withIndex()) {
                val found = target.sf.externals.indexOfFirst { it.key == external.key }
                // Selected objects have already had every external reference checked.
                // Do not add dependencies used exclusively by unselected prefabs.
                if (partial && found < 0) continue
                val index = if (found >= 0) {
                    found
                } else {
                    target.sf.externals += FileIdentifier(external.tempEmpty, external.guid.copyOf(), external.type, external.pathName)
                    target.changed = true
                    target.sf.externals.lastIndex
                }
                externalMap[i + 1] = index + 1
                if (index != i) externalsDiffer = true
            }
        }

        private fun mapFile(fileId: Int): Int = if (fileId <= 0 || fileId >= externalMap.size) fileId else externalMap[fileId]

        private fun scriptIndex(modIndex: Int): Int {
            if (modIndex < 0) return modIndex
            return scriptMap.getOrPut(modIndex) {
                val script = mod.scriptTypes.getOrNull(modIndex) ?: return@getOrPut -1
                val file = mapFile(script.fileIndex)
                val found = target.sf.scriptTypes.indexOfFirst { it.fileIndex == file && it.pathId == script.pathId }
                if (found >= 0) {
                    found
                } else {
                    target.sf.scriptTypes += LocalObjectIdentifier(file, script.pathId)
                    target.sf.scriptTypes.lastIndex
                }
            }
        }

        /** Returns true when the object was converted between type layouts. */
        fun apply(obj: ObjectInfo): Boolean {
            val modType = mod.typeOf(obj) ?: throw UnityFormatException("Object ${obj.pathId} has no type")
            val types = target.sf.types
            var converted = false
            val exact = types.indexOfFirst { it.classId == modType.classId && it.isStripped == modType.isStripped &&
                it.scriptId.contentEqualsNullable(modType.scriptId) && it.oldTypeHash.contentEqualsNullable(modType.oldTypeHash) }
            val typeIndex: Int
            var targetTree: TypeTree? = modType.typeTree
            if (exact >= 0) {
                typeIndex = exact
                targetTree = types[exact].typeTree ?: modType.typeTree
            } else {
                val similar = types.indexOfFirst {
                    it.classId == modType.classId && (modType.classId != ClassId.MONO_BEHAVIOUR || it.scriptId.contentEqualsNullable(modType.scriptId))
                }
                if (similar >= 0 && types[similar].typeTree != null && modType.typeTree != null) {
                    typeIndex = similar
                    targetTree = types[similar].typeTree
                    converted = true
                } else {
                    val copy = modType.copy()
                    copy.scriptTypeIndex = scriptIndex(modType.scriptTypeIndex)
                    if (!target.sf.enableTypeTree) copy.typeTree = null
                    types += copy
                    typeIndex = types.lastIndex
                    target.changed = true
                }
            }

            val hasStreams = StreamRefs.mayHaveStreams(obj.classId)
            val needsParse = converted || hasStreams || externalsDiffer
            // A small selected object must not retain a whole layer's inline textures.
            val payload = if (partial && obj.dataSize < obj.payload.bytes.size / 2) ByteRegion(obj.data) else obj.payload
            val info = ObjectInfo(obj.pathId, if (mod.version >= 16 && target.sf.version >= 16) typeIndex else obj.typeIndex, modType.classId, payload)
            if (target.sf.version < 16) info.classId = obj.classId
            val sourceTree = modType.typeTree
            var value: MutableMap<String, Any?>? = null
            if (needsParse && sourceTree != null) {
                value = try {
                    TypeTreeValues.read(sourceTree, obj, mod.bigEndian, borrowImageData = !converted)
                } catch (e: UnityFormatException) {
                    if (converted || hasStreams) throw e
                    null
                }
            }
            if (value == null || sourceTree == null) {
                if (converted) throw UnityFormatException("Cannot convert ${ClassId.name(obj.classId)} without a type tree")
                if (hasStreams && needsParse) throw UnityFormatException("${ClassId.name(obj.classId)} ${obj.pathId} needs a type tree")
                if (externalsDiffer) warnings += "unmapped-references:${obj.pathId}"
                target.overrides.remove(obj.pathId)
                target.put(info)
                return false
            }
            if (externalsDiffer) TypeTreeValues.remapPointers(sourceTree.root, value) { f, p -> mapFile(f) to p }
            var payloads: List<ByteRegion?> = emptyList()
            if (hasStreams) {
                payloads = StreamRefs.find(sourceTree.root, value).map { ref ->
                    if (ref.size <= 0) {
                        null
                    } else {
                        val data = modResources[ref.nodeName]
                            ?: throw UnityFormatException("Mod stream file ${ref.nodeName} is missing")
                        if (ref.offset < 0 || ref.offset + ref.size > data.size) throw UnityFormatException("Mod stream outside ${ref.nodeName}")
                        val offset = ref.offset.toInt()
                        val length = ref.size.toInt()
                        // A small selected texture must not pin the other outfits' entire .resS.
                        if (partial && length < data.size / 2) ByteRegion(data.copyOfRange(offset, offset + length))
                        else ByteRegion(data, offset, length)
                    }
                }
            }
            var tree: TypeTree = sourceTree
            if (converted && targetTree != null) {
                @Suppress("UNCHECKED_CAST")
                value = TypeConverter.convert(sourceTree.root, value, targetTree.root) as MutableMap<String, Any?>
                tree = targetTree
                val refs = StreamRefs.find(tree.root, value)
                if (refs.size != payloads.size) {
                    throw UnityFormatException("Stream layout of ${ClassId.name(obj.classId)} changed between versions")
                }
            }
            val streams = if (payloads.any { it != null }) Streams(payloads) else null
            // Embedded textures without a stream need no deferred offset patch.
            // Keep only the serialized form instead of retaining their decoded tree.
            if (streams == null) {
                if (converted || externalsDiffer && TypeTreeValues.containsPointer(sourceTree.root))
                    info.data = TypeTreeValues.write(tree, value, target.sf.bigEndian, obj.dataSize)
                target.overrides.remove(obj.pathId)
            } else {
                target.overrides[obj.pathId] = Override(tree, value, streams)
            }
            target.put(info)
            return converted
        }

        /**
         * Lists the assets of [swap] the way the mod does. Their root can have another number than the game's,
         * and an asset still listed by the old one would never show what the mod brings.
         */
        fun swapContainers(swap: PrefabSwap) {
            val baseHolder = target.sf.objects.firstOrNull { it.classId == ClassId.ASSET_BUNDLE } ?: throw UnityFormatException("Missing game containers")
            val tree = target.sf.typeOf(baseHolder)?.typeTree ?: throw UnityFormatException("Missing type tree")
            val value = target.overrides[baseHolder.pathId]?.value ?: TypeTreeValues.read(tree, baseHolder, target.sf.bigEndian)
            val containers = value.list("m_Container") ?: throw UnityFormatException("Missing game containers")
            val preload = value.list("m_PreloadTable") ?: throw UnityFormatException("Missing preload table")
            val info = AssetBundleInfo.read(mod) ?: throw UnityFormatException("Missing mod containers")
            fun pptr(file: Int, path: Long): MutableMap<String, Any?> = linkedMapOf("m_FileID" to file.toLong(), "m_PathID" to path)
            val incoming = info.containers.groupBy { it.path.lowercase() }.filterKeys { it in swap.paths }
            val known = info.preload.mapNotNullTo(hashSetOf()) { (file, id) -> id.takeIf { file == 0 } }
            val placed = HashSet<String>()
            val listed = ArrayList<Any?>()
            for (item in containers) {
                @Suppress("UNCHECKED_CAST")
                val path = (item as Map<String, Any?>).string("first")
                val entries = incoming[path.lowercase()]
                if (entries == null) listed += item
                else if (placed.add(path.lowercase())) for (entry in entries) {
                    val slice = info.preloadOf(entry).mapTo(linkedSetOf()) { (file, id) -> mapFile(file) to id }
                    // Some tools add objects without listing them; the game then loads them late, if at all.
                    swap.members[path.lowercase()].orEmpty().filter { it !in known }.mapTo(slice) { 0 to it }
                    listed += linkedMapOf(
                        "first" to UnityString.of(path),
                        "second" to linkedMapOf(
                            "preloadIndex" to preload.size.toLong(),
                            "preloadSize" to slice.size.toLong(),
                            "asset" to pptr(mapFile(entry.fileId), entry.pathId),
                        ),
                    )
                    slice.forEach { (file, id) -> preload += pptr(file, id) }
                }
            }
            containers.clear()
            containers.addAll(listed)
            packPreloads(value)
            target.overrides[baseHolder.pathId] = Override(tree, value, null)
            target.touched += baseHolder.pathId
            target.changed = true
        }

        /**
         * A figure of the stories has a list of faces, its body last, and the scripts ask for them by number. One drawn
         * for an older version can have fewer than the scripts ask for now; its own first picture stands in for those.
         */
        fun fillFaces(swap: PrefabSwap) {
            fun groups(file: SerializedFile, ids: Set<Long>): List<Pair<ParsedObject, MutableList<Any?>>> = file.objects.mapNotNull { obj ->
                if (obj.classId != ClassId.MONO_BEHAVIOUR || obj.pathId !in ids) return@mapNotNull null
                val parsed = ParsedObject(file, obj).takeIf { it.tree?.root?.children?.any { field -> field.name == FACES } == true } ?: return@mapNotNull null
                parsed.value.list(FACES)?.let { parsed to it }
            }
            @Suppress("UNCHECKED_CAST")
            fun faces(group: Any?): MutableList<Any?>? = (group as? Map<String, Any?>)?.list("sprites")
            for (path in swap.paths) {
                val (own, mine) = groups(target.sf, swap.members[path].orEmpty()).singleOrNull() ?: continue
                val (_, game) = groups(target.original, swap.former[path].orEmpty()).singleOrNull() ?: continue
                if (mine.isEmpty()) continue
                var filled = false
                for ((i, group) in game.withIndex()) {
                    val wanted = faces(group)?.size ?: continue
                    if (i >= mine.size) {
                        @Suppress("UNCHECKED_CAST")
                        mine += LinkedHashMap(mine.first() as Map<String, Any?>).also { it["sprites"] = faces(it)?.toMutableList() }
                        filled = true
                    }
                    val list = faces(mine[i])?.takeIf { it.isNotEmpty() } ?: continue
                    val first = list.first()
                    while (list.size < wanted) {
                        list.add(list.size - 1, first)
                        filled = true
                    }
                }
                if (filled) own.info.data = own.encode()
            }
        }

        /** Adds container entries for new objects and refreshes preload slices of changed ones, but for the assets [swapped] already. */
        fun mergeAssetBundle(changed: Set<Long>, layerWarnings: MutableList<String>, added: Set<Long>, swapped: Set<String> = emptySet()) {
            val modAbObj = mod.objects.firstOrNull { it.classId == ClassId.ASSET_BUNDLE } ?: return
            val baseAbObj = target.sf.objects.firstOrNull { it.classId == ClassId.ASSET_BUNDLE } ?: return
            val modTree = mod.typeOf(modAbObj)?.typeTree
            val baseTree = target.sf.typeOf(baseAbObj)?.typeTree
            if (modTree == null || baseTree == null) {
                if (changed.any { id -> target.original.objects.none { it.pathId == id } }) layerWarnings += "new-objects-without-type-tree"
                return
            }
            val modValue = TypeTreeValues.read(modTree, modAbObj.data, mod.bigEndian)
            val modInfo = AssetBundleInfo.fromValue(modValue)
            val override = target.overrides[baseAbObj.pathId]
            val baseValue = override?.value ?: TypeTreeValues.read(baseTree, baseAbObj.data, target.sf.bigEndian)
            val containers = baseValue.list("m_Container") ?: return
            val preload = baseValue.list("m_PreloadTable") ?: return
            var modified = false

            fun pptr(file: Int, path: Long): MutableMap<String, Any?> = linkedMapOf("m_FileID" to file.toLong(), "m_PathID" to path)
            fun preloadSlice(index: Int, size: Int): List<Pair<Int, Long>> =
                (index until minOf(preload.size, index + size)).mapNotNull { i ->
                    @Suppress("UNCHECKED_CAST")
                    (preload[i] as? Map<String, Any?>)?.let { (it["m_FileID"] as Number).toInt() to it.long("m_PathID") }
                }

            for (entry in modInfo.containers) {
                if (entry.fileId != 0 || entry.path.lowercase() in swapped) continue
                val extendOnly = partial || entry.pathId !in changed
                if (extendOnly && added.isEmpty()) continue
                var slice = modInfo.preloadOf(entry).map { (f, p) -> mapFile(f) to p }
                if (extendOnly && slice.none { (f, p) -> f == 0 && p in added }) continue
                @Suppress("UNCHECKED_CAST")
                val existing = containers.firstOrNull { item ->
                    val pair = item as? Map<String, Any?> ?: return@firstOrNull false
                    pair.string("first") == entry.path && pair.map("second")?.map("asset")?.long("m_PathID") == entry.pathId
                } as MutableMap<String, Any?>?
                if (existing != null) {
                    val second = existing.map("second") ?: continue
                    val current = preloadSlice((second["preloadIndex"] as Number).toInt(), (second["preloadSize"] as Number).toInt())
                    // Never replace a partial merge's container or pull in unrelated dependencies.
                    if (extendOnly) slice = current + slice.filter { (f, p) -> f == 0 && p in added && (f to p) !in current }
                    if (current.toSet() == slice.toSet() || slice.isEmpty()) continue
                    second["preloadIndex"] = preload.size.toLong()
                    second["preloadSize"] = slice.size.toLong()
                } else {
                    if (extendOnly) continue
                    containers += linkedMapOf(
                        "first" to UnityString.of(entry.path),
                        "second" to linkedMapOf(
                            "preloadIndex" to preload.size.toLong(),
                            "preloadSize" to slice.size.toLong(),
                            "asset" to pptr(0, entry.pathId),
                        ),
                    )
                }
                slice.forEach { (f, p) -> preload += pptr(f, p) }
                modified = true
            }
            val deps = baseValue.list("m_Dependencies")
            if (!partial && deps != null) {
                val present = deps.map { it.toString() }.toMutableSet()
                for (dep in modInfo.dependencies) {
                    if (present.add(dep)) {
                        deps += UnityString.of(dep)
                        modified = true
                    }
                }
            }
            if (!modified) return
            @Suppress("UNCHECKED_CAST")
            containers.sortWith(compareBy { ((it as Map<String, Any?>)["first"] as? UnityString)?.text ?: "" })
            target.overrides[baseAbObj.pathId] = Override(baseTree, baseValue, null)
            target.touched += baseAbObj.pathId
            target.changed = true
        }
    }
}

/** Leaves only what the containers list in the preload table of an AssetBundle. Equal slices are kept once. */
private fun packPreloads(bundle: MutableMap<String, Any?>) {
    val preload = bundle.list("m_PreloadTable") ?: throw UnityFormatException("Missing preload table")
    val listed = ArrayList<Any?>()
    val moved = HashMap<Pair<Int, Int>, Int>()
    for (item in bundle.list("m_Container").orEmpty()) {
        @Suppress("UNCHECKED_CAST")
        val holder = (item as Map<String, Any?>).map("second")!!
        val from = holder.int("preloadIndex")
        val size = holder.int("preloadSize")
        holder["preloadIndex"] = if (size <= 0) 0L else moved.getOrPut(from to size) {
            listed.size.also { listed.addAll(preload.subList(from, minOf(preload.size, from + size))) }
        }.toLong()
    }
    bundle.map("m_MainAsset")?.let { main ->
        main["preloadIndex"] = 0L
        main["preloadSize"] = 0L
        main.map("asset")?.let { it["m_FileID"] = 0L; it["m_PathID"] = 0L }
    }
    preload.clear()
    preload.addAll(listed)
}

private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean =
    if (this == null || other == null) this == null && other == null else this.contentEquals(other)

/** Rewrites a value read with one type layout into another layout, matching fields by name. */
object TypeConverter {
    private val primitives = setOf(
        "SInt8", "UInt8", "char", "bool", "SInt16", "short", "UInt16", "unsigned short", "SInt32", "int", "Type*",
        "UInt32", "unsigned int", "SInt64", "long long", "UInt64", "unsigned long long", "FileSize", "float", "double",
    )

    private fun isArrayContainer(node: TypeTreeNode) = node.children.isNotEmpty() && (node.children[0].isArray || node.children[0].type == "Array")

    @Suppress("UNCHECKED_CAST")
    fun convert(from: TypeTreeNode, value: Any?, to: TypeTreeNode): Any? {
        if (to.type in primitives) {
            return when (to.type) {
                "float" -> (value as? Number)?.toFloat() ?: 0f
                "double" -> (value as? Number)?.toDouble() ?: 0.0
                "bool" -> value as? Boolean ?: ((value as? Number)?.toLong() ?: 0L) != 0L
                else -> when (value) {
                    is Number -> value.toLong()
                    is Boolean -> if (value) 1L else 0L
                    else -> 0L
                }
            }
        }
        if (to.type == "string") return value as? UnityString ?: UnityString(ByteArray(0))
        if (to.type == "TypelessData") return value as? ByteArray ?: ByteArray(0)
        if (isArrayContainer(to) || to.isArray) {
            val toArray = if (to.isArray) to else to.children[0]
            val toElement = toArray.children.getOrNull(1) ?: return mutableListOf<Any?>()
            if (value is ByteArray) return value
            val fromArray = when {
                from.isArray -> from
                isArrayContainer(from) -> from.children[0]
                else -> null
            }
            val fromElement = fromArray?.children?.getOrNull(1)
            val list = value as? List<*> ?: return mutableListOf<Any?>()
            return list.map { item -> if (fromElement != null) convert(fromElement, item, toElement) else defaultValue(toElement) }.toMutableList()
        }
        val source = value as? Map<String, Any?>
        val result = LinkedHashMap<String, Any?>()
        for (child in to.children) {
            val fromChild = from.children.firstOrNull { it.name == child.name }
            result[child.name] = if (fromChild != null && source != null && source.containsKey(child.name)) {
                convert(fromChild, source[child.name], child)
            } else {
                defaultValue(child)
            }
        }
        return result
    }

    fun defaultValue(node: TypeTreeNode): Any? = when {
        node.type == "float" -> 0f
        node.type == "double" -> 0.0
        node.type == "bool" -> false
        node.type in primitives -> 0L
        node.type == "string" -> UnityString(ByteArray(0))
        node.type == "TypelessData" -> ByteArray(0)
        isArrayContainer(node) || node.isArray -> mutableListOf<Any?>()
        else -> LinkedHashMap<String, Any?>().also { map -> node.children.forEach { map[it.name] = defaultValue(it) } }
    }
}
