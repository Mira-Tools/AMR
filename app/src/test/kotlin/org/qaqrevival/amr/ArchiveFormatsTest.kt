package org.qaqrevival.amr

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.qaqrevival.amr.library.ArchiveBatch
import org.qaqrevival.amr.library.ArchiveEntry
import org.qaqrevival.amr.library.ArchiveExtractor
import org.qaqrevival.amr.library.ArchiveInput
import org.qaqrevival.amr.library.ArchiveVolumes
import org.qaqrevival.amr.library.DisguisedArchive
import org.qaqrevival.amr.library.ExtractFailure
import org.qaqrevival.amr.library.ExtractResult
import org.qaqrevival.amr.library.Staged
import org.qaqrevival.amr.library.Streamed
import org.qaqrevival.amr.unity.NativeArchives
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

/** Archives of every kind made here, taken apart again and compared byte for byte. */
class ArchiveFormatsTest {
    @get:Rule val temp = TemporaryFolder()

    private val files = linkedMapOf(
        "立绘/a.ab" to Random(1).nextBytes(700_000), "立绘/cover.png" to ByteArray(90_000) { (it / 50).toByte() },
        "b.ab" to ByteArray(400_000) { (it * it / 77).toByte() }, "note.txt" to "hello".toByteArray(),
    )

    private fun seven(password: String? = null) = temp.newFile().also { file ->
        (if (password == null) SevenZOutputFile(file) else SevenZOutputFile(file, password.toCharArray())).use { out ->
            for ((name, data) in files) {
                out.putArchiveEntry(SevenZArchiveEntry().apply { this.name = name })
                out.write(data)
                out.closeArchiveEntry()
            }
        }
    }

    private fun zip(out: OutputStream) = ZipOutputStream(out).use { zip ->
        for ((name, data) in files) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(data)
        }
    }

    private fun zipBytes() = ByteArrayOutputStream().also(::zip).toByteArray()
    private fun tar(out: OutputStream) = TarArchiveOutputStream(out, "UTF-8").use { tar ->
        for ((name, data) in files) {
            tar.putArchiveEntry(TarArchiveEntry(name).apply { size = data.size.toLong() })
            tar.write(data)
            tar.closeArchiveEntry()
        }
    }

    private fun check(input: ArchiveInput?, vararg passwords: String): ExtractResult {
        val out = temp.newFolder()
        val result = input!!.use { ArchiveExtractor.extract(it, out, passwords.asSequence()) }
        if (result is ExtractResult.Ok) {
            assertEquals(files.keys.sorted(), out.walk().filter { it.isFile }.map { it.relativeTo(out).invariantSeparatorsPath }.toList().sorted())
            for ((name, data) in files) assertArrayEquals(name, data, File(out, name).readBytes())
        }
        return result
    }

    private fun write(name: String, bytes: ByteArray) = File(temp.newFolder(), name).apply { writeBytes(bytes) }

    @Test fun tarAndCompressedTar() {
        val plain = ByteArrayOutputStream().also(::tar).toByteArray()
        assertEquals(ExtractResult.Ok(null), check(ArchiveInput.of(write("a.tar", plain))))
        val gz = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(plain) } }.toByteArray()
        assertEquals(ExtractResult.Ok(null), check(ArchiveInput.of(write("a.tar.gz", gz))))
        val xz = ByteArrayOutputStream().also { out -> XZOutputStream(out, LZMA2Options(1)).use { it.write(plain) } }.toByteArray()
        assertEquals(ExtractResult.Ok(null), check(ArchiveInput.of(write("a.tar.xz", xz))))
        if (NativeArchives.available) assertEquals(ExtractResult.Ok(null), check(ArchiveInput.of(write("a.tar.zst", zstd(plain)))))
        // One file by itself keeps its name without the ending.
        val out = temp.newFolder()
        val single = ByteArrayOutputStream().also { gzip -> GZIPOutputStream(gzip).use { it.write(files.getValue("b.ab")) } }.toByteArray()
        ArchiveInput.of(write("b.ab.gz", single)).use { assertEquals(ExtractResult.Ok(null), ArchiveExtractor.extract(it, out, emptySequence())) }
        assertArrayEquals(files.getValue("b.ab"), File(out, "b.ab").readBytes())
    }

    /** Two frames of stored blocks with a skippable frame between them. */
    private fun zstd(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        fun number(value: Long, bytes: Int) = repeat(bytes) { out.write((value ushr (8 * it)).toInt()) }
        for (half in listOf(data.copyOf(data.size / 2), data.copyOfRange(data.size / 2, data.size))) {
            number(0xFD2FB528, 4)
            out.write(0xA0) // One segment, its size in four bytes.
            number(half.size.toLong(), 4)
            for (at in half.indices step 100_000) {
                val size = minOf(100_000, half.size - at)
                number((size.toLong() shl 3) or (if (at + size == half.size) 1 else 0), 3)
                out.write(half, at, size)
            }
            number(0x184D2A50, 4)
            number(3, 4)
            out.write(ByteArray(3))
        }
        return out.toByteArray()
    }

    @Test fun passwordsOfZipAnd7z() {
        for ((method, strength) in listOf(EncryptionMethod.AES to AesKeyStrength.KEY_STRENGTH_256, EncryptionMethod.AES to AesKeyStrength.KEY_STRENGTH_128,
            EncryptionMethod.ZIP_STANDARD to AesKeyStrength.KEY_STRENGTH_256)) for (stored in listOf(false, true)) {
            val file = File(temp.newFolder(), "locked.zip")
            ZipFile(file, "密码 1".toCharArray()).use { zip ->
                for ((name, data) in files) zip.addStream(data.inputStream(), ZipParameters().apply {
                    fileNameInZip = name
                    isEncryptFiles = true
                    encryptionMethod = method
                    aesKeyStrength = strength
                    compressionMethod = if (stored) CompressionMethod.STORE else CompressionMethod.DEFLATE
                })
            }
            assertEquals(ExtractResult.NeedsPassword("locked.zip", false), check(ArchiveInput.of(file)))
            assertEquals(ExtractResult.NeedsPassword("locked.zip", true), check(ArchiveInput.of(file), "nope", "x"))
            assertEquals(ExtractResult.Ok("密码 1"), check(ArchiveInput.of(file), "nope", "密码 1"))
        }
        val locked = seven("secret")
        assertEquals(ExtractResult.NeedsPassword(locked.name, false), check(ArchiveInput.of(locked)))
        assertEquals(ExtractResult.NeedsPassword(locked.name, true), check(ArchiveInput.of(locked), "nope"))
        assertEquals(ExtractResult.Ok("secret"), check(ArchiveInput.of(locked), "nope", "secret"))
    }

    @Test fun volumesInOrderAndMissing() {
        val bytes = seven().readBytes()
        val folder = temp.newFolder()
        val parts = bytes.toList().chunked(300_000).mapIndexed { i, part -> File(folder, "包.7z.%03d".format(i + 1)).apply { writeBytes(part.toByteArray()) } }
        assertTrue(parts.size > 2)
        assertEquals(listOf(parts), ArchiveVolumes.group(parts.shuffled(Random(3))) { it.name })
        assertEquals(ExtractResult.Ok(null), check(ArchiveInput.of(parts)))
        // A zip cut into pieces is not a split zip, whose volumes the directory knows about.
        val zipped = zipBytes()
        val pieces = (0..2).map { i -> File(folder, "b.zip.00${i + 1}").apply { writeBytes(zipped.copyOfRange(zipped.size * i / 3, zipped.size * (i + 1) / 3)) } }
        assertEquals(ExtractResult.Ok(null), check(ArchiveInput.of(pieces)))

        val split = File(temp.newFolder(), "s.zip")
        ZipFile(split).use { zip ->
            zip.createSplitZipFileFromFolder(temp.newFolder().also { root ->
                for ((name, data) in files) File(root, name).apply { parentFile!!.mkdirs() }.writeBytes(data)
            }, ZipParameters().apply { isIncludeRootFolder = false }, true, 300_000)
        }
        val volumes = ArchiveVolumes.group(split.parentFile!!.listFiles()!!.toList()) { it.name }.single()
        assertEquals(split, volumes.last())
        assertTrue(volumes.size > 2)
        assertEquals(ExtractResult.Ok(null), check(ArchiveInput.of(volumes)))

        assertNull(ArchiveVolumes.missing(listOf("a.part1.rar", "a.part2.rar")))
        assertEquals("a.part01.rar", ArchiveVolumes.missing(listOf("a.part02.rar", "a.part03.rar")))
        assertEquals("a.7z.002", ArchiveVolumes.missing(listOf("a.7z.001", "a.7z.003")))
        assertEquals("a.zip", ArchiveVolumes.missing(listOf("a.z01", "a.z02")))
        assertEquals("a.r01", ArchiveVolumes.next(listOf("a.rar", "a.r00")))
        assertEquals(listOf(listOf("x.rar", "x.r00", "x.r01"), listOf("y.rar"), listOf("z.zip")),
            ArchiveVolumes.group(listOf("x.r01", "x.rar", "y.rar", "z.zip", "x.r00")) { it })
        assertEquals("a.rar", ArchiveVolumes.title(listOf("a.part1.rar", "a.part2.rar")))
    }

    /** RAR 4 without compression: a mark, a main header, files and an end block in every volume. */
    private fun rar(volumeSize: Int): List<ByteArray> {
        fun crc(vararg data: ByteArray) = java.util.zip.CRC32().apply { data.forEach(::update) }.value
        fun block(type: Int, flags: Int, body: ByteArray, sizeBytes: Int = 0): ByteArray {
            val size = 7 + body.size
            val head = byteArrayOf(type.toByte(), flags.toByte(), (flags shr 8).toByte(), size.toByte(), (size shr 8).toByte())
            val sum = crc(head, body).toInt()
            return byteArrayOf(sum.toByte(), (sum shr 8).toByte()) + head + body
        }
        fun number(value: Long, bytes: Int) = ByteArray(bytes) { (value ushr (8 * it)).toByte() }
        val volumes = ArrayList<ByteArrayOutputStream>()
        fun begin() = volumes.add(ByteArrayOutputStream().apply {
            write(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 7, 0))
            write(block(0x73, 0x11 or if (volumes.isEmpty()) 0x100 else 0, ByteArray(6)))
        })
        begin()
        for ((name, data) in files.filterKeys { it.all { c -> c.code < 128 } }) {
            var at = 0
            do {
                val room = volumeSize - volumes.last().size()
                val part = data.copyOfRange(at, minOf(data.size, at + room))
                val more = at + part.size < data.size
                val title = name.replace('/', '\\').toByteArray()
                val sum = if (more) crc(part) else crc(data)
                volumes.last().write(block(0x74, 0x8000 or (if (at > 0) 1 else 0) or (if (more) 2 else 0),
                    number(part.size.toLong(), 4) + number(data.size.toLong(), 4) + 2 + number(sum, 4) + number(0x5A215A21, 4) + 29 + 0x30 +
                        number(title.size.toLong(), 2) + number(0x20, 4) + title))
                volumes.last().write(part)
                at += part.size
                if (more) { volumes.last().write(block(0x7B, 1, ByteArray(0))); begin() }
            } while (more)
        }
        volumes.last().write(block(0x7B, 0, ByteArray(0)))
        return volumes.map { it.toByteArray() }
    }

    @Test fun rarVolumesAreReadWhereTheyAre() {
        fun names(result: ExtractResult, out: File) = if (result is ExtractResult.Ok) out.walk().filter { it.isFile }.map { it.name to it.length() }.toMap() else null
        val expected = mapOf("b.ab" to 400_000L, "note.txt" to 5L)
        val folder = temp.newFolder()
        val whole = File(folder, "one.rar").apply { writeBytes(rar(Int.MAX_VALUE).single()) }
        val parts = rar(150_000).mapIndexed { i, bytes -> File(folder, "v.part${i + 1}.rar").apply { writeBytes(bytes) } }
        assertEquals(3, parts.size)
        val cut = whole.readBytes().let { bytes -> (0..1).map { i -> File(folder, "c.rar.00${i + 1}").apply { writeBytes(bytes.copyOfRange(bytes.size * i / 2, bytes.size * (i + 1) / 2)) } } }
        for (files in listOf(listOf(whole), parts, cut)) {
            val out = temp.newFolder()
            val result = ArchiveInput.of(files).use { ArchiveExtractor.extract(it, out, emptySequence()) }
            assertEquals("${files.map { it.name }} $result", expected, names(result, out))
            assertArrayEquals(this.files.getValue("b.ab"), File(out, "b.ab").readBytes())
        }
        // Damage in the middle of a file that runs over all volumes.
        val worn = parts.map { File(temp.newFolder(), it.name).apply { writeBytes(it.readBytes()) } }
        worn[1].writeBytes(worn[1].readBytes().also { it[70_000] = (it[70_000] + 1).toByte() })
        val damaged = ArchiveInput.of(worn).use { ArchiveExtractor.extract(it, temp.newFolder(), emptySequence()) } as ExtractResult.Failed
        assertEquals(ExtractFailure.DAMAGED, damaged.reason)
        val short = ArchiveInput.of(parts.dropLast(1)).use { ArchiveExtractor.extract(it, temp.newFolder(), emptySequence()) } as ExtractResult.Failed
        assertEquals(ExtractFailure.MISSING_VOLUME to "v.part3.rar", short.reason to short.value)
    }

    private fun png(): ByteArray = ByteArrayOutputStream().apply {
        write(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))
        fun chunk(type: String, size: Int) {
            for (shift in listOf(24, 16, 8, 0)) write(size ushr shift)
            write(type.toByteArray()); write(ByteArray(size) { 7 }); write(ByteArray(4))
        }
        chunk("IHDR", 13); chunk("IDAT", 5000); chunk("IEND", 0)
    }.toByteArray()

    private fun jpeg() = ByteArrayOutputStream().apply {
        // The preview in the first segment ends like a picture of its own.
        write(byteArrayOf(-1, -40, -1, -31, 0, 8, -1, -40, -1, -39, 1, 1, -1, -38, 0, 4, 1, 1))
        repeat(1 shl 20) { write(if (it % 9 == 0) 0xFF else 3); if (it % 9 == 0) write(0) }
        write(byteArrayOf(-1, -39))
    }.toByteArray()

    private fun mp4() = ByteArrayOutputStream().apply {
        write(byteArrayOf(0, 0, 0, 16) + "ftypisom".toByteArray() + ByteArray(4))
        write(byteArrayOf(0, 0, 64, 8) + "mdat".toByteArray() + ByteArray(16384) { 'P'.code.toByte() })
    }.toByteArray()

    @Test fun archivesBehindPicturesAndVideos() {
        for ((name, front) in listOf("a.png" to png(), "a.jpg" to jpeg(), "a.mp4" to mp4(), "a.bin" to Random(5).nextBytes(1_400_000))) {
            for (archive in listOf(zipBytes(), seven().readBytes())) {
                val file = write(name, front + archive)
                val input = ArchiveInput.of(file)
                assertNull(input.type)
                assertEquals(name, name == "a.bin", DisguisedArchive.find(input, thorough = false) == null)
                assertEquals(name, ExtractResult.Ok(null), check(DisguisedArchive.find(input, thorough = true)))
            }
            ArchiveInput.of(write(name, front)).use { assertNull(DisguisedArchive.find(it, thorough = true)) }
        }
        // As Mira writes it: a mark, then the archive combined with a key.
        val key = byteArrayOf(-91, -93, 127, -47, -114, 66, -71, 106, -16, 29, 83, -56, 116, 43, -26, -111)
        val hidden = zipBytes().also { for (i in it.indices) it[i] = (it[i].toInt() xor key[i % 16].toInt()).toByte() }
        assertEquals(ExtractResult.Ok(null), check(DisguisedArchive.find(ArchiveInput.of(write("m.mp4", mp4() + "QAQM0002".toByteArray() + hidden)), thorough = false)))
    }

    @Test fun aZipEndsWhereItSaysItDoes() {
        val bytes = ByteArrayOutputStream().also { out -> ZipOutputStream(out).use { it.putNextEntry(java.util.zip.ZipEntry("a.ab")); it.write(ByteArray(8 shl 20)); it.closeEntry() } }.toByteArray()
        // The directory gives ten bytes for eight megabytes of zeros.
        val directory = (0 until bytes.size - 4).last { bytes[it] == 'P'.code.toByte() && bytes[it + 1] == 'K'.code.toByte() && bytes[it + 2] == 1.toByte() && bytes[it + 3] == 2.toByte() }
        for (i in 0..3) bytes[directory + 24 + i] = if (i == 0) 10 else 0
        val target = temp.newFolder()
        var most = 0L
        val result = ArchiveInput.of(write("a.zip", bytes)).use {
            ArchiveExtractor.extract(it, target, emptySequence()) { most = maxOf(most, File(target, "a.ab").length()) }
        }
        assertEquals(ExtractFailure.DAMAGED, (result as ExtractResult.Failed).reason)
        assertTrue("$most", most < 1 shl 20)
    }

    @Test fun damageAfterAGoodFileIsNotAWrongPassword() {
        val zip = write("d.zip", zipBytes())
        zip.writeBytes(zip.readBytes().also { bytes -> for (i in 720_000..720_400) bytes[i] = 0 })
        val result = check(ArchiveInput.of(zip), "maybe") as ExtractResult.Failed
        assertEquals(ExtractFailure.DAMAGED, result.reason)
    }

    /** Files are taken while later ones are still packed, deleted by whoever took them, and never pile up. */
    @Test fun streamsWhileUnpacking() = runBlocking {
        val archive = temp.newFile("many.zip")
        ZipOutputStream(archive.outputStream()).use { zip ->
            repeat(40) { zip.putNextEntry(ZipEntry("$it.ab")); zip.write(ByteArray(10_000) { it.toByte() }) }
        }
        val dir = temp.newFolder()
        val seen = ArrayList<String>()
        var most = 0
        var ended = false
        val failures = ArrayList<String>()
        val batch = ArchiveBatch(dir) { false }
        val locked = batch.run(listOf(Staged(archive.name, "t", archive, "b")), null, { _, _, _, _ -> }, { name, _ -> failures += name },
            stream = { _, files: List<ArchiveEntry>, _, _ ->
                assertEquals(40, files.size)
                object : Streamed {
                    override suspend fun take(name: String, file: File) {
                        delay(2)
                        assertEquals(10_000L, file.length())
                        most = maxOf(most, dir.walk().count { it.isFile })
                        file.delete()
                        seen += name
                    }
                    override suspend fun finish() { ended = true }
                }
            }) { _, _, _ -> fail("Streamed files are not looked at again") }
        assertTrue(locked.isEmpty() && failures.isEmpty() && ended)
        assertEquals((0 until 40).map { "$it.ab" }, seen)
        assertTrue("$most files waiting", most <= 6)
    }

    @Test fun nativeAndJavaReadersAgree() {
        assumeTrue("set -Pamr.nativeTest", NativeArchives.available)
        assertEquals(ExtractResult.Ok(null), check(ArchiveInput.of(seven())))
        val truncated = write("t.7z", seven().readBytes().let { it.copyOf(it.size / 2) })
        assertEquals(ExtractFailure.DAMAGED, (check(ArchiveInput.of(truncated)) as ExtractResult.Failed).reason)
    }
}
