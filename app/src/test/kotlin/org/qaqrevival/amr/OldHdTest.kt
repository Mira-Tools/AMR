package org.qaqrevival.amr

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.qaqrevival.amr.core.ArtworkQuality
import org.qaqrevival.amr.core.Hashes
import org.qaqrevival.amr.core.OperationLog
import org.qaqrevival.amr.engine.AppliedBundle
import org.qaqrevival.amr.engine.AppliedState
import org.qaqrevival.amr.engine.AppliedStore
import org.qaqrevival.amr.engine.ApplyEngine
import org.qaqrevival.amr.engine.BackupStore
import org.qaqrevival.amr.engine.GameSession
import org.qaqrevival.amr.game.GameIndex
import org.qaqrevival.amr.game.GamePaths
import org.qaqrevival.amr.game.GameServer
import org.qaqrevival.amr.library.ModFile
import org.qaqrevival.amr.library.ModInfo
import org.qaqrevival.amr.library.ModLibrary
import java.io.File

/** AMR 1.2.4 enlarged artwork without a model. After the update files have the mods' and the game's own again. */
class OldHdTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = GameServer.OFFICIAL
    private val modded = "chararts/char_001_test.ab"
    private val plain = "chararts/char_002_test.ab"
    private val original by lazy { fixture("original") }
    private fun fixture(name: String) = checkNotNull(javaClass.getResourceAsStream("/nodes/$name.ab")).use { it.readBytes() }

    private fun cleared(policy: ArtworkQuality) = runBlocking {
        val paths = GamePaths(server, temp.newFolder().absolutePath)
        val root = temp.newFolder()
        val library = ModLibrary(File(root, "library"), File(root, "parts.json"))
        library.load()
        val art = fixture("art")
        library.add(ModInfo("art", "art", file = ModFile(modded, modded, size = art.size.toLong(), sha1 = Hashes.sha1(art), md5 = Hashes.md5(art), platform = 13),
            parts = listOf("art:char_001_test_1"), cut = true), art)
        library.choose(listOf("art"))
        val backups = BackupStore(File(root, "backups"))
        val applied = AppliedStore(File(root, "applied"))
        val engine = ApplyEngine(library, backups, applied, OperationLog(File(root, "log")), qualityProvider = { policy }) { id, _ -> "text$id" }
        // Larger than either needs to be, as those were.
        val large = mapOf(modded to original + ByteArray(5000), plain to original + ByteArray(9000))
        for ((path, bytes) in large) File(paths.bundle(path)).apply { parentFile!!.mkdirs(); writeBytes(bytes) }
        File(paths.hotUpdateList).writeText("""{"versionId":"v1","abInfos":[${large.entries.joinToString { (path, bytes) -> """{"name":"$path","md5":"${Hashes.md5(bytes)}","abSize":${bytes.size}}""" }}]}""")
        backups.save(server, modded, modded, "v1", original)
        fun record(path: String, layers: List<String>) = AppliedBundle(path, path, Hashes.md5(original), original.size.toLong(),
            outputMd5 = Hashes.md5(large.getValue(path)), outputSize = large.getValue(path).size.toLong(), outputModified = File(paths.bundle(path)).lastModified(),
            layers = layers, versionId = "v1", appliedAt = 1, enhancedPages = 3, enhancementVersion = 2, preloadAdditions = true, wholeNodes = true)
        applied.save(server, AppliedState(server.packageName, "v1", bundles = mapOf(modded to record(modded, library.chosen().map { it.layerKey }), plain to record(plain, emptyList())),
            qualityPaths = setOf(modded, plain, "chararts/char_003_gone.ab")))
        fun session() = GameSession(server, null, LocalFs(), GameIndex.parse(File(paths.hotUpdateList).readText()), paths)
        fun now(path: String) = File(paths.bundle(path)).readBytes()

        // Neither a fault to report nor something a repair spends minutes on.
        assertFalse(engine.check(session(), library.chosen()).needsRepair)
        assertEquals(2, engine.sync(session(), library.chosen(), repair = true).unchanged)
        assertTrue(large.all { (path, bytes) -> now(path).contentEquals(bytes) })

        // It can be ended at any file and goes on from there.
        val wanted = engine.unwantedHd(server)
        assertEquals(large.keys, wanted)
        var asked = 0
        engine.sync(session(), library.chosen(), force = wanted, targets = wanted, stopRequested = { asked++ > 0 })
        assertEquals(1, engine.unwantedHd(server).size)
        val rest = engine.unwantedHd(server)
        val report = engine.sync(session(), library.chosen(), force = rest, targets = rest)
        assertTrue(report.errors.toString(), report.ok)

        assertTrue(engine.unwantedHd(server).isEmpty())
        assertArrayEquals(original, now(plain))
        assertTrue(now(modded).size < large.getValue(modded).size && !now(modded).contentEquals(original))
        val state = applied.load(server)
        assertEquals(setOf(modded), state.bundles.keys)
        assertEquals(0, state.bundles.getValue(modded).enhancedPages)
        assertTrue("files enlarged then are not enlarged again", state.artwork.isEmpty())
        assertTrue(library.get("art")!!.inUse)
        assertFalse(engine.check(session(), library.chosen()).needsRepair)
    }

    @Test fun oldPagesGoAndModsStay() = cleared(ArtworkQuality())
    @Test fun theSameWithEnlargingSwitchedOn() = cleared(ArtworkQuality(enabled = true))
}
