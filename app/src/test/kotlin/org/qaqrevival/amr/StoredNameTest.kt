package org.qaqrevival.amr

import org.junit.Assert.assertEquals
import org.junit.Test
import org.qaqrevival.amr.game.CheckLists
import org.qaqrevival.amr.game.GameIndex
import org.qaqrevival.amr.game.GamePaths
import org.qaqrevival.amr.game.GameServer
import org.qaqrevival.amr.game.ListFiles
import org.qaqrevival.amr.privileged.GameFs
import java.io.File
import kotlin.io.path.createTempDirectory

/**
 * A bundle downloaded before names carried a content tag keeps its old file name, while
 * `hot_update_list.json` already lists it with the tag. Taken from a client on 26-12-04.
 */
class StoredNameTest {
    private val hot = """{"versionId":"v","abInfos":[
        {"name":"avg/characters/avg_npc_962_1.9dee9c.ab","md5":"76f8","abSize":128686},
        {"name":"audio/sound_beta_2/voice_cn/char_003_kalts.a94f9a.ab","md5":"7407","abSize":1696818},
        {"name":"chararts/char_003_kalts.ab","md5":"dcfe","abSize":2128317}]}"""
    private val persistent = """{"abInfos":[
        {"name":"avg/characters/avg_npc_962_1.ab","md5":"76f8","abSize":128686},
        {"name":"chararts/char_003_kalts.ab","md5":"dcfe","abSize":2128317}]}"""

    @Test
    fun bundlesAreFoundUnderTheNameTheyAreStoredUnder() {
        val index = GameIndex.parse(hot, persistent)
        val old = index.resolve("avg/characters/avg_npc_962_1.ab")!!
        assertEquals("avg/characters/avg_npc_962_1.9dee9c.ab", old.name)
        assertEquals("avg/characters/avg_npc_962_1.ab", old.stored)
        // Not in the persistent list: stored under the listed name.
        assertEquals("audio/sound_beta_2/voice_cn/char_003_kalts.a94f9a.ab", index.resolve("audio/sound_beta_2/voice_cn/char_003_kalts.ab")!!.stored)
        assertEquals("chararts/char_003_kalts.ab", index.resolve("chararts/char_003_kalts.ab")!!.stored)
        // Without the persistent list nothing changes.
        assertEquals("avg/characters/avg_npc_962_1.9dee9c.ab", GameIndex.parse(hot).resolve("avg/characters/avg_npc_962_1.ab")!!.stored)
    }

    @Test
    fun onlyTheMatchingRevisionUsesStoredSizeAndIncompleteListsRemainReadable() {
        val hot = """{"abInfos":[{"name":"chararts/amiya.abcdef.ab","md5":"new","hash":"v","abSize":100},
            {"name":"s.bin","abSize":2},{"name":"m.idx","abSize":3}],"manifestName":"m.idx","extra":[{"x":1}]}"""
        val old = """{"abInfos":[{"name":"chararts/amiya.ab","md5":"old","hash":"v","abSize":88}]}"""
        val index = GameIndex.parse(hot, old)
        assertEquals(setOf("s.bin", "m.idx"), index.dataFiles.keys)
        val row = index.resolve("chararts/amiya.ab")!!
        assertEquals(100L, row.size)
        assertEquals(88L, row.sameRevisionSize)
        assertEquals("old", row.storedMd5)
        val changed = GameIndex.parse(hot, old.replace("\"v\"", "\"older\"")).resolve("chararts/amiya.ab")!!
        assertEquals(null, changed.sameRevisionSize)
        val mixed = GameIndex.parse("""{"abInfos":[null,42,{"name":"a.ab","abSize":"unknown"}]}""", "{")
        assertEquals(0L, mixed.resolve("a.ab")!!.size)
    }

    @Test
    fun aNewTagCanReuseTheSameFileButNeedsBothSizeAndDigest() {
        val hot = """{"abInfos":[{"name":"chararts/a.ab","hash":"new","md5":"abcd","abSize":4}]}"""
        val old = hot.replace("new", "old")
        fun pending(text: String) = GameIndex.parse(hot, text).resolve("chararts/a.ab")!!.pendingDownload
        assertEquals(false, pending(old))
        assertEquals(true, pending(old.replace("abcd", "1234")))
        assertEquals(true, pending(old.replace(":4", ":5")))
        assertEquals(true, pending(old.replace(""""md5":"abcd",""", "")))
    }

    @Test
    fun bothListsArePatchedWhateverTheyCallTheBundle() {
        val changes = mapOf("avg/characters/avg_npc_962_1.ab" to ("new" to 99L))
        val (hotPatched, hotCount) = CheckLists.patchText(hot, changes)
        val (persistentPatched, persistentCount) = CheckLists.patchText(persistent, changes)
        assertEquals(1, hotCount)
        assertEquals(1, persistentCount)
        assertEquals("new", GameIndex.parse(hotPatched).resolve("avg/characters/avg_npc_962_1.ab")!!.md5)
        assertEquals(true, persistentPatched.contains(""""md5":"new""""))
        // The names themselves are left as they were.
        assertEquals(true, persistentPatched.contains("avg/characters/avg_npc_962_1.ab") && hotPatched.contains("avg_npc_962_1.9dee9c.ab"))
    }

    @Test
    fun aMissingOperatorPackDoesNotRebindToAnotherPartWithTheSameName() {
        val index = GameIndex.parse("""{"versionId":23,"abInfos":[null,{"name":"chararts/char_002_amiya.abcdef.ab"}]}""")
        val name = "char_002_amiya.ab"
        assertEquals("chararts/$name", index.match("mod/chararts/$name")?.logical)
        assertEquals("chararts/$name", index.match("mod/$name")?.logical)
        assertEquals(null, index.match("mod/skinpack/$name"))
        assertEquals(null, index.match(name, "skinpack/$name"))
    }

    @Test
    fun compactAndReformattedListsAcceptTheSameFieldsAndBindings() {
        val rows = """{"versionId":27,"abInfos":[{"name":"avg/imgs/a.fAcAdE.AB","md5":"a","abSize":"118","hash":"xyz","extra":2},{"name":"x.bin","abSize":19},{"name":"b.idx","md5":"x","abSize":141}],"manifestName":"b.idx","groups":[{"name":"unused"}]}"""
        val stored = """{"abInfos":[{"name":"avg/imgs/a.ab","md5":"a","hash":"old","abSize":118}]}"""
        val compact = GameIndex.parse(rows, stored)
        val general = GameIndex.parse(rows.replace(",", ",\n"), stored.replace(",", ",\n"))
        assertEquals("27", compact.versionId)
        assertEquals(general.manifestName, compact.manifestName)
        assertEquals(general.dataFiles, compact.dataFiles)
        assertEquals(general.all.toList(), compact.all.toList())
        assertEquals(false, compact.resolve("avg/imgs/a.ab")!!.pendingDownload)
    }

    @Test
    fun matchingListsNeedNoContentReadAndChangedListsPreserveUnknownFields() {
        val root = createTempDirectory("amr-lists").toFile()
        try {
            val paths = GamePaths(GameServer.OFFICIAL, root.absolutePath)
            val a = File(paths.hotUpdateList)
            val b = File(paths.persistentResList)
            a.parentFile!!.mkdirs()
            val local = LocalFs()
            var reads = 0
            val fs = object : GameFs by local {
                override fun readBytes(path: String): ByteArray {
                    reads++
                    return local.readBytes(path)
                }
            }
            fun load() = GameIndex.load(fs, ListFiles(local.stat(paths.hotUpdateList)!!, local.stat(paths.persistentResList)))
            val base = """{"versionId":"v","abInfos":[{"name":"a/[uc]b.ABCDEF.AB","hash":"v","md5":"old","abSize":2,"future":"a]b"},{"name":"c.ab","hash":"k"}],"extra":[1,2]}"""
            val stored = base.replace("[uc]b.ABCDEF.AB", "[uc]b.ab")
            a.writeText(base)
            b.writeText(stored)
            val change = mapOf("a/[uc]b.ab" to ("new" to 21L))
            assertEquals(2, CheckLists.patch(fs, paths, change, load()))
            assertEquals(CheckLists.patchText(base, change).first, a.readText())
            assertEquals(CheckLists.patchText(stored, change).first, b.readText())
            val index = load()
            reads = 0
            assertEquals(0, CheckLists.patch(fs, paths, change, index))
            assertEquals(0, reads)
            // Same version, but the client replaced one list after we read it.
            val next = "\uFEFF" + stored.replace("\"abSize\":2", """"abSize":"2","fields":{"abSize":1,"text":"x\"y"}""")
            b.writeText(next)
            assertEquals(1, CheckLists.patch(fs, paths, change, index))
            assertEquals(CheckLists.patchText(next, change).first, b.readText())
            assertEquals("new", load().resolve("a/[uc]b.ab")!!.storedMd5)
        } finally {
            root.deleteRecursively()
        }
    }
}
