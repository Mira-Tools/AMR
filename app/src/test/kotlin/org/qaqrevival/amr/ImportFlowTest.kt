package org.qaqrevival.amr

import android.content.ContextWrapper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.qaqrevival.amr.catalog.CharacterCatalog
import org.qaqrevival.amr.core.Hashes
import org.qaqrevival.amr.core.OperationLog
import org.qaqrevival.amr.engine.AppliedStore
import org.qaqrevival.amr.engine.ApplyEngine
import org.qaqrevival.amr.engine.BackupStore
import org.qaqrevival.amr.engine.GameSession
import org.qaqrevival.amr.engine.Progress
import org.qaqrevival.amr.game.GameIndex
import org.qaqrevival.amr.game.GamePaths
import org.qaqrevival.amr.game.GameServer
import org.qaqrevival.amr.library.ImportItem
import org.qaqrevival.amr.library.ImportOutcome
import org.qaqrevival.amr.library.ImportSource
import org.qaqrevival.amr.library.ModImporter
import org.qaqrevival.amr.library.ModLibrary
import org.qaqrevival.amr.privileged.GameFs
import org.qaqrevival.amr.privileged.RemoteEntry
import org.qaqrevival.amr.unity.assets.BundleContents
import org.qaqrevival.amr.unity.assets.ClassId
import org.qaqrevival.amr.unity.assets.ParsedObject
import org.qaqrevival.amr.unity.assets.Textures
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.merge.BundleParts
import org.qaqrevival.amr.unity.merge.LooseArtwork
import org.qaqrevival.amr.unity.merge.SoundPatch
import org.qaqrevival.amr.unity.merge.TextureCodec
import org.qaqrevival.amr.unity.serialized.SerializedFile
import org.qaqrevival.amr.unity.serialized.UnityString
import org.qaqrevival.amr.viewer.ViewerMedia
import org.qaqrevival.amr.work.ImportDecision
import org.qaqrevival.amr.work.Stopper
import org.qaqrevival.amr.work.TargetQuestion
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Whole imports on plain files: a game folder made of real bundles, archives made of changed ones.
 * Needs Android bundles under -Pamr.samples and the PC client's under -Pamr.bundles.
 */
class ImportFlowTest {
    @get:Rule val temp = TemporaryFolder()

    /** Files read whole from the game folder, to see that nothing is read more often than it has to be. */
    private class CountingFs(private val inner: LocalFs = LocalFs()) : GameFs by inner {
        val reads = ArrayList<String>()
        override fun readBytes(path: String) = inner.readBytes(path).also { reads += path.substringAfterLast('/') }
        override fun writeBytes(path: String, bytes: ByteArray) = inner.writeBytes(path, bytes)
        override fun statMany(paths: List<String>) = paths.map(inner::stat)
        override fun exists(path: String) = inner.exists(path)
        override fun find(root: String, suffixes: List<String>, maxDepth: Int, limit: Int): List<RemoteEntry> =
            File(root).walk().maxDepth(maxDepth).filter { it.isFile }.map { inner.stat(it.path.replace('\\', '/'))!! }.toList()
    }

    private inner class World {
        val fs = CountingFs()
        val paths = GamePaths(GameServer.OFFICIAL, temp.newFolder().path.replace('\\', '/'))
        private val listed = LinkedHashMap<String, String>()
        private val assets = LinkedHashMap<String, List<String>>()
        val library = ModLibrary(temp.newFolder("library-${System.nanoTime()}"), File(temp.newFolder(), "parts.json"))
        private val log = File(temp.newFolder(), "log")
        val questions = ArrayList<TargetQuestion>()
        val asked = ArrayList<String>()

        fun add(logical: String, bytes: ByteArray?, names: List<String> = emptyList()) {
            if (bytes != null) File(paths.bundle(logical)).apply { parentFile!!.mkdirs(); writeBytes(bytes) }
            listed[logical] = """{"name":"$logical","hash":"x","md5":"${bytes?.let(Hashes::md5)}","abSize":${bytes?.size ?: 1}}"""
            if (names.isNotEmpty()) assets[logical] = names
        }

        fun session(): GameSession {
            val name = "0123456789abcdef0123456789abcdef.idx"
            File(paths.bundle(name)).apply { parentFile!!.mkdirs(); writeBytes(manifest(assets)) }
            File(paths.hotUpdateList).writeText("""{"versionId":"v1","manifestName":"$name","abInfos":[${listed.values.joinToString()}]}""")
            return GameSession(GameServer.OFFICIAL, null, fs, GameIndex.parse(File(paths.hotUpdateList).readText()), paths)
        }

        val media = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ViewerMedia::class.java)) { _, _, _ -> null } as ViewerMedia
        private val codec = TextureCodec { tex -> Textures.decodeSoftware(tex) ?: IntArray(tex.width * tex.height) { -0x1000000 or tex.data[it % tex.data.size].toInt() * 0x10101 } }
        private val texts = org.qaqrevival.amr.core.Texts { id, args -> "$id:" + args.joinToString("|") }
        val staging = temp.newFolder()
        private val context = object : ContextWrapper(null) { override fun getFilesDir() = temp.root }
        val importer = ModImporter(context, library, CharacterCatalog(context),
            ApplyEngine(library, BackupStore(temp.newFolder()), AppliedStore(temp.newFolder()), OperationLog(log), codecProvider = { codec }, texts = texts),
            OperationLog(log), media, texts, { staging }, pixels = { file ->
                // `name.png` holds its own size: the game's pictures are never opened.
                val (w, h) = file.readText().split('x').map { it.toInt() }
                LooseArtwork.Pixels(w, h, IntArray(w * h) { (128 + it % 100 shl 24) or it % 256 })
            })

        suspend fun import(path: File, stopper: Stopper = Stopper(), answer: (TargetQuestion) -> Set<Int> = { emptySet() }, progress: Progress = Progress { _, _, _ -> }) =
            import(listOf(path), stopper, answer, progress)

        suspend fun import(picked: List<File>, stopper: Stopper = Stopper(), answer: (TargetQuestion) -> Set<Int> = { emptySet() }, progress: Progress = Progress { _, _, _ -> }): ImportOutcome {
            if (!library.loaded.value) library.load()
            fs.reads.clear()
            return importer.import(picked.map { ImportItem(ImportSource.Remote(it.path.replace('\\', '/'))) }, fs, session(), null, null, progress, stopper,
                { questions += it; answer(it) }) { held -> held.comparisons.associate { it.id to ImportDecision.BOTH } }
        }
    }

    /** The game's list of assets: a signature, then a FlatBuffer with bundle names and assets that point at them. */
    private fun manifest(assets: Map<String, List<String>>): ByteArray {
        val out = ByteBuffer.allocate(200_000).order(ByteOrder.LITTLE_ENDIAN)
        out.position(128 + 4)
        fun here() = out.position() - 128
        fun vtable(vararg fields: Int): Int {
            val at = here()
            out.putShort((4 + fields.size * 2).toShort()).putShort(16)
            fields.forEach { out.putShort(it.toShort()) }
            if (out.position() % 4 != 0) out.putShort(0)
            return at
        }
        val rootTable = vtable(0, 4, 8)
        val bundleTable = vtable(4)
        val assetTable = vtable(0, 4, 0, 8)
        fun table(vtable: Int, size: Int): Int { val at = here(); out.putInt(at - vtable); repeat(size) { out.putInt(0) }; return at }
        fun point(from: Int) { out.putInt(128 + from, here() - from) }
        fun string(value: String) { val bytes = value.toByteArray(); out.putInt(bytes.size).put(bytes); while (out.position() % 4 != 0) out.put(0) }
        fun vector(count: Int): Int { out.putInt(count); val at = here(); repeat(count) { out.putInt(0) }; return at }
        val root = table(rootTable, 2)
        out.putInt(128, root)
        point(root + 4)
        val names = assets.keys.toList()
        val bundles = vector(names.size)
        for ((i, name) in names.withIndex()) {
            point(bundles + i * 4)
            val at = table(bundleTable, 1)
            point(at + 4)
            string(name)
        }
        point(root + 8)
        val rows = assets.entries.flatMapIndexed { i, (_, paths) -> paths.map { i to it } }
        val list = vector(rows.size)
        for ((i, row) in rows.withIndex()) {
            point(list + i * 4)
            val at = table(assetTable, 2)
            out.putInt(128 + at + 4, row.first)
            point(at + 8)
            string(row.second)
        }
        return out.array().copyOf(out.position())
    }

    private fun sample(name: String): ByteArray {
        val file = System.getProperty("amr.samples")?.let { File(it) }?.walk()?.firstOrNull { it.invariantSeparatorsPath.endsWith(name) }
        assumeTrue("set -Pamr.samples", file != null)
        return file!!.readBytes()
    }

    /** Every texture of the bundle with every other byte changed: another picture, not a similar one. */
    private fun changed(bytes: ByteArray, seed: Int): ByteArray {
        val bundle = BundleFile.read(bytes)
        val sf = SerializedFile.view(bundle.serializedNodes.single().data)
        val resources = bundle.nodes.filter { !it.isSerializedFile }.associateBy { it.path }
        for (obj in sf.objects) if (obj.classId == ClassId.TEXTURE_2D) {
            val stream = ParsedObject(sf, obj).value["m_StreamData"] as Map<*, *>
            val node = resources[stream["path"].toString().substringAfterLast('/')] ?: continue
            val at = (stream["offset"] as Number).toInt()
            for (i in at until at + (stream["size"] as Number).toInt() step 2) node.data[i] = (node.data[i].toInt() xor seed).toByte()
        }
        return bundle.write()
    }

    private fun zip(vararg files: Pair<String, ByteArray>) = temp.newFile("pack-${System.nanoTime()}.zip").also { file ->
        ZipOutputStream(file.outputStream()).use { zip -> for ((name, data) in files) { zip.putNextEntry(ZipEntry(name)); zip.write(data) } }
    }

    @Test fun aBundleOfManyPartsReadsTheOriginalOnce() = runBlocking {
        val original = sample("skinpack/char_002_amiya.ab")
        val world = World().apply { add("skinpack/char_002_amiya.ab", original) }
        val parts = BundleParts.inspect(original)!!.objects.size
        assertTrue(parts > 3)
        val outcome = world.import(zip("mod/skinpack/char_002_amiya.ab" to changed(original, 0x55), "mod/preview.png" to ByteArray(9)))
        assertEquals(outcome.failures.toString(), emptyList<String>(), outcome.failures)
        assertEquals(parts, outcome.imported.sumOf { it.parts.size })
        assertEquals(listOf("char_002_amiya.ab"), world.fs.reads)
        assertTrue("nothing is left behind", world.staging.walk().none { it.isFile })
        for (info in outcome.imported) assertEquals(info.file.sha1, Hashes.file("SHA-1", world.library.fileOf(info)))
    }

    @Test fun bundlesAreTakenFromAnArchiveOneByOneAndAStopKeepsThem() = runBlocking {
        val a = sample("skinpack/char_002_amiya.ab")
        val b = sample("skinpack/char_4133_logos.ab")
        fun world() = World().apply { add("skinpack/char_002_amiya.ab", a); add("skinpack/char_4133_logos.ab", b) }
        val pack = zip("a/skinpack/char_002_amiya.ab" to changed(a, 0x55), "a/cover.png" to ByteArray(5), "b/skinpack/char_4133_logos.ab" to changed(b, 0x55))
        val all = world()
        val done = all.import(pack)
        assertEquals(setOf("skinpack/char_002_amiya.ab", "skinpack/char_4133_logos.ab"), done.imported.mapTo(HashSet()) { it.file.logical })
        assertTrue(done.failures.isEmpty())
        assertFalse(done.stopped)

        val world = world()
        val stopper = Stopper()
        val part = world.import(pack, stopper, progress = { step, done, total -> if (total == 2 && done == 1 && "logos" in step) stopper.stop() })
        assertTrue(part.stopped)
        assertEquals(setOf("skinpack/char_002_amiya.ab"), part.imported.mapTo(HashSet()) { it.file.logical })
        assertEquals(part.imported.map { it.id }.toSet(), world.library.mods.value.map { it.id }.toSet())
        assertTrue(world.staging.walk().none { it.isFile })
    }

    private fun wav(frames: Int) = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(32000).putInt(64000).putShort(2).putShort(16)
        put("data".toByteArray()).putInt(frames * 2)
        repeat(frames) { putShort((it * 97).toShort()) }
    }.array()

    /** A voice bundle of the PC client, marked as Android's and made to belong to one language folder. */
    private fun voice(language: String): Pair<ByteArray, List<String>> {
        val root = System.getProperty("amr.bundles")?.let { File(it, "audio/sound_beta_2") }
        val file = root?.walk()?.firstOrNull { it.extension == "ab" && it.length() in 200_000..3_000_000 && SoundPatch.clips(BundleFile.read(it)).size > 3 }
        assumeTrue("set -Pamr.bundles", file != null)
        val bundle = BundleFile.read(file!!)
        val node = bundle.serializedNodes.single()
        val sf = SerializedFile.view(node.data)
        sf.targetPlatform = 13
        val names = ArrayList<String>()
        for (obj in sf.objects) {
            val parsed = ParsedObject(sf, obj)
            if (obj.classId == ClassId.AUDIO_CLIP) { names += "CN_%03d".format(names.size + 1); parsed.value["m_Name"] = UnityString.of(names.last()) }
            else if (obj.classId == ClassId.ASSET_BUNDLE) parsed.value["m_AssetBundleName"] = UnityString.of("audio/sound_beta_2/$language/char_002_amiya.ab")
            else continue
            obj.data = parsed.encode()
        }
        node.data = sf.write()
        return bundle.write() to names
    }

    @Test fun recordingsGoToTheLanguagesOnThePhone() = runBlocking {
        val world = World()
        val (japanese, names) = voice("voice")
        val (chinese, _) = voice("voice_cn")
        fun logical(language: String) = "audio/sound_beta_2/$language/char_002_amiya.ab"
        for ((language, bytes) in listOf("voice" to japanese, "voice_cn" to chinese, "voice_en" to null))
            world.add(logical(language), bytes, names.map { "dyn/audio/sound_beta_2/$language/char_002_amiya/${it.lowercase()}.ogg" })
        val lines = arrayOf("char_002_amiya/001.wav" to wav(5000), "char_002_amiya/CN_002.wav" to wav(6000))
        val outcome = world.import(zip(*lines), answer = { setOf(1) })
        assertEquals(outcome.failures.toString(), 0, outcome.failures.size)
        assertEquals(listOf(logical("voice"), logical("voice_cn")), world.questions.single().options)
        assertTrue(world.questions.single().several)
        val info = outcome.imported.single()
        assertEquals(logical("voice_cn"), info.file.logical)
        assertEquals(2, info.file.delta!!.size)
        assertEquals(5000f / 32000, BundleContents.read(BundleFile.read(world.library.fileOf(info))).sounds.single { it.name == "CN_001" }.seconds, 1e-6f)

        // A converted pack names the language itself.
        world.questions.clear()
        val ini = "[mod]\ncharacter = char_002_amiya\nvoice_group = voice".toByteArray()
        val named = world.import(zip("x/mod.ini" to ini, "x/003.wav" to wav(700)))
        assertEquals(logical("voice"), named.imported.single().file.logical)
        assertTrue(world.questions.isEmpty())

        // An archive inside another one names the operator by its own name.
        val nested = zip("char_002_amiya.zip" to zip("voice/002.wav" to wav(1234)).readBytes(), "char_003_kalts.zip" to zip("read me.txt" to ByteArray(3)).readBytes())
        assertEquals(listOf(logical("voice")), world.import(nested).imported.map { it.file.logical })

        // Picked one by one, files of the same folder are still taken together.
        val folder = temp.newFolder()
        val picked = listOf(File(folder, "004.wav").apply { writeBytes(wav(300)) }, File(folder, "mod.ini").apply { writeBytes(ini) })
        assertEquals(listOf(logical("voice")), world.import(picked).imported.map { it.file.logical })
        // The scan offers the first volume; the others are looked for next to it.
        val whole = zip("mod.ini" to ini, "x/002.wav" to wav(20_000)).readBytes()
        val volumes = (0..2).map { i -> File(folder, "包.zip.00${i + 1}").apply { writeBytes(whole.copyOfRange(whole.size * i / 3, whole.size * (i + 1) / 3)) } }
        world.import(volumes.first()).let { assertEquals("${it.failures} ${it.duplicates} ${it.identical}", 1, it.imported.size) }
        volumes[1].delete()
        assertTrue("包.zip.002" in world.import(volumes.first()).failures.single())

        // A bundle for a language that is not here is offered for the ones that are.
        val english = voice("voice_en").first.let { SoundPatch.apply(BundleFile.read(it), mapOf("cn_001" to org.qaqrevival.amr.unity.audio.SoundFile.read(wav(900))))!!.first }
        // The clip has to stay a file of its own for it to be told from the game's recordings.
        val moved = world.import(zip("char_002_amiya.ab" to english), answer = { it.options.indices.toSet() })
        assertEquals(listOf(logical("voice"), logical("voice_cn")), world.questions.single().options)
        assertEquals(setOf(logical("voice"), logical("voice_cn")), moved.imported.mapTo(HashSet()) { it.file.logical })
        val lost = world.import(zip("someone/001.wav" to wav(10)))
        assertEquals(1, lost.failures.size)
    }

    @Test fun picturesAreFoundByTheGamesNamesAndAskedAboutWhenSeveralFit() = runBlocking {
        val portrait = sample("avg_1037_amiya3_1.ab")
        val contents = BundleContents.read(BundleFile.read(portrait))
        val logical = contents.assetBundleName!!.lowercase()
        val picture = (contents.images + contents.faces.map { it.body }).first()
        val stem = logical.substringAfterLast('/').removeSuffix(".ab")
        val world = World()
        world.add(logical, portrait, listOf("dyn/avg/characters/$stem.prefab"))
        val size = "${picture.width}x${picture.height}".toByteArray()
        val outcome = world.import(zip("${picture.name}.png" to size, "some cover.png" to "3x3".toByteArray()))
        assertEquals(outcome.failures.toString(), 0, outcome.failures.size)
        assertEquals(logical, outcome.imported.single().file.logical)
        assertTrue(picture.texture.color.pathId in outcome.imported.single().file.delta!!)
        val nothing = world.import(zip("no_such_thing.png" to size))
        assertEquals(1, nothing.failures.size)
        assertTrue(nothing.imported.isEmpty())
    }
}
