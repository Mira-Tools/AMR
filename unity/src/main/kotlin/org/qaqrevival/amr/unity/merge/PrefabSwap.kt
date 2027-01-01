package org.qaqrevival.amr.unity.merge

import org.qaqrevival.amr.unity.ark.LogicalPath
import org.qaqrevival.amr.unity.assets.AssetBundleInfo
import org.qaqrevival.amr.unity.assets.ClassId
import org.qaqrevival.amr.unity.assets.ParsedObject
import org.qaqrevival.amr.unity.io.FormatReason
import org.qaqrevival.amr.unity.io.UnityFormatException
import org.qaqrevival.amr.unity.serialized.ObjectInfo
import org.qaqrevival.amr.unity.serialized.SerializedFile
import org.qaqrevival.amr.unity.serialized.TypeTreeValues
import org.qaqrevival.amr.unity.serialized.list
import org.qaqrevival.amr.unity.serialized.long
import org.qaqrevival.amr.unity.serialized.map

/**
 * The assets of a file that are taken whole from a mod, because the mod brings nodes of its own for them.
 *
 * A game update can number the nodes of a prefab anew. Laid over the new file one by one, the nodes of a
 * mod made before stand beside the game's: a child is then claimed by two fathers, and the game dies
 * loading it. Nodes only make sense together, so the prefab changes hands with everything of its part.
 */
internal class PrefabSwap private constructor(
    /** Container paths, lower case, that list the mod's objects from now on. */
    val paths: Set<String>,
    /** Objects of the mod that the file does not have as they are. */
    val changed: Set<Long>,
    /** The game's objects that only the replaced assets used. */
    val gone: Set<Long>,
    /** What each of [paths] is made of in the mod. */
    val members: Map<String, Set<Long>>,
    /** What the game lists for each of [paths]. */
    val former: Map<String, Set<Long>>,
) {
    /** The entries of a container table by asset. One asset can have several, a picture and its Sprite. */
    private class Table(val name: String, val info: AssetBundleInfo) {
        val entries = info.containers.filter { it.fileId == 0 && it.pathId != 0L }.groupBy { it.path.lowercase() }

        fun listed(path: String): Set<Long> = entries[path].orEmpty().flatMapTo(linkedSetOf()) { entry ->
            listOf(entry.pathId) + info.preloadOf(entry).mapNotNull { (file, id) -> id.takeIf { file == 0 && it != 0L } }
        }

        fun key(path: String) = BundleParts.key(name, path)

        /** [touched] with everything else of the parts they belong to, out of [known]. */
        fun whole(touched: Set<String>, known: Set<String>): Set<String> {
            val keys = touched.mapNotNullTo(hashSetOf(), ::key)
            return known.filterTo(linkedSetOf()) { it in touched || key(it)?.let(keys::contains) == true }
        }

        companion object {
            fun of(file: SerializedFile): Table? = AssetBundleInfo.read(file)?.let { Table(LogicalPath.of(it.name).lowercase(), it) }
        }
    }

    companion object {
        fun isNode(classId: Int) = classId == ClassId.GAME_OBJECT || isTransform(classId)
        private fun isTransform(classId: Int) = classId == ClassId.TRANSFORM || classId == ClassId.RECT_TRANSFORM

        /**
         * What [mod] takes over from [base], or null when it changes no node and can be laid over object by object.
         *
         * @param keys the parts to take; null for a file that is taken for all it changes.
         * @param changed the objects the mod is known to change.
         * @param same whether an object of the mod is what the file has already.
         */
        fun plan(
            base: SerializedFile, mod: SerializedFile, keys: Set<String>?, changed: Set<Long>,
            same: (mod: ObjectInfo, base: ObjectInfo) -> Boolean,
        ): PrefabSwap? {
            val incoming = mod.objects.associateBy { it.pathId }
            if (changed.none { id -> incoming[id]?.let { isNode(it.classId) } == true }) return null
            val from = Table.of(mod) ?: return null
            val to = Table.of(base) ?: return null
            val before = base.objects.associateBy { it.pathId }
            val known = from.entries.keys.filterTo(linkedSetOf()) { it in to.entries && (keys == null || from.key(it) in keys) }
            val members = known.associateWith { reach(mod, incoming, from.listed(it)) }
            val touched = known.filterTo(hashSetOf()) { path -> members.getValue(path).any { it in changed && isNode(incoming.getValue(it).classId) } }
            if (touched.isEmpty()) return null
            val paths = from.whole(touched, known)
            val taken = paths.flatMapTo(hashSetOf(), members::getValue)
            val kept = (to.entries.keys - paths).flatMapTo(hashSetOf()) { reach(base, before, to.listed(it)) }
            val gone = paths.flatMapTo(hashSetOf()) { reach(base, before, to.listed(it)) } - taken - kept
            val different = taken.filterTo(linkedSetOf()) { id ->
                val original = before[id]
                original == null || id in changed || original.classId != incoming.getValue(id).classId || !same(incoming.getValue(id), original)
            }
            return PrefabSwap(paths, different, gone, members.filterKeys { it in paths }, paths.associateWith(to::listed))
        }

        /** [start] and all that is referred to from there inside the file. */
        private fun reach(file: SerializedFile, byId: Map<Long, ObjectInfo>, start: Set<Long>): Set<Long> {
            val found = linkedSetOf<Long>()
            val open = ArrayDeque(start)
            val refs = mutableListOf<Pair<Int, Long>>()
            while (open.isNotEmpty()) {
                val id = open.removeFirst()
                val obj = byId[id] ?: continue
                if (obj.classId == ClassId.ASSET_BUNDLE || !found.add(id)) continue
                val parsed = ParsedObject(file, obj)
                val root = parsed.tree?.root ?: continue
                if (!TypeTreeValues.containsPointer(root)) continue
                refs.clear()
                TypeTreeValues.collectPointers(root, parsed.metadata, refs)
                for ((at, ref) in refs) if (at == 0 && ref != 0L && ref !in found) open += ref
            }
            return found
        }

        /**
         * Whether laying a mod over the game's file object by object, as was done before, left nodes of the
         * game behind in it. Only looks at the object and container tables, so that hundreds of files can be told apart at once.
         *
         * @param changed the objects the mod is known to change, when it has been measured.
         */
        fun leavesNodes(base: BundleTable, keys: Set<String>?, changed: Set<Long>?, open: () -> BundleTable?): Boolean {
            fun mayBeNode(id: Long) = base.classes[id]?.let(::isNode) ?: true
            // Pictures, skeletons and sounds alone never move a node.
            if (changed != null && changed.none(::mayBeNode) || base.classes.values.none(::isNode)) return false
            val mod = open() ?: return false
            val moved = mod.classes.keys.filterTo(hashSetOf()) { isNode(mod.classes.getValue(it)) && (changed == null || it in changed) }
            // A cut mod holds its own part alone, so there is always something only the game has.
            if (moved.isEmpty() || base.classes.keys.all { it in mod.classes }) return false
            val from = mod.containers?.let { Table(LogicalPath.of(it.name).lowercase(), it) } ?: return false
            val to = base.containers?.let { Table(LogicalPath.of(it.name).lowercase(), it) } ?: return false
            val known = from.entries.keys.filterTo(linkedSetOf()) { it in to.entries && (keys == null || from.key(it) in keys) }
            val touched = known.filterTo(hashSetOf()) { path -> from.listed(path).any(moved::contains) }
            if (touched.isEmpty()) return false
            val paths = from.whole(touched, known)
            val left = paths.flatMapTo(hashSetOf(), to::listed).apply { retainAll { it !in mod.classes && mayBeNode(it) && it in base.classes } }
            if (left.isEmpty()) return false
            for (path in to.entries.keys - paths) left -= to.listed(path)
            return left.isNotEmpty()
        }

        /** Every father and child of [file] name each other, and every node has its parts. The game does not survive loading anything else. */
        fun verify(file: SerializedFile) {
            fun broken(id: Long, what: String): Nothing =
                throw UnityFormatException("Broken node tree: $id $what", reason = FormatReason.INCOMPATIBLE)
            val byId = file.objects.associateBy { it.pathId }
            val fathers = HashMap<Long, Long>()
            val children = HashMap<Long, List<Long>>()
            fun local(pointer: Map<String, Any?>?): Long = pointer?.takeIf { it.long("m_FileID") == 0L }?.long("m_PathID") ?: 0L
            @Suppress("UNCHECKED_CAST")
            for (obj in file.objects) {
                if (!isNode(obj.classId)) continue
                val value = ParsedObject(file, obj).takeIf { it.tree != null }?.value ?: return
                if (isTransform(obj.classId)) {
                    fathers[obj.pathId] = local(value.map("m_Father"))
                    children[obj.pathId] = value.list("m_Children").orEmpty().map { local(it as? Map<String, Any?>) }
                    val owner = local(value.map("m_GameObject"))
                    if (byId[owner]?.classId != ClassId.GAME_OBJECT) broken(obj.pathId, "belongs to no object")
                } else for (item in value.list("m_Component").orEmpty()) {
                    val pair = item as? Map<String, Any?> ?: continue
                    val component = local(pair.map("component") ?: pair.map("second"))
                    if (component != 0L && component !in byId) broken(obj.pathId, "lost component $component")
                }
            }
            for ((id, father) in fathers) if (father != 0L && children[father]?.contains(id) != true) broken(id, "is unknown to its father $father")
            for ((id, own) in children) for (child in own) if (child != 0L && fathers[child] != id) broken(child, "has another father than $id")
        }
    }
}
