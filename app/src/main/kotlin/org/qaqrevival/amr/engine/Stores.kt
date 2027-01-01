package org.qaqrevival.amr.engine

import android.content.Context
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import org.qaqrevival.amr.core.AppJson
import org.qaqrevival.amr.core.Hashes
import org.qaqrevival.amr.core.writeAtomically
import org.qaqrevival.amr.core.writeTextAtomically
import org.qaqrevival.amr.game.GameServer
import java.io.File
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/** Record of what this app wrote into the game, per server. */
@OptIn(ExperimentalSerializationApi::class)
class AppliedStore(private val dir: File) {
    constructor(context: Context) : this(File(context.filesDir, "state"))

    private fun file(server: GameServer) = File(dir, "applied-${server.packageName}.json")

    // The controller already holds the latest state. A preview of each part
    // can consult it without decoding every applied bundle again.
    private data class Stamp(val server: GameServer, val fileKey: Any, val size: Long, val modified: FileTime)
    private var cached: Pair<Stamp, WeakReference<AppliedState>>? = null

    private fun stamp(server: GameServer): Stamp? = runCatching {
        val stat = Files.readAttributes(file(server).toPath(), BasicFileAttributes::class.java)
        Stamp(server, stat.fileKey() ?: return null, stat.size(), stat.lastModifiedTime())
    }.getOrNull()

    @Synchronized
    fun load(server: GameServer): AppliedState {
        val current = stamp(server)
        cached?.takeIf { it.first == current }?.second?.get()?.let { return it }
        val state = runCatching {
            file(server).inputStream().use { AppJson.decodeFromStream(AppliedState.serializer(), it) }
        }.getOrElse { return AppliedState(server.packageName) }
        cached = current?.let { it to WeakReference(state) }
        return state
    }

    @Synchronized
    fun save(server: GameServer, state: AppliedState) {
        file(server).writeAtomically { AppJson.encodeToStream(AppliedState.serializer(), state, it) }
        cached = stamp(server)?.let { it to WeakReference(state) }
    }
}

@Serializable
data class BackupEntry(
    val md5: String,
    val logical: String,
    val physical: String,
    val size: Long,
    val versionId: String,
    val savedAt: Long,
    val revision: String? = null,
)

@Serializable
private data class BackupIndex(val entries: List<BackupEntry> = emptyList())

/**
 * Pristine copies of game bundles, stored by md5. What is added goes to the end of a list of its
 * own, one line each, and into the index with the next [prune]; a run over a thousand bundles does
 * not write the whole index a thousand times, and one that is cut short has still noted them all.
 */
class BackupStore(private val root: File) {
    constructor(context: Context) : this(File(context.getExternalFilesDir(null) ?: context.filesDir, "backups"))

    private fun dir(server: GameServer) = File(root, server.packageName)
    private fun indexFile(server: GameServer) = File(dir(server), "index.json")
    private fun addedFile(server: GameServer) = File(dir(server), "index.added")
    fun fileOf(server: GameServer, md5: String) = File(dir(server), "$md5.bin")

    private val known = HashMap<GameServer, LinkedHashMap<String, BackupEntry>>()

    private fun load(server: GameServer): LinkedHashMap<String, BackupEntry> = known.getOrPut(server) {
        val index = indexFile(server)
        val saved = if (!index.isFile) emptyList() else runCatching {
            AppJson.decodeFromString(BackupIndex.serializer(), index.readText()).entries
        }.getOrElse {
            // The copies themselves are still found by their md5 where a record names it.
            index.renameTo(File(dir(server), "index.damaged"))
            emptyList()
        }
        val added = runCatching { addedFile(server).readLines() }.getOrDefault(emptyList())
            .mapNotNull { line -> runCatching { AppJson.decodeFromString(BackupEntry.serializer(), line) }.getOrNull() }
        LinkedHashMap<String, BackupEntry>().apply { for (entry in saved + added) { remove(entry.md5); put(entry.md5, entry) } }
    }

    @Synchronized
    fun entries(server: GameServer): List<BackupEntry> = load(server).values.toList()

    fun has(server: GameServer, md5: String): Boolean = fileOf(server, md5).isFile

    fun read(server: GameServer, md5: String): ByteArray? {
        val file = fileOf(server, md5).takeIf { it.isFile } ?: return null
        val bytes = file.readBytes()
        return if (Hashes.md5(bytes) == md5) bytes else null
    }

    @Synchronized
    fun save(server: GameServer, logical: String, physical: String, versionId: String, bytes: ByteArray, md5: String = Hashes.md5(bytes), revision: String? = null) {
        val file = fileOf(server, md5)
        // A same-size but damaged backup must not outlive the last pristine copy.
        if (!file.isFile || file.length() != bytes.size.toLong() || Hashes.file("MD5", file) != md5) {
            file.writeAtomically(bytes)
        }
        val entry = BackupEntry(md5, logical, physical, bytes.size.toLong(), versionId, System.currentTimeMillis(), revision)
        val entries = load(server)
        entries.remove(md5)
        entries[md5] = entry
        addedFile(server).appendText(AppJson.encodeToString(BackupEntry.serializer(), entry) + "\n")
    }

    /** Keeps [referenced] and the newest [keep] copies of every bundle; deletes the rest and what no list names. */
    @Synchronized
    fun prune(server: GameServer, referenced: Set<String>, keep: Int): Long {
        val entries = load(server)
        val survivors = entries.values.groupBy { it.logical.lowercase() }.flatMap { (_, list) ->
            list.sortedByDescending { it.savedAt }.filterIndexed { index, entry -> index < keep || entry.md5 in referenced }
        }
        val wanted = survivors.mapTo(HashSet(referenced)) { it.md5 }
        var freed = 0L
        for (file in dir(server).listFiles().orEmpty()) {
            val unfinished = file.name.endsWith(".bin.tmp")
            if (!unfinished && (!file.name.endsWith(".bin") || file.name.removeSuffix(".bin") in wanted)) continue
            val size = file.length()
            if (file.delete()) freed += size
        }
        if (entries.size == survivors.size && !addedFile(server).isFile) return freed
        indexFile(server).writeTextAtomically(AppJson.encodeToString(BackupIndex.serializer(), BackupIndex(survivors)))
        addedFile(server).delete()
        known[server] = survivors.associateByTo(LinkedHashMap()) { it.md5 }
        return freed
    }

    fun totalSize(server: GameServer): Long = dir(server).listFiles()?.filter { it.name.endsWith(".bin") }?.sumOf { it.length() } ?: 0L
}
