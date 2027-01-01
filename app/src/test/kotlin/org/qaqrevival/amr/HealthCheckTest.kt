package org.qaqrevival.amr

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.qaqrevival.amr.core.Hashes
import org.qaqrevival.amr.core.OperationLog
import org.qaqrevival.amr.engine.AppliedStore
import org.qaqrevival.amr.engine.ApplyEngine
import org.qaqrevival.amr.engine.BackupStore
import org.qaqrevival.amr.engine.GameSession
import org.qaqrevival.amr.engine.Health
import org.qaqrevival.amr.engine.HealthCheck
import org.qaqrevival.amr.game.GameIndex
import org.qaqrevival.amr.game.GamePaths
import org.qaqrevival.amr.game.GameServer
import org.qaqrevival.amr.library.FileKind
import org.qaqrevival.amr.library.ModFile
import org.qaqrevival.amr.library.ModInfo
import org.qaqrevival.amr.library.ModLibrary
import java.io.File
import kotlin.io.path.createTempDirectory

class HealthCheckTest {
    @Test fun everyVersionIsTriedWithoutTouchingTheGame() = runBlocking {
        val dir = createTempDirectory("amr-health").toFile()
        try {
            val paths = GamePaths(GameServer.OFFICIAL, File(dir, "game").absolutePath)
            val game = mapOf("a.ab" to byteArrayOf(1, 2), "b.ab" to byteArrayOf(3, 4), "c.ab" to byteArrayOf(5, 6))
            for ((name, bytes) in game) File(paths.bundle(name)).apply { parentFile.mkdirs(); writeBytes(bytes) }
            // The list knows a file that has not been downloaded.
            val listed = game + ("later.ab" to byteArrayOf(9))
            File(paths.hotUpdateList).writeText("""{"versionId":"v1","abInfos":[${listed.entries.joinToString { (name, bytes) -> """{"name":"$name","md5":"${Hashes.md5(bytes)}","abSize":${bytes.size}}""" }}]}""")
            val library = ModLibrary(File(dir, "library"), File(dir, "parts.json"))
            library.load()
            suspend fun add(id: String, logical: String, bytes: ByteArray) =
                library.add(ModInfo(id, id, file = ModFile(logical, logical, FileKind.RAW, bytes.size.toLong(), Hashes.sha1(bytes), Hashes.md5(bytes))), bytes)
            add("fits", "a.ab", byteArrayOf(7))
            add("used", "a.ab", byteArrayOf(8))
            add("same", "c.ab", byteArrayOf(5, 6))
            add("broken", "b.ab", "UnityFS\u0000 of another kind".toByteArray())
            add("gone", "old.ab", byteArrayOf(5))
            add("later", "later.ab", byteArrayOf(6))
            val engine = ApplyEngine(library, BackupStore(File(dir, "backups")), AppliedStore(File(dir, "applied")), OperationLog(File(dir, "log"))) { id, _ -> "text$id" }
            val session = GameSession(GameServer.OFFICIAL, null, LocalFs(), GameIndex.parse(File(paths.hotUpdateList).readText()), paths)
            library.choose(listOf("used"))
            assertTrue(engine.sync(session, library.chosen()).ok)
            fun files() = File(dir, "game").walkTopDown().filter { it.isFile }.associate { it.name to (it.lastModified() to it.length()) }
            val before = files()

            val steps = ArrayList<Int>()
            // The game's lists as they are now: for the file in use they name what was written.
            val now = GameSession(GameServer.OFFICIAL, null, LocalFs(), GameIndex.parse(File(paths.hotUpdateList).readText()), paths)
            assertTrue(now.index.resolve("a.ab")!!.lists(Hashes.md5(byteArrayOf(8))))
            val report = HealthCheck(engine).run(now, library.mods.value, { _, done, _ -> steps += done }) { false }
            val expected = mapOf("fits" to Health.FITS, "used" to Health.FITS, "same" to Health.SAME, "broken" to Health.BROKEN, "gone" to Health.GONE, "later" to Health.UNKNOWN)
            assertEquals(expected, report.results.associate { it.id to it.health })
            assertTrue(report.complete && report.version == "v1" && report.results.first { it.id == "broken" }.detail.isNotEmpty())
            assertEquals(6, steps.last())
            assertEquals(before, files())
            assertArrayEquals(byteArrayOf(8), File(paths.bundle("a.ab")).readBytes())
            assertFalse(HealthCheck(engine).run(session, library.mods.value, { _, _, _ -> }) { true }.complete)
        } finally {
            dir.deleteRecursively()
        }
    }
}
