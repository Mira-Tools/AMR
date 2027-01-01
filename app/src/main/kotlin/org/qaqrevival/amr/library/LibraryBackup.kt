package org.qaqrevival.amr.library

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.qaqrevival.amr.core.AppJson
import org.qaqrevival.amr.engine.Progress
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** The folder a backup is kept in: a flat list of files. */
interface BackupFolder {
    /** Every file with its size. */
    fun files(): Map<String, Long>
    suspend fun write(name: String, block: suspend (OutputStream) -> Unit)
    fun read(name: String): InputStream?
    fun delete(name: String)
}

/** What a backup did or found. [failed] are lines for the user. */
class BackupResult(val copied: Int, val kept: Int, val failed: List<String> = emptyList(), val bytes: Long = 0)

/**
 * The whole library in a folder the user picked, where it outlives the app: an archive for each
 * version, which can also be imported by itself, and an index with their records, the presets and
 * what was in use. A later backup into the same folder adds only what is new.
 */
class LibraryBackup(private val library: ModLibrary, private val book: ChoiceBook, private val packs: ModPacks,
                    private val reason: (Throwable) -> String = { it.message ?: it.javaClass.simpleName }) {
    @Serializable
    private data class Entry(val file: String, val size: Long, val record: ModInfo)

    @Serializable
    private data class Index(
        val format: String = FORMAT, val version: Int = 1, val time: Long = 0, val mods: List<Entry> = emptyList(),
        val presets: PresetList = PresetList(), val rotations: RotationList = RotationList(), val chosen: List<String> = emptyList(),
    )

    private fun index(folder: BackupFolder): Index? = listOf(INDEX, INCOMING).firstNotNullOfOrNull { name ->
        folder.read(name)?.use { input ->
            runCatching { AppJson.decodeFromString(Index.serializer(), input.readBytes().decodeToString()) }.getOrNull()?.takeIf { it.format == FORMAT }
        }
    }

    private fun name(info: ModInfo) = ModPacks.nameOf(listOf(info), "MOD").take(60).trim() + " [${info.id}].zip"

    suspend fun save(folder: BackupFolder, progress: Progress): BackupResult {
        val context = currentCoroutineContext()
        val mods = library.mods.value
        val there = folder.files()
        val previous = index(folder)
        val before = previous?.mods.orEmpty().associateBy { it.record.id }
        // What is in the backup and was not looked at yet, or never is: the backup may be all that is left of
        // another phone or of a library that was lost. It stays listed for as long as its archive is there.
        val rest = before.filterValues { there[it.file] == it.size }.toMutableMap()
        val presets = book.presets.load().presets.let { mine ->
            PresetList(mine + previous?.presets?.presets.orEmpty().filter { old -> mine.none { it.id == old.id } })
        }
        val rotations = book.rotations.load().pools.let { mine ->
            RotationList(mine + previous?.rotations?.pools.orEmpty().filter { old -> mine.none { it.part == old.part } })
        }
        val chosen = mods.filter { it.inUse }.map { it.id }.ifEmpty { previous?.chosen.orEmpty() }
        val entries = ArrayList<Entry>(mods.size)
        val failed = ArrayList<String>()
        var copied = 0
        var noted = 0
        suspend fun write() {
            val bytes = AppJson.encodeToString(Index.serializer(), Index(time = System.currentTimeMillis(), mods = entries + rest.values,
                presets = presets, rotations = rotations, chosen = chosen)).toByteArray()
            // Such a folder cannot put one file in the place of another. Cut short, one of the two is whole.
            for (name in listOf(INCOMING, INDEX)) folder.write(name) { it.write(bytes) }
            folder.delete(INCOMING)
        }
        for ((i, mod) in mods.withIndex()) {
            context.ensureActive()
            val info = mod.info.copy(archiveKeys = emptyList())
            progress.update(info.name, i, mods.size)
            val old = before[info.id]
            rest -= info.id
            if (old != null && old.record.file.sha1 == info.file.sha1 && old.record.previews == info.previews && there[old.file] == old.size) {
                entries += old.copy(record = info)
                continue
            }
            val file = old?.file ?: name(info)
            try {
                var size = 0L
                folder.write(file) { out ->
                    val counted = object : java.io.FilterOutputStream(out) {
                        override fun write(b: Int) { out.write(b); size++ }
                        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); size += len }
                    }
                    packs.write(counted, listOf(info))
                }
                entries += Entry(file, size, info)
                copied++
            } catch (e: kotlinx.coroutines.CancellationException) {
                // The next backup goes on from here: the index names what is complete, and the half archive goes.
                withContext(NonCancellable) {
                    runCatching { folder.delete(file) }
                    runCatching { write() }
                }
                throw e
            } catch (e: Exception) {
                runCatching { folder.delete(file) }
                failed += "${info.name} · ${reason(e)}"
                // Without space or access every other version would fail the same way.
                if (failed.size >= 5 && copied == 0) break
            }
            // A backup that is cut short is taken up where it stopped.
            if (copied - noted >= 50) {
                noted = copied
                write()
            }
        }
        write()
        return BackupResult(copied, entries.size - copied, failed, entries.sumOf { it.size })
    }

    /** How many versions the backup in [folder] has; null when there is none. */
    fun count(folder: BackupFolder): Int? = index(folder)?.mods?.size

    /**
     * Brings back what the library does not have. The game is not touched: what was in use at the
     * time of the backup becomes a preset called [preset].
     */
    suspend fun restore(folder: BackupFolder, preset: String, progress: Progress): BackupResult {
        val saved = index(folder) ?: throw IOException("No backup")
        val ids = HashMap<String, String>()
        val failed = ArrayList<String>()
        var copied = 0
        for ((i, entry) in saved.mods.withIndex()) {
            currentCoroutineContext().ensureActive()
            val record = entry.record
            progress.update(record.name, i, saved.mods.size)
            val same = library.get(record.id)?.takeIf { it.info.file.sha1 == record.file.sha1 }?.id ?: library.sameVersion(record, except = "")?.id
            if (same != null) {
                ids[record.id] = same
                continue
            }
            try {
                val input = folder.read(entry.file) ?: throw IOException(entry.file)
                val result = input.use { packs.read(it, keep = true, record = { stored -> if (stored.id == record.id) record else stored }) }
                failed += result.failed
                result.idOf(record.id)?.let { ids[record.id] = it }
                copied += result.added.size
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failed += "${record.name} · ${reason(e)}"
            }
        }
        val mine = book.presets.load().presets
        fun PresetItem.here() = if (original) this else copy(version = ids[version] ?: version)
        val missing = saved.presets.presets.filter { old -> mine.none { it.id == old.id } }.map { old -> old.copy(items = old.items.map { it.here() }) }
        val used = saved.chosen.mapNotNull { id -> ids[id]?.let(library::get) }
        val now = System.currentTimeMillis()
        book.addPresets(missing + if (used.isEmpty()) emptyList() else
            listOf(Preset(org.qaqrevival.amr.core.newId(), preset, items = presetItems(used), createdAt = now, updatedAt = now)))
        val pools = book.rotations.load().pools.mapTo(HashSet()) { it.part }
        for (pool in saved.rotations.pools) if (pool.part !in pools) {
            book.setRotation(pool.copy(choices = pool.choices.map { it.copy(pick = ids[it.pick] ?: it.pick) }))
        }
        return BackupResult(copied, saved.mods.size - copied - failed.size, failed)
    }

    companion object {
        const val INDEX = "AMR-library.json"
        private const val INCOMING = "AMR-library.new.json"
        private const val FORMAT = "amr-library"
    }
}
