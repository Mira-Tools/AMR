package org.qaqrevival.amr.unity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.qaqrevival.amr.unity.assets.AssetBundleInfo
import org.qaqrevival.amr.unity.assets.ClassId
import org.qaqrevival.amr.unity.assets.ParsedObject
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.bundle.BundleNode
import org.qaqrevival.amr.unity.io.FormatReason
import org.qaqrevival.amr.unity.io.UnityFormatException
import org.qaqrevival.amr.unity.merge.BundleMerger
import org.qaqrevival.amr.unity.merge.MergeLayer
import org.qaqrevival.amr.unity.merge.NodeLeftovers
import org.qaqrevival.amr.unity.serialized.FileIdentifier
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
import java.io.File

/** A game update numbers the nodes of a prefab anew; a mod made before it still has the old numbers. */
class PrefabSwapTest {
    /** A node with its object at [id] and its transform at id + 1. */
    private class Node(val name: String, val id: Long, vararg val children: Node)
    private class Prefab(val path: String, val root: Node, val texts: Map<Long, Pair<String, String>>, val faces: Pair<Long, List<List<Long>>>? = null)

    private fun file(vararg prefabs: Prefab, edit: (SerializedFile) -> Unit = {}): ByteArray {
        val types = listOf(ClassId.GAME_OBJECT to OBJECT, ClassId.TRANSFORM to TRANSFORM, ClassId.TEXT_ASSET to TEXT, ClassId.ASSET_BUNDLE to BUNDLE, ClassId.MONO_BEHAVIOUR to FACES)
            .map { (id, tree) -> SerializedType(id, scriptId = ByteArray(16).takeIf { id == ClassId.MONO_BEHAVIOUR }, oldTypeHash = ByteArray(16) { id.toByte() }, typeTree = tree()) }
        val objects = sortedMapOf<Long, ObjectInfo>()
        fun put(id: Long, type: Int, value: Map<String, Any?>) {
            objects[id] = ObjectInfo(id, type, types[type].classId, TypeTreeValues.write(types[type].typeTree!!, value, false))
        }
        fun pointer(id: Long, file: Long = 0) = linkedMapOf<String, Any?>("m_FileID" to file, "m_PathID" to id)
        fun name(text: String) = UnityString.of(text)
        val preload = ArrayList<Any?>()
        val containers = ArrayList<Any?>()
        for (prefab in prefabs) {
            val ids = linkedSetOf<Long>()
            fun add(node: Node, father: Long) {
                put(node.id, 0, mapOf("m_Component" to listOf(mapOf("component" to pointer(node.id + 1))), "m_Name" to name(node.name)))
                put(node.id + 1, 1, mapOf("m_GameObject" to pointer(node.id), "m_Children" to node.children.map { pointer(it.id + 1) }, "m_Father" to pointer(father)))
                ids += node.id
                ids += node.id + 1
                node.children.forEach { add(it, node.id + 1) }
            }
            add(prefab.root, 0)
            for ((id, text) in prefab.texts) {
                put(id, 2, mapOf("m_Name" to name(text.first), "m_Script" to name(text.second)))
                ids += id
            }
            prefab.faces?.let { (id, groups) ->
                put(id, 4, mapOf("spriteGroups" to groups.map { group -> mapOf("sprites" to group.map { mapOf("sprite" to pointer(it)) }) }))
                ids += id
            }
            containers += mapOf("first" to name(prefab.path), "second" to mapOf("preloadIndex" to preload.size.toLong(),
                "preloadSize" to ids.size + 1L, "asset" to pointer(prefab.root.id)))
            ids.forEach { preload += pointer(it) }
            preload += pointer(777, 1)
        }
        put(1, 3, mapOf("m_Name" to name(NAME), "m_PreloadTable" to preload, "m_Container" to containers, "m_AssetBundleName" to name(NAME), "m_Dependencies" to listOf<Any?>()))
        val sf = SerializedFile(22, false, "2021.3.39f1", 13, true, types.toMutableList(), 0, objects.values.toMutableList(),
            mutableListOf(), mutableListOf(FileIdentifier("", ByteArray(16), 0, "archive:/CAB-other/CAB-other")), mutableListOf(), "", ByteArray(3), 0, 16)
        edit(sf)
        return BundleFile(8, "5.x.x", "2021.3.39f1", 0x43, mutableListOf(BundleNode("CAB-nodes", 4, sf.write())), 2).write()
    }

    private fun battle(shift: Long, root: Long = 100, skel: String = "game", vararg more: Node) =
        Prefab(BATTLE, Node("DefaultSkin", root, Node("Front", 110 + shift, Node("Spine", 120 + shift)), Node("Back", 130), *more), mapOf(190L to ("c.skel" to skel)))
    private fun art(shift: Long, skin: String = "game") =
        Prefab(ART, Node("illust", 200, Node("face", 210 + shift)), mapOf(290L to ("art" to skin)))
    private fun base(text: String = "game") = Prefab(BASE, Node("build", 300), mapOf(390L to ("base" to text)))

    private fun game() = file(battle(0), art(0), base())
    private fun layer(id: String, mod: ByteArray, parts: Set<String>? = null, delta: Set<Long>? = null) = MergeLayer(id, BundleFile.read(mod), delta, parts)
    private fun merge(original: ByteArray, vararg layers: MergeLayer) = BundleMerger.merge(BundleFile.read(original), layers.toList()).bytes!!
    private fun cut(mod: ByteArray, part: String) = BundleMerger.cut(BundleFile.read(mod), setOf(part))

    /** What an asset shows: names of its nodes by the way down, and its texts. Fails on a tree the game could not load. */
    private class Seen(bytes: ByteArray) {
        val sf = SerializedFile.read(BundleFile.read(bytes).serializedNodes.single().data)
        val info = AssetBundleInfo.read(sf)!!
        val ids = sf.objects.map { it.pathId }.toSet()
        private fun value(id: Long) = ParsedObject(sf, sf.objectByPathId(id)!!).value

        fun tree(path: String): List<String> {
            val entry = info.containers.single { it.path == path }
            val found = ArrayList<String>()
            fun down(node: Long, father: Long, at: String) {
                val transform = value(node)
                assertEquals(father, transform.map("m_Father")!!.long("m_PathID"))
                val here = at + "/" + value(transform.map("m_GameObject")!!.long("m_PathID")).string("m_Name")
                found += here
                @Suppress("UNCHECKED_CAST")
                for (child in transform.list("m_Children")!!) down((child as Map<String, Any?>).long("m_PathID"), node, here)
            }
            @Suppress("UNCHECKED_CAST")
            val first = (value(entry.pathId).list("m_Component")!!.first() as Map<String, Any?>).map("component")!!.long("m_PathID")
            down(first, 0, "")
            // Everything that is loaded with it is there.
            val loaded = info.preloadOf(entry).filter { it.first == 0 }.map { it.second }
            assertTrue(loaded.all { it in ids })
            assertEquals(loaded.size, loaded.toSet().size)
            return found
        }

        fun text(id: Long) = value(id).string("m_Script")
        val nodes get() = sf.objects.count { it.classId == ClassId.TRANSFORM }
    }

    private fun leftovers(original: ByteArray, mod: ByteArray, parts: Set<String>?, delta: Collection<Long>?): Boolean {
        val files = listOf(original, mod).map { bytes -> File.createTempFile("nodes-", ".ab").apply { writeBytes(bytes) } }
        try {
            val scan = NodeLeftovers()
            return scan.found(scan.original(files[0])!!, files[1], parts, delta)
        } finally {
            files.forEach { it.delete() }
        }
    }

    private val battleTree = listOf("/DefaultSkin", "/DefaultSkin/Front", "/DefaultSkin/Front/Spine", "/DefaultSkin/Back")

    @Test fun renumberedNodesReplaceTheGamesInsteadOfJoiningThem() {
        val mod = file(battle(1000, skel = "mod"))
        for (parts in listOf(null, setOf(BATTLE_KEY))) {
            val seen = Seen(merge(game(), layer("m", mod, parts)))
            assertEquals(battleTree, seen.tree(BATTLE))
            assertEquals("mod", seen.text(190))
            assertEquals(4 + 2 + 1, seen.nodes)
            assertFalse(110L in seen.ids || 121L in seen.ids)
            // The other parts are the game's, untouched.
            assertEquals(listOf("/illust", "/illust/face"), seen.tree(ART))
            assertEquals("game", seen.text(290))
            assertEquals(listOf("/build"), seen.tree(BASE))
        }
        val delta = BundleMerger.delta(BundleFile.read(game()), BundleFile.read(mod)).delta
        assertTrue(leftovers(game(), mod, setOf(BATTLE_KEY), delta))
        assertTrue(leftovers(game(), mod, null, null))
    }

    @Test fun theAssetFollowsARootWithAnotherNumber() {
        val mod = file(battle(1000, root = 1100, skel = "mod", more = arrayOf(Node("Extra", 1140))))
        val seen = Seen(merge(game(), layer("m", mod, setOf(BATTLE_KEY))))
        assertEquals(battleTree + "/DefaultSkin/Extra", seen.tree(BATTLE))
        assertEquals(1100L, seen.info.containers.single { it.path == BATTLE }.pathId)
        assertFalse(100L in seen.ids)
        assertTrue(leftovers(game(), mod, setOf(BATTLE_KEY), null))
    }

    @Test fun partsOfDifferentModsAreUsedTogetherInAnyOrder() {
        val first = file(battle(1000, skel = "first"), art(1000, "unwanted"), base("unwanted"))
        val second = file(battle(2000, skel = "unwanted"), art(2000, "second"), base("unwanted"))
        val third = file(battle(0), art(0), base("third"))
        val layers = listOf(
            { layer("1", cut(first, BATTLE_KEY), setOf(BATTLE_KEY)) }, { layer("2", cut(second, ART_KEY), setOf(ART_KEY)) },
            { layer("3", cut(third, BASE_KEY), setOf(BASE_KEY)) },
        )
        for (order in listOf(listOf(0, 1, 2), listOf(2, 1, 0), listOf(1, 0, 2))) {
            val seen = Seen(merge(game(), *order.map { layers[it]() }.toTypedArray()))
            assertEquals(battleTree, seen.tree(BATTLE))
            assertEquals(listOf("/illust", "/illust/face"), seen.tree(ART))
            assertEquals(listOf("first", "second", "third"), listOf(190L, 290L, 390L).map(seen::text))
            assertTrue(1110L in seen.ids && 2210L in seen.ids)
            assertEquals(7, seen.nodes)
        }
    }

    @Test fun skeletonsAndPicturesAloneKeepTheGamesNodes() {
        // Made before the update as well, but only what it was measured to change is taken.
        val mod = file(battle(1000, skel = "mod"))
        val seen = Seen(merge(game(), layer("m", mod, setOf(BATTLE_KEY), setOf(190))))
        assertEquals(battleTree, seen.tree(BATTLE))
        assertEquals("mod", seen.text(190))
        assertTrue(110L in seen.ids && 1110L !in seen.ids)
        assertFalse(leftovers(game(), mod, setOf(BATTLE_KEY), setOf(190)))
    }

    @Test fun nodesTheGameAddedSinceGoWithTheRestOfThePart() {
        val updated = file(battle(0, more = arrayOf(Node("New", 140))), art(0), base())
        val mod = file(battle(0, skel = "mod"))
        val seen = Seen(merge(updated, layer("m", mod, setOf(BATTLE_KEY))))
        assertEquals(battleTree, seen.tree(BATTLE))
        assertFalse(140L in seen.ids)
        assertTrue(leftovers(updated, mod, setOf(BATTLE_KEY), null))
    }

    @Test fun whatIsSharedWithAnotherPartStaysAndIsNotChangedForIt() {
        fun shared(shift: Long, text: String) = arrayOf(
            Prefab(BATTLE, Node("DefaultSkin", 100, Node("Front", 110 + shift)), mapOf(190L to ("c.skel" to "s"), 500L to ("shared" to text))),
            Prefab(ART, Node("illust", 200), mapOf(500L to ("shared" to text))),
        )
        val kept = Seen(merge(file(*shared(0, "game")), layer("m", file(battle(1000, skel = "mod")), setOf(BATTLE_KEY))))
        assertEquals("game", kept.text(500))
        assertEquals(listOf("/illust"), kept.tree(ART))
        val error = assertThrows(UnityFormatException::class.java) {
            merge(file(*shared(0, "game")), layer("m", file(*shared(1000, "mod")), setOf(BATTLE_KEY)))
        }
        assertEquals(FormatReason.INCOMPATIBLE, error.reason)
    }

    @Test fun facesAnOlderFigureLacksAreItsOwnFirstOne() {
        fun figure(shift: Long, groups: List<List<Long>>) = file(Prefab("dyn/avg/characters/avg_1.prefab", Node("avg_1", 400 + shift),
            groups.flatten().toSet().associateWith { "face $it" to "$it" }, 450 + shift to groups))
        fun shown(bytes: ByteArray): List<List<Long>> {
            val sf = SerializedFile.read(BundleFile.read(bytes).serializedNodes.single().data)
            @Suppress("UNCHECKED_CAST")
            return ParsedObject(sf, sf.objects.single { it.classId == ClassId.MONO_BEHAVIOUR }).value.list("spriteGroups")!!.map { group ->
                (group as Map<String, Any?>).list("sprites")!!.map { (it as Map<String, Any?>).map("sprite")!!.long("m_PathID") }
            }
        }
        // Two faces and the body, where the game has four now, and a second group.
        val game = figure(0, listOf(listOf(501, 502, 503, 504, 510), listOf(521, 530)))
        val merged = merge(game, layer("m", figure(1000, listOf(listOf(601, 602, 610)))))
        val filled = listOf(601L, 602L, 601L, 601L, 610L)
        assertEquals(listOf(filled, filled), shown(merged))
        assertEquals(1, Seen(merged).info.containers.size)
        // One with as many or more is left as its author made it.
        val more = listOf(listOf<Long>(601, 602, 603, 604, 605, 610), listOf<Long>(621, 630))
        assertEquals(more, shown(merge(game, layer("m", figure(1000, more)))))
    }

    @Test fun aModWhoseOwnNodesAreBrokenIsRefused() {
        val mod = file(battle(1000, skel = "mod")) { sf ->
            val orphan = sf.objectByPathId(1121)!!
            val parsed = ParsedObject(sf, orphan)
            parsed.value.map("m_Father")!!["m_PathID"] = 131L
            orphan.data = parsed.encode()
        }
        val error = assertThrows(UnityFormatException::class.java) { merge(game(), layer("m", mod, setOf(BATTLE_KEY))) }
        assertEquals(FormatReason.INCOMPATIBLE, error.reason)
    }

    companion object {
        private const val NAME = "chararts/char_001_test.ab"
        private const val BATTLE = "dyn/battle/prefabs/skins/character/char_001_test/defaultskin.prefab"
        private const val ART = "dyn/arts/characters/char_001_test/illust_char_001_test_1.prefab"
        private const val BASE = "dyn/building/vault/characters/build_char_001_test.prefab"
        private const val BATTLE_KEY = "battle:char_001_test"
        private const val ART_KEY = "art:char_001_test_1"
        private const val BASE_KEY = "base:char_001_test"

        /** `level type name`, with `*` before the type of an array and `!` before one that is padded after. */
        private fun tree(text: String): () -> TypeTree = {
            val strings = java.io.ByteArrayOutputStream()
            fun put(value: String) = strings.size().also { strings.write(value.toByteArray() + 0) }
            TypeTree(text.trimIndent().lines().mapIndexed { i, line ->
                val (level, type, name) = line.split(' ')
                val plain = type.trimStart('*', '!')
                TypeTreeNode(1, level.toInt(), if ('*' in type) 1 else 0, put(plain), put(name), -1, i, if ('!' in type) 0x4000 else 0, 0, plain, name)
            }, strings.toByteArray())
        }
        private fun pointer(level: Int, name: String) = "$level PPtr<Object> $name\n${level + 1} int m_FileID\n${level + 1} SInt64 m_PathID"
        private fun string(level: Int, name: String) = "$level string $name\n${level + 1} *!Array Array\n${level + 2} int size\n${level + 2} char data"
        private fun vector(level: Int, name: String, element: String) = "$level vector $name\n${level + 1} *Array Array\n${level + 2} int size\n$element"
        private val OBJECT = tree("0 GameObject Base\n" + vector(1, "m_Component", "3 ComponentPair data\n" + pointer(4, "component")) + "\n" + string(1, "m_Name"))
        private val TRANSFORM = tree("0 Transform Base\n" + pointer(1, "m_GameObject") + "\n" + vector(1, "m_Children", pointer(3, "data")) + "\n" + pointer(1, "m_Father"))
        private val TEXT = tree("0 TextAsset Base\n" + string(1, "m_Name") + "\n" + string(1, "m_Script"))
        private val FACES = tree("0 MonoBehaviour Base\n" + vector(1, "spriteGroups", "3 SpriteGroup data\n" + vector(4, "sprites", "6 SpriteConfig data\n" + pointer(7, "sprite"))))
        private val BUNDLE = tree("0 AssetBundle Base\n" + string(1, "m_Name") + "\n" + vector(1, "m_PreloadTable", pointer(3, "data")) + "\n" +
            vector(1, "m_Container", "3 pair data\n" + string(4, "first") + "\n4 AssetInfo second\n5 int preloadIndex\n5 int preloadSize\n" + pointer(5, "asset")) + "\n" +
            string(1, "m_AssetBundleName") + "\n" + vector(1, "m_Dependencies", string(3, "data")))
    }
}
