package org.qaqrevival.amr

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.qaqrevival.amr.core.FailureCause
import org.qaqrevival.amr.core.Hashes
import org.qaqrevival.amr.core.LogFilter
import org.qaqrevival.amr.core.OperationLog
import org.qaqrevival.amr.engine.AppliedStore
import org.qaqrevival.amr.engine.ApplyEngine
import org.qaqrevival.amr.engine.BackupStore
import org.qaqrevival.amr.engine.GameSession
import org.qaqrevival.amr.game.GameIndex
import org.qaqrevival.amr.game.GamePaths
import org.qaqrevival.amr.game.GameServer
import org.qaqrevival.amr.library.FileKind
import org.qaqrevival.amr.library.ModFile
import org.qaqrevival.amr.library.ModInfo
import org.qaqrevival.amr.library.ModLibrary
import org.qaqrevival.amr.unity.io.FormatReason
import org.qaqrevival.amr.unity.io.UnityFormatException
import org.qaqrevival.amr.work.Stopper
import java.io.File
import java.io.IOException
import java.io.StringWriter

/** What is left behind over time, how work ends early, and how failures are told. */
class UpkeepTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = GameServer.OFFICIAL

    @Test fun backupsAreNotedOneByOneAndPrunedWithWhatNoListNames() {
        val root = temp.newFolder()
        val dir = File(root, server.packageName)
        val store = BackupStore(root)
        fun save(logical: String, version: Int): String {
            val bytes = "$logical $version".toByteArray()
            store.save(server, logical, logical, "v$version", bytes)
            Thread.sleep(2)
            return Hashes.md5(bytes)
        }
        val a = (1..4).map { save("a.ab", it) }
        val b = (1..2).map { save("b.ab", it) }
        assertFalse("the index waits for the end of the run", File(dir, "index.json").exists())
        // A run cut short has still noted every copy.
        assertEquals(a + b, BackupStore(root).entries(server).map { it.md5 })
        File(dir, "0".repeat(32) + ".bin").writeText("orphan")
        File(dir, ".x.bin.tmp").writeText("half")
        assertTrue(store.prune(server, setOf(a[0]), 2) > 0)
        val left = dir.listFiles()!!.filter { it.name.endsWith(".bin") }.map { it.name.removeSuffix(".bin") }.toSet()
        assertEquals(setOf(a[0], a[2], a[3], b[0], b[1]), left)
        assertFalse(File(dir, "index.added").exists() || File(dir, ".x.bin.tmp").exists())
        assertEquals(left, BackupStore(root).entries(server).map { it.md5 }.toSet())
        // Without a readable index only what is in use is known to be wanted.
        File(dir, "index.json").writeText("{")
        val damaged = BackupStore(root)
        assertArrayEquals("a.ab 1".toByteArray(), damaged.read(server, a[0]))
        damaged.prune(server, setOf(a[0]), 2)
        assertEquals(listOf(a[0] + ".bin"), dir.listFiles()!!.map { it.name }.filter { it.endsWith(".bin") })
        assertTrue(File(dir, "index.damaged").isFile)
    }

    private suspend fun library(count: Int): ModLibrary = ModLibrary(temp.newFolder("library"), File(temp.root, "parts.json")).also { library ->
        library.load()
        repeat(count) { i ->
            val bytes = byteArrayOf(9, i.toByte())
            library.add(ModInfo("m$i", "M$i", file = ModFile("$i.ab", "$i.ab", FileKind.RAW, 2, Hashes.sha1(bytes), Hashes.md5(bytes))), bytes)
        }
    }

    @Test fun aStoppedApplyFinishesItsFileAndGivesTheRestBack() = runBlocking {
        val library = library(4)
        val paths = GamePaths(server, temp.newFolder().path)
        for (i in 0..3) File(paths.bundle("$i.ab")).apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, i.toByte())) }
        File(paths.hotUpdateList).writeText("""{"versionId":"v","abInfos":[${(0..3).joinToString { """{"name":"$it.ab","md5":"${Hashes.md5(byteArrayOf(1, it.toByte()))}","abSize":2}""" }}]}""")
        val session = GameSession(server, null, LocalFs(), GameIndex.parse(File(paths.hotUpdateList).readText()), paths)
        val engine = ApplyEngine(library, BackupStore(temp.newFolder()), AppliedStore(temp.newFolder()), OperationLog(File(temp.root, "log")), texts = { id, _ -> "$id" })
        library.choose(listOf("m0", "m1", "m2", "m3"))
        val stopper = Stopper()
        val report = engine.sync(session, library.chosen(), progress = { _, done, _ -> if (done == 1) stopper.stop() }, stopRequested = { stopper.requested })
        assertTrue(report.ok)
        assertEquals(2, report.written.size)
        assertEquals(setOf("2.ab", "3.ab"), report.rejected)
        assertArrayEquals(byteArrayOf(9, 1), File(paths.bundle("1.ab")).readBytes())
        assertArrayEquals(byteArrayOf(1, 2), File(paths.bundle("2.ab")).readBytes())
        assertEquals(setOf("0.ab", "1.ab"), engine.appliedState(server).bundles.keys)
    }

    @Test fun stoppingEndsTheWorkButNotWhatFollows() = runBlocking {
        val stopper = Stopper()
        val steps = ArrayList<String>()
        launch { delay(20); stopper.stop() }
        assertFalse(stopper.run { steps += "work"; awaitCancellation() })
        steps += "after"
        assertEquals(listOf("work", "after"), steps)
        assertFalse("a stop asked for before counts too", stopper.run { fail("ran") })
        assertTrue(Stopper().run { delay(1) })
        assertThrows(IllegalStateException::class.java) { runBlocking { Stopper().run { error("x") } } }
        assertThrows(CancellationException::class.java) { runBlocking { Stopper().run { throw CancellationException("other") } } }
        Unit
    }

    @Test fun replacedVersionsComeBackBesideTheirSuccessor() = runBlocking {
        val library = library(1)
        val bytes = byteArrayOf(7)
        library.add(ModInfo("new", "New", file = ModFile("0.ab", "0.ab", FileKind.RAW, 1, Hashes.sha1(bytes), Hashes.md5(bytes))), bytes)
        library.choose(listOf("m0"))
        assertTrue(library.archiveReplaced(library.get("m0")!!.layerKey, "new"))
        assertEquals(listOf("new"), library.mods.value.map { it.id })
        val old = library.replaced().single()
        assertEquals("m0", old.info.id)
        assertTrue(old.size > 2)
        library.restoreReplaced(old.key)
        assertEquals(setOf("new", "m0"), library.mods.value.map { it.id }.toSet())
        assertEquals(listOf("new"), library.chosen().map { it.id })
        assertArrayEquals(byteArrayOf(9, 0), library.fileOf(library.get("m0")!!.info).readBytes())
        assertTrue(library.replaced().isEmpty())
        library.choose(emptyList(), listOf("new"))
        library.archiveReplaced(library.get("m0")!!.layerKey, "new")
        library.deleteReplaced(listOf("../library", "new"))
        assertTrue(library.replaced().isEmpty() && library.root.isDirectory)
    }

    @Test fun exportedLogsHoldNoPasswords() {
        val log = OperationLog(File(temp.root, "events"), label = { if (it == "Password") "密码" else it })
        log.archive("Hint", "/a/皮肤.7z", "geheim 1")
        log.archive("Locked", "/b/包【解压密码：abc】/x.zip")
        log.info("source\npassword: qwe\nkept", "Import")
        val shown = log.read(LogFilter(), 10).joinToString("\n") { it.detail() }
        for (secret in listOf("geheim 1", "abc", "qwe")) assertTrue(secret, secret in shown)
        val out = StringWriter()
        log.export(LogFilter(), out)
        for (secret in listOf("geheim", "abc", "qwe")) assertFalse(secret, secret in out.toString())
        for (kept in listOf("/a/皮肤.7z", "/x.zip", "kept", "密码")) assertTrue(kept, kept in out.toString())
    }

    @Test fun failuresAreToldByTheirCause() {
        for (reason in FormatReason.entries) assertEquals(reason.name, FailureCause.of(IOException("outer", UnityFormatException("inner", reason = reason)))!!.name)
        assertEquals(FailureCause.SPACE, FailureCause.of(IOException("write failed: ENOSPC (No space left on device)")))
        assertEquals(FailureCause.ACCESS, FailureCause.of(IOException("Privileged service disconnected: ")))
        assertEquals(FailureCause.MEMORY, FailureCause.of(RuntimeException(OutOfMemoryError())))
        assertNull("a sentence of the app's own is shown as it is", FailureCause.of(IOException("手机里没有")))
    }
}
