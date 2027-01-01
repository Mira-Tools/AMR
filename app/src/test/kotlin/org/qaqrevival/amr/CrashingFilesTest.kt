package org.qaqrevival.amr

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.qaqrevival.amr.core.Hashes
import org.qaqrevival.amr.core.OperationLog
import org.qaqrevival.amr.engine.AppliedBundle
import org.qaqrevival.amr.engine.AppliedState
import org.qaqrevival.amr.engine.AppliedStore
import org.qaqrevival.amr.engine.ApplyEngine
import org.qaqrevival.amr.engine.BackupStore
import org.qaqrevival.amr.engine.GameSession
import org.qaqrevival.amr.engine.UpdateReport
import org.qaqrevival.amr.game.GameIndex
import org.qaqrevival.amr.game.GamePaths
import org.qaqrevival.amr.game.GameServer
import org.qaqrevival.amr.library.ModFile
import org.qaqrevival.amr.library.ModInfo
import org.qaqrevival.amr.library.ModLibrary
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.serialized.SerializedFile
import java.io.File

/**
 * AMR 1.2.4 laid two parts over a file whose nodes a game update had numbered anew, and left the game's among
 * the mod's. The files in `resources/nodes` are made up; the last one was written by that version.
 */
class CrashingFilesTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = GameServer.OFFICIAL
    private val logical = "chararts/char_001_test.ab"
    private val parts = mapOf("battle" to "battle:char_001_test", "art" to "art:char_001_test_1")
    private fun fixture(name: String) = checkNotNull(javaClass.getResourceAsStream("/nodes/$name.ab")).use { it.readBytes() }
    private fun ids(bytes: ByteArray) = SerializedFile.read(BundleFile.read(bytes).serializedNodes.single().data).objects.map { it.pathId }.toSet()

    private inner class Phone(written: ByteArray, used: List<String>) {
        val paths = GamePaths(server, temp.newFolder("game").absolutePath)
        val library = ModLibrary(temp.newFolder("library"), File(temp.root, "parts.json"))
        val backups = BackupStore(File(temp.root, "backups"))
        val applied = AppliedStore(File(temp.root, "applied"))
        val engine = ApplyEngine(library, backups, applied, OperationLog(File(temp.root, "log"))) { id, _ -> "text$id" }
        val file = File(paths.bundle(logical))
        val original = fixture("original")
        fun session() = GameSession(server, null, LocalFs(), GameIndex.parse(File(paths.hotUpdateList).readText()), paths)
        fun record() = applied.load(server).bundles.getValue(logical)

        init {
            runBlocking {
                file.parentFile!!.mkdirs()
                file.writeBytes(written)
                File(paths.hotUpdateList).writeText("""{"versionId":"v1","abInfos":[{"name":"$logical","md5":"${Hashes.md5(written)}","abSize":${written.size}}]}""")
                library.load()
                for ((id, part) in parts) {
                    val bytes = fixture(id)
                    library.add(ModInfo(id, id, file = ModFile(logical, logical, size = bytes.size.toLong(), sha1 = Hashes.sha1(bytes), md5 = Hashes.md5(bytes), platform = 13),
                        parts = listOf(part), cut = true), bytes)
                }
                library.choose(used)
                backups.save(server, logical, logical, "v1", original)
                applied.save(server, AppliedState(server.packageName, "v1", bundles = mapOf(logical to AppliedBundle(
                    logical, logical, Hashes.md5(original), original.size.toLong(), outputMd5 = Hashes.md5(written), outputSize = written.size.toLong(),
                    outputModified = file.lastModified(), layers = library.chosen().map { it.layerKey }, versionId = "v1", appliedAt = 1, preloadAdditions = true))))
            }
        }

        fun find(): List<UpdateReport> = ArrayList<UpdateReport>().also { found -> runBlocking { engine.findCrashing(server, null, library.chosen(), found::add) } }
    }

    @Test fun whatAnOlderVersionBrokeIsToldBeforeTheGameIsReachedAndRepaired() = runBlocking {
        val phone = Phone(fixture("written_by_1.2.4"), listOf("battle", "art"))
        assertNull(phone.record().wholeNodes)
        assertTrue(110L in ids(phone.file.readBytes()) && 1110L in ids(phone.file.readBytes()))

        val told = phone.find().last()
        assertEquals(setOf("battle", "art"), told.crashing.toSet())
        assertTrue(told.needsRepair && !told.versionChanged)
        assertEquals(1, told.crashingFiles)
        assertEquals(false, phone.record().wholeNodes)
        // It is on record: the next start tells without looking at a single file.
        File(temp.root, "backups").renameTo(File(temp.root, "away"))
        assertEquals(told.crashing, phone.find().single().crashing)
        File(temp.root, "away").renameTo(File(temp.root, "backups"))

        // The check that follows once the game can be reached agrees, and a repair settles it.
        val checked = phone.engine.check(phone.session(), phone.library.chosen())
        assertEquals(told.crashing.toSet(), checked.crashing.toSet())
        assertTrue(checked.needsRepair && checked.overwritten.isEmpty())
        val report = phone.engine.sync(phone.session(), phone.library.chosen(), repair = true)
        assertTrue(report.errors.toString(), report.ok && report.written == listOf(logical))
        val now = ids(phone.file.readBytes())
        assertTrue(1110L in now && 110L !in now && 210L in now && 300L in now)
        assertEquals(true, phone.record().wholeNodes)
        assertFalse(phone.engine.check(phone.session(), phone.library.chosen()).needsRepair)
        assertTrue(phone.find().isEmpty())
        assertEquals(1, phone.engine.sync(phone.session(), phone.library.chosen(), repair = true).unchanged)
    }

    @Test fun aFileThatCannotBeRepairedGoesBackToTheGames() = runBlocking {
        val phone = Phone(fixture("written_by_1.2.4"), listOf("battle", "art"))
        phone.find()
        phone.library.fileOf(phone.library.get("battle")!!.info).writeText("not what was imported")
        val report = phone.engine.sync(phone.session(), phone.library.chosen(), repair = true)
        assertEquals(1, report.errors.size)
        assertEquals(listOf(logical), report.restored)
        assertArrayEquals(phone.original, phone.file.readBytes())
        assertFalse(logical in phone.applied.load(server).bundles)
        assertTrue(phone.engine.check(phone.session(), phone.library.chosen()).crashing.isEmpty())
    }

    @Test fun soundFilesAreLeftAloneAndNotedOnce() = runBlocking {
        val phone = Phone(fixture("original"), listOf("art"))
        assertTrue(phone.find().isEmpty())
        assertEquals(true, phone.record().wholeNodes)
        assertTrue(phone.engine.check(phone.session(), phone.library.chosen()).crashing.isEmpty())
        // Without the original nothing is known, and nothing is claimed.
        File(temp.root, "backups").deleteRecursively()
        phone.applied.save(server, phone.applied.load(server).let { it.copy(bundles = it.bundles.mapValues { (_, b) -> b.copy(wholeNodes = null) }) })
        assertTrue(phone.find().isEmpty())
        assertNull(phone.record().wholeNodes)
    }
}
