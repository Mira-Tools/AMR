package org.qaqrevival.amr

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.qaqrevival.amr.core.Hashes
import org.qaqrevival.amr.core.WhileRunning
import org.qaqrevival.amr.library.BackupFolder
import org.qaqrevival.amr.library.ChoiceBook
import org.qaqrevival.amr.library.ArchiveKey
import org.qaqrevival.amr.library.ImportedFile
import org.qaqrevival.amr.library.LibraryBackup
import org.qaqrevival.amr.library.ModFile
import org.qaqrevival.amr.library.ModInfo
import org.qaqrevival.amr.library.ModLibrary
import org.qaqrevival.amr.library.ModPacks
import org.qaqrevival.amr.library.Preset
import org.qaqrevival.amr.library.presetItems
import org.qaqrevival.amr.transfer.HelloReply
import org.qaqrevival.amr.transfer.RemoteMod
import org.qaqrevival.amr.transfer.TransferServer
import org.qaqrevival.amr.transfer.TransferSource
import org.qaqrevival.amr.work.GameGate
import org.qaqrevival.amr.work.GateState
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory

private class Shelf2(val dir: File) {
    val library = ModLibrary(File(dir, "library"), File(dir, "parts.json"))
    val book = ChoiceBook(File(dir, "state"))
    val packs = ModPacks(library, "AMR test")

    suspend fun add(id: String, name: String, bytes: ByteArray, use: Boolean = false): ModInfo {
        val logical = "chararts/char_002_amiya.ab"
        val info = library.add(ModInfo(id, name, note = "备注", labels = listOf("高清"), importedAt = 5, batch = "b", parts = listOf("art:char_002_amiya_$id"), cut = true,
            file = ModFile("char_002_amiya.ab", logical, size = bytes.size.toLong(), sha1 = Hashes.sha1(bytes), md5 = Hashes.md5(bytes), delta = listOf(1, 2)),
            from = ImportedFile("a".repeat(40), "", 9), previews = listOf("image0.webp"), archiveKeys = listOf(ArchiveKey("x.zip", "secret"))), bytes)
        library.previewOf(id, "image0.webp").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(9, 9)) }
        if (use) library.choose(listOf(id))
        return info
    }
}

private fun <T> inFolder(block: suspend (File) -> T): T = runBlocking {
    val dir = createTempDirectory("amr-tools").toFile()
    try { block(dir) } finally { dir.deleteRecursively() }
}

class PackTest {
    @Test fun anArchiveBringsVersionsBackWithTheirRecordsAndPictures() = inFolder { dir ->
        val from = Shelf2(File(dir, "from"))
        from.add("00000000000a", "夏日", byteArrayOf(1, 2, 3))
        from.add("00000000000b", "冬日", byteArrayOf(4, 5))
        val out = ByteArrayOutputStream()
        from.packs.write(out, from.library.mods.value.map { it.info }, listOf(Preset("p", "一套", items = presetItems(from.library.mods.value))))
        val bytes = out.toByteArray()
        assertTrue(ModPacks.isPack(ByteArrayInputStream(bytes)))
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("secret"))

        val to = Shelf2(File(dir, "to"))
        to.add("00000000000a", "taken", byteArrayOf(7)) // the same id for another version
        val result = to.packs.read(ByteArrayInputStream(bytes))
        assertEquals(emptyList<String>(), result.failed)
        assertEquals(2, result.added.size)
        assertEquals(1, result.added.map { it.batch }.distinct().size)
        val summer = to.library.mods.value.first { it.info.name == "夏日" }.info
        assertTrue(summer.id != "00000000000a")
        assertEquals(summer.id, result.idOf("00000000000a"))
        assertArrayEquals(byteArrayOf(1, 2, 3), to.library.fileOf(summer).readBytes())
        assertEquals("备注" to listOf("高清"), summer.note to summer.labels)
        assertTrue(to.library.previewOf(summer.id, "image0.webp").isFile)
        assertEquals(2, result.presets.single().items.size)
        assertTrue(org.qaqrevival.amr.library.PresetLookup(to.library.mods.value).plan(result.presets.single()).missing.isEmpty())
        // A second time everything is there already.
        val again = to.packs.read(ByteArrayInputStream(bytes))
        assertEquals(0 to 2, again.added.size to again.known.size)
    }

    @Test fun namesInAnArchiveAreNeverPlaces() = inFolder { dir ->
        val shelf = Shelf2(File(dir, "shelf"))
        val out = ByteArrayOutputStream()
        val record = """{"id":"../../../evil","name":"x","file":{"path":"../../out.ab","logical":"chararts/char_002_amiya.ab","sha1":""},"parts":["art:a"],"previews":["../../p.png"]}"""
        ZipOutputStream(out).use { zip ->
            fun put(name: String, text: String) { zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry() }
            put("pack.json", """{"format":"arknights-mods","version":1,"mods":[]}""")
            put("../escape.ab", "x")
            put("mods/01/version.json", record)
            put("mods/01/../../../../escape.ab", "x")
            put("mods/01/bundle.ab", "data")
            put("mods/01/previews/../../p.png", "x")
            put("mods/02/version.json", record.replace("\"sha1\":\"\"", "\"sha1\":\"${"0".repeat(40)}\""))
            put("mods/02/bundle.ab", "changed")
        }
        val result = shelf.packs.read(ByteArrayInputStream(out.toByteArray()))
        val info = result.added.single()
        assertTrue(info.id.matches(Regex("[0-9a-f]{12}")))
        assertEquals("char_002_amiya.ab", info.file.path)
        assertEquals(1, result.failed.size)
        val files = dir.walkTopDown().filter { it.isFile }.map { it.relativeTo(shelf.library.root).invariantSeparatorsPath }.toList()
        assertTrue(files.toString(), files.all { !it.startsWith("..") } && files.size == 2)
        for (bad in listOf("", "PK", "nothing of the kind")) assertFalse(ModPacks.isPack(ByteArrayInputStream(bad.toByteArray())))
    }

    private class DiskFolder(val dir: File) : BackupFolder {
        var writes = 0
        override fun files() = dir.listFiles().orEmpty().associate { it.name to it.length() }
        override suspend fun write(name: String, block: suspend (OutputStream) -> Unit) { dir.mkdirs(); writes++; File(dir, name).outputStream().use { block(it) } }
        override fun read(name: String): InputStream? = File(dir, name).takeIf { it.isFile }?.inputStream()
        override fun delete(name: String) { File(dir, name).delete() }
    }

    @Test fun aBackupAddsOnlyWhatIsNewAndAnotherPhoneGetsItAll() = inFolder { dir ->
        val old = Shelf2(File(dir, "old"))
        old.add("00000000000a", "夏日/海边", byteArrayOf(1), use = true)
        old.add("00000000000b", "冬日", byteArrayOf(2))
        old.book.load(old.library.mods.value)
        old.book.createPreset("日常", false, presetItems(old.library.mods.value))
        val folder = DiskFolder(File(dir, "backup"))
        val none: (String, Int, Int) -> Unit = { _, _, _ -> }
        val backup = LibraryBackup(old.library, old.book, old.packs)
        assertEquals(2, backup.save(folder, none).copied)
        folder.writes = 0
        old.add("00000000000c", "春日", byteArrayOf(3))
        old.library.update("00000000000b") { it.copy(name = "冬天") }
        val second = backup.save(folder, none)
        assertEquals(1 to 2, second.copied to second.kept)
        assertEquals("the new version and the index, beside its place and in it", 3, folder.writes)

        val phone = Shelf2(File(dir, "new"))
        phone.book.load(emptyList())
        val restored = LibraryBackup(phone.library, phone.book, phone.packs).restore(folder, "备份时", none)
        assertEquals(3 to emptyList<String>(), restored.copied to restored.failed)
        val names = phone.library.mods.value.associate { it.id to it.info.name }
        assertEquals("冬天", names["00000000000b"])
        assertEquals(5L, phone.library.get("00000000000a")!!.info.importedAt)
        assertFalse("the game is left alone", phone.library.mods.value.any { it.inUse })
        val presets = phone.book.presets.value.value.presets
        assertEquals(listOf("日常", "备份时"), presets.map { it.name })
        assertEquals(listOf("00000000000a"), presets[1].items.map { it.version })
        assertEquals(0, LibraryBackup(phone.library, phone.book, phone.packs).restore(folder, "x", none).copied)
    }

    @Test fun aBackupNeverForgetsWhatItStillHolds() = inFolder { dir ->
        val none: (String, Int, Int) -> Unit = { _, _, _ -> }
        val old = Shelf2(File(dir, "old"))
        for (c in "abc") old.add("00000000000$c", "M$c", byteArrayOf(c.code.toByte()), use = c == 'a')
        old.book.createPreset("日常", false, presetItems(old.library.mods.value))
        val disk = File(dir, "backup")
        LibraryBackup(old.library, old.book, old.packs).save(DiskFolder(disk), none)
        // Broken off at the first new version, before the others were looked at.
        old.library.add(old.library.get("00000000000a")!!.info.let { it.copy(id = "00000000000d", importedAt = 9, file = it.file.copy(sha1 = Hashes.sha1(byteArrayOf(8)))) }, byteArrayOf(8))
        val stopping = object : BackupFolder by DiskFolder(disk) {
            override suspend fun write(name: String, block: suspend (OutputStream) -> Unit) {
                if (name.endsWith(".zip")) { File(disk, name).writeText("half"); throw kotlinx.coroutines.CancellationException("stop") }
                DiskFolder(disk).write(name, block)
            }
        }
        assertTrue(runCatching { LibraryBackup(old.library, old.book, old.packs).save(stopping, none) }.isFailure)
        // Another phone uses the same folder.
        val other = Shelf2(File(dir, "other"))
        other.add("00000000000e", "Me", byteArrayOf(5))
        LibraryBackup(other.library, other.book, other.packs).save(DiskFolder(disk), none)
        // And the index itself is cut short the next time.
        File(disk, LibraryBackup.INDEX).run { copyTo(File(disk, "AMR-library.new.json")); writeText(readText().take(40)) }
        val phone = Shelf2(File(dir, "new"))
        val restored = LibraryBackup(phone.library, phone.book, phone.packs).restore(DiskFolder(disk), "备份时", none)
        assertEquals(emptyList<String>(), restored.failed)
        assertEquals("abce".map { "00000000000$it" }.toSet(), phone.library.mods.value.map { it.id }.toSet())
        assertEquals(listOf("日常", "备份时"), phone.book.presets.load().presets.map { it.name })
    }
}

class TransferServerTest {
    private class Fake(val dir: File) : TransferSource {
        val file = File(dir, "a.ab").apply { writeBytes(ByteArray(1000) { it.toByte() }) }
        val received = ArrayList<Pair<String, ByteArray>>()
        var room = true
        override fun hello() = HelloReply(1, "AMR", "phone", 1)
        override fun mods() = listOf(RemoteMod("a", "夏日", file = "a.ab", size = 1000, sha1 = Hashes.file("SHA-1", file)))
        override fun file(id: String) = file.takeIf { id == "a" }
        override fun preview(id: String, index: Int): File? = null
        override suspend fun pack(ids: List<String>, out: OutputStream) = out.write("pack:${ids.joinToString()}".toByteArray())
        override fun presets() = "{}"
        override suspend fun addPresets(text: String) = if (text == "good") 1 else 0
        override fun page() = "<html>".toByteArray()
        override fun receive(name: String, size: Long): TransferSource.Upload? = if (!room) null else object : TransferSource.Upload {
            override val id = "1"
            override val file = File(dir, "upload")
            override fun progress(done: Long) = Unit
            override fun finish(complete: Boolean) { if (complete) received += name to file.readBytes() else file.delete() }
        }
    }

    private class Answer(val code: Int, val body: ByteArray, val headers: Map<String, List<String>>)

    private fun call(server: TransferServer, path: String, key: String? = server.key, method: String = "GET", body: ByteArray? = null, headers: Map<String, String> = emptyMap()): Answer {
        val connection = URI("http://127.0.0.1:${server.port}$path").toURL().openConnection() as HttpURLConnection
        connection.requestMethod = method
        key?.let { connection.setRequestProperty("X-AMR-Key", it) }
        headers.forEach(connection::setRequestProperty)
        if (body != null) {
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
        }
        val code = connection.responseCode
        val stream = if (code >= 400) connection.errorStream else connection.inputStream
        return Answer(code, stream?.use { it.readBytes() } ?: ByteArray(0), connection.headerFields.filterKeys { it != null })
    }

    private fun serving(block: (TransferServer, Fake) -> Unit) = inFolder { dir ->
        val source = Fake(dir)
        val server = TransferServer(source, TransferServer.randomKey())
        server.start(0)
        try { block(server, source) } finally { server.stop() }
    }

    @Test fun nothingWithoutTheKey() = serving { server, _ ->
        for (path in listOf("/v1/hello", "/v1/mods", "/v1/mods/a/file", "/v1/presets", "/secret")) assertEquals(401, call(server, path, key = null).code)
        assertEquals(401, call(server, "/v1/uploads", key = null, method = "POST", body = byteArrayOf(1)).code)
        assertEquals(200, call(server, "/", key = null).code)
        assertEquals(200, call(server, "/v1/hello", key = server.key.lowercase().chunked(4).joinToString(" ")).code)
        repeat(10) { assertEquals(401, call(server, "/v1/hello", key = "WRONGKEY").code) }
        assertEquals("guessing is stopped, also for the right key from there", 429, call(server, "/v1/hello").code)
    }

    @Test fun theLibraryIsReadWholeOrInRanges() = serving { server, source ->
        val list = String(call(server, "/v1/mods").body)
        assertTrue(list, "夏日" in list && "\"sha1\"" in list)
        val file = call(server, "/v1/mods/a/file")
        assertArrayEquals(source.file.readBytes(), file.body)
        val part = call(server, "/v1/mods/a/file", headers = mapOf("Range" to "bytes=990-"))
        assertEquals(206, part.code)
        assertEquals("bytes 990-999/1000", part.headers["Content-Range"]?.single())
        assertArrayEquals(source.file.readBytes().copyOfRange(990, 1000), part.body)
        assertEquals(416, call(server, "/v1/mods/a/file", headers = mapOf("Range" to "bytes=1000-")).code)
        for (path in listOf("/v1/mods/..%2F..%2Fa/file", "/v1/mods/b/file", "/v1/mods/a/previews/0", "/v1/other")) assertEquals(path, 404, call(server, path).code)
        assertEquals("pack:a", String(call(server, "/v1/mods/a/pack").body))
        val ticket = Regex("/d/[A-Z2-9]+").find(String(call(server, "/v1/tickets", method = "POST", body = """{"ids":["a"]}""".toByteArray()).body))!!.value
        assertEquals("pack:a", String(call(server, ticket, key = null).body))
        assertEquals("a ticket is for once", 404, call(server, ticket, key = null).code)
        assertEquals(405, call(server, "/v1/mods", method = "DELETE").code)
    }

    @Test fun filesAreTakenInAndChecked() = serving { server, source ->
        val data = ByteArray(300_000) { (it * 7).toByte() }
        val sha1 = Hashes.sha1(data)
        assertEquals(201, call(server, "/v1/uploads?name=%E5%A4%8F%E6%97%A5.zip", method = "POST", body = data, headers = mapOf("X-Content-SHA1" to sha1)).code)
        assertEquals("夏日.zip", source.received.single().first)
        assertArrayEquals(data, source.received.single().second)
        assertEquals(422, call(server, "/v1/uploads?name=x", method = "POST", body = data, headers = mapOf("X-Content-SHA1" to "0".repeat(40))).code)
        source.room = false
        assertEquals(507, call(server, "/v1/uploads?name=x", method = "POST", body = byteArrayOf(1)).code)
        assertEquals(1, source.received.size)
        assertEquals(201, call(server, "/v1/presets", method = "POST", body = "good".toByteArray()).code)
        assertEquals(400, call(server, "/v1/presets", method = "POST", body = "bad".toByteArray()).code)
        // An upload that breaks off is not one.
        source.room = true
        Socket(InetAddress.getLoopbackAddress(), server.port).use {
            it.getOutputStream().write("POST /v1/uploads?name=x HTTP/1.1\r\nX-AMR-Key: ${server.key}\r\nContent-Length: 100\r\n\r\nshort".toByteArray())
        }
        Socket(InetAddress.getLoopbackAddress(), server.port).use {
            it.getOutputStream().write("POST /v1/uploads HTTP/1.1\r\nX-AMR-Key: ${server.key}\r\n\r\n".toByteArray())
            assertTrue(it.getInputStream().bufferedReader().readLine().contains("411"))
        }
        assertEquals(1, source.received.size)
    }

    @Test fun aBrokenArchiveEndsBrokenAndMobileNetworksGetNothing() = inFolder { dir ->
        val source = object : TransferSource by Fake(dir) {
            override suspend fun pack(ids: List<String>, out: OutputStream) { out.write(ByteArray(200_000)); throw java.io.IOException("gone") }
        }
        var offered = true
        val server = TransferServer(source, TransferServer.randomKey()) { offered }
        server.start(0)
        try {
            assertTrue(runCatching { call(server, "/v1/mods/a/pack") }.isFailure)
            // A spare connection that asks for nothing is no work under way.
            Socket(InetAddress.getLoopbackAddress(), server.port).use {
                Thread.sleep(100)
                assertEquals(0, server.active)
            }
            assertEquals(200, call(server, "/v1/hello").code)
            offered = false
            assertTrue(runCatching { call(server, "/v1/hello") }.isFailure)
        } finally {
            server.stop()
        }
    }

    @Test fun aClosedPageAnswersNoOne() = serving { server, _ ->
        val port = server.port
        server.pause()
        assertTrue(runCatching { Socket(InetAddress.getLoopbackAddress(), port).close() }.isFailure)
        server.start(port)
        assertEquals(200, call(server, "/v1/hello").code)
        assertTrue(TransferServer.isLocal(InetAddress.getByName("192.168.1.9")) && !TransferServer.isLocal(InetAddress.getByName("8.8.8.8")) && !TransferServer.isLocal(InetAddress.getByName("100.64.1.1")))
    }
}

class GameGateTest {
    @Test fun aChangeWaitsForTheGameOrClosesIt() = runBlocking {
        var running = true
        var mode = WhileRunning.ASK
        val asked = java.util.concurrent.atomic.AtomicInteger()
        val gate = GameGate({ asked.incrementAndGet(); running }, { mode }, poll = 10)
        fun state(expected: GateState) = runBlocking { kotlinx.coroutines.withTimeout(2000) { while (gate.state.value != expected) kotlinx.coroutines.delay(2) } }

        val now = async(kotlinx.coroutines.Dispatchers.Default) { gate.pass() }
        state(GateState.ASKING)
        gate.answer(true)
        assertTrue(now.await())
        assertEquals(GateState.OPEN, gate.state.value)

        val later = async(kotlinx.coroutines.Dispatchers.Default) { gate.pass() }
        state(GateState.ASKING)
        gate.answer(false)
        state(GateState.WAITING)
        // A dialog that is closed says so again. That changes nothing and does not make the wait a busy one.
        gate.answer(false)
        asked.set(0)
        kotlinx.coroutines.delay(100)
        assertTrue("${asked.get()}", asked.get() in 1..20)
        running = false
        assertFalse(later.await())

        running = true
        mode = WhileRunning.WAIT
        val changed = async(kotlinx.coroutines.Dispatchers.Default) { gate.pass() }
        state(GateState.WAITING)
        gate.answer(true)
        assertTrue(changed.await())
        mode = WhileRunning.CLOSE
        assertTrue(gate.pass())
        running = false
        mode = WhileRunning.ASK
        assertFalse(gate.pass())
    }
}
