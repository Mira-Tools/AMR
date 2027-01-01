package org.qaqrevival.amr.library

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.qaqrevival.amr.work.LockedArchive
import java.io.File
import kotlin.coroutines.coroutineContext

/** An archive opened when its turn comes, wherever it is: nothing of it is copied. */
internal class ArchiveSource(val name: String, val open: () -> ArchiveInput) {
    companion object {
        fun of(files: List<File>) = ArchiveSource(ArchiveVolumes.title(files.map { it.name })) { ArchiveInput.of(files) }
    }
}

/**
 * Files from one picker entry. Loose bundles keep their original folders and sidecars.
 *
 * @param archive what [root] would be, when that is an archive read in place. [root] then only names it.
 */
internal data class Staged(
    val sourceName: String, val title: String, val root: File, val batch: String,
    val fileCount: Int = 1, val archiveKeys: List<ArchiveKey> = emptyList(), val looseFiles: List<File> = emptyList(),
    val archive: ArchiveSource? = null,
    /** The archives of the same folder are units of their own, so this one may well hold nothing. */
    val partial: Boolean = false,
    /** Where an archive inside of another one lies in it. Its folders and name may say whom the files are for. */
    val inner: String = "",
)

/** Takes the bundles of an archive one by one while the rest is still being unpacked. */
internal interface Streamed {
    suspend fun take(name: String, file: File)
    /** Everything there was has been handed over. */
    suspend fun finish()
}

/** A password belongs to a specific file, not a display name. A retry only opens pending files. */
internal class ArchiveBatch(
    private val dir: File,
    private val log: org.qaqrevival.amr.core.OperationLog? = null,
    private val isBundle: (File) -> Boolean,
) {
    /** @param hints passwords the archive around this one is known to use inside. */
    private class Job(val unit: Staged, val label: String, val depth: Int, val archive: ArchiveSource?, val hints: List<String> = emptyList())
    private val waiting = linkedMapOf<Int, Job>()
    private var nextId = 0
    val skipped = mutableListOf<String>()

    private fun loose(file: File) = file.extension.equals("ab", true) || LooseFiles.usable(file) || isBundle(file)

    suspend fun run(
        sources: List<Staged>,
        answers: Map<Int, String>?,
        progress: (String, Int, Int, Boolean) -> Unit,
        failed: (String, ExtractResult.Failed) -> Unit,
        /** Null when the files of an archive have to be there together before any can be looked at. */
        stream: (Staged, List<ArchiveEntry>, Int, Int) -> Streamed? = { _, _, _, _ -> null },
        analyze: suspend (Staged, Int, Int) -> Unit,
    ): List<LockedArchive> {
        val queue = ArrayDeque<Pair<Job, String?>>()
        val prompts = mutableListOf<LockedArchive>()
        val notes = mutableMapOf<File, MutableList<File>>()
        val pickedNotes = sources.filter { it.archive == null }.map { it.root }.filter { it.isFile && ArchiveHints.note(it.name) }
        // Split a picked folder or an expanded archive into independent archives
        // and one optional loose group. Keep extraction directories outside the
        // source tree, so a failed or retried extraction cannot leak partial files.
        suspend fun discover(unit: Staged, label: String, depth: Int, hints: List<String>): Int {
            var loose = 0
            var archives = false
            val covers = ArrayList<File>()
            val context = coroutineContext
            val folders = unit.root.walkTopDown().onEach { context.ensureActive() }.filter { it.isFile }.groupBy { it.parentFile!! }
            for ((folder, files) in folders) {
                for (file in files) if (ArchiveHints.note(file.name)) notes.getOrPut(folder) { mutableListOf() }.add(file)
                if (depth >= 2) continue
                for (volumes in ArchiveVolumes.group(files) { it.name }) {
                    coroutineContext.ensureActive()
                    val first = volumes.first()
                    if (volumes.size > 1 || ArchiveVolumes.isPiece(first.name) || ArchiveExtractor.typeOf(first) != null) {
                        val source = ArchiveSource.of(volumes)
                        val path = File(folder, source.name).relativeTo(unit.root).invariantSeparatorsPath
                        queue.add(Job(unit.copy(root = first, inner = "${unit.inner}/$path"), "$label / $path", depth + 1, source, hints) to null)
                        archives = true
                    } else if (loose(first)) loose++
                    else if (first.extension.lowercase() in LooseFiles.disguises) covers += first
                }
            }
            if (depth >= 2) return 1
            // Next to bundles a picture is their cover. Alone it may be carrying an archive.
            if (loose == 0 && !archives) for (file in covers) {
                val carries = runCatching { ArchiveInput.of(file).use { DisguisedArchive.find(it, thorough = false) != null } }.getOrDefault(false)
                if (!carries) continue
                queue.add(Job(unit.copy(root = file), "$label / ${file.name}", depth + 1, ArchiveSource.of(listOf(file)), hints) to null)
                archives = true
            }
            return if (archives || unit.partial) loose else loose.coerceAtLeast(1)
        }

        if (answers == null) {
            for (unit in sources) {
                if (unit.archive != null) {
                    queue.add(Job(unit, unit.sourceName, 0, unit.archive) to null)
                } else if (unit.root in pickedNotes && sources.size > pickedNotes.size) {
                    continue
                } else if (unit.root.isDirectory) {
                    val count = discover(unit, unit.sourceName, 0, emptyList())
                    if (count > 0) queue.add(Job(unit.copy(fileCount = count), unit.sourceName, 0, null) to null)
                } else {
                    val archive = if (ArchiveExtractor.typeOf(unit.root) != null) ArchiveSource.of(listOf(unit.root)) else null
                    queue.add(Job(unit, unit.sourceName, 0, archive) to null)
                }
            }
        } else {
            for ((id, job) in waiting) {
                val password = answers[id]
                if (password.isNullOrEmpty()) {
                    skipped += job.label
                    log?.archive("Skipped", job.label)
                } else queue.add(job to password)
            }
            waiting.clear()
        }
        var total = queue.sumOf { it.first.unit.fileCount }
        var done = 0
        while (queue.isNotEmpty()) {
            coroutineContext.ensureActive()
            val (job, password) = queue.removeFirst()
            progress(job.label, done, total, job.archive != null)
            try {
                if (job.archive == null) {
                    analyze(job.unit, done, total)
                } else {
                    val id = nextId++
                    val out = File(dir, "x/$id")
                    var hints = job.hints
                    val (result, streamed) = job.archive.open().use { opened ->
                        val missing = if (opened.volumes > 1 || ArchiveVolumes.isPiece(opened.name)) ArchiveVolumes.missing(opened.volumeNames) else null
                        if (missing != null) return@use ExtractResult.Failed(ExtractFailure.MISSING_VOLUME, missing) to false
                        val carried = if (opened.type == null) DisguisedArchive.find(opened, thorough = job.depth == 0) else null
                        if (carried != null) hints = hints + DisguisedArchive.PASSWORD
                        val input = carried ?: opened
                        val supplied = if (password != null) sequenceOf(password)
                            else hints.asSequence() + ArchiveHints.supplied(input, notes[job.unit.root.parentFile].orEmpty() + pickedNotes)
                        unpack(input, out, supplied) { files -> stream(job.unit, files, done, total) }
                    }
                    when (result) {
                        is ExtractResult.Ok -> {
                            val keys = if (result.password != null) {
                                log?.archive(if (password == null) "Hint" else "Manual", job.label, result.password)
                                job.unit.archiveKeys + ArchiveKey(job.label, result.password)
                            } else job.unit.archiveKeys
                            val expanded = job.unit.copy(root = out, archiveKeys = keys, archive = null)
                            val previous = queue.size
                            val loose = discover(expanded, job.label, job.depth, hints)
                            val nested = queue.size - previous
                            total += nested
                            if (loose > 0 && !streamed) analyze(expanded, done, total)
                            // What was looked at is in the library by now; only archives inside are still wanted.
                            if (nested == 0) out.deleteRecursively()
                        }
                        is ExtractResult.NeedsPassword -> {
                            waiting[id] = job
                            log?.archive(if (result.wrong) "Wrong" else "Locked", job.label)
                            prompts += LockedArchive(id, job.label, password != null && result.wrong)
                        }
                        is ExtractResult.Failed -> {
                            failed(job.label, result)
                            out.deleteRecursively()
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed(job.label, ExtractResult.Failed(ExtractFailure.DAMAGED, detail = e.toString()))
            }
            done += job.unit.fileCount
            progress(job.label, done, total, job.archive != null)
        }
        return prompts
    }

    /**
     * Unpacks and, where [plan] gives something to take them, hands the files on as they are done.
     * A few wait in between, so neither side stands still and the storage never holds them all.
     */
    private suspend fun unpack(
        input: ArchiveInput, out: File, passwords: Sequence<String>, plan: (List<ArchiveEntry>) -> Streamed?,
    ): Pair<ExtractResult, Boolean> = coroutineScope {
        val context = coroutineContext
        val feed = Channel<Pair<String, File>>(3)
        var current: Streamed? = null
        var taker: Streamed? = null
        val consumer = launch(Dispatchers.IO) {
            for ((name, file) in feed) checkNotNull(taker).take(name, file)
            taker?.finish()
        }
        val result = try {
            ArchiveExtractor.extract(input, out, passwords, listener = object : UnpackListener {
                override fun expect(files: List<ArchiveEntry>) { current = plan(files) }
                override fun take(name: String, file: File) {
                    if (taker == null) taker = current ?: return
                    if (feed.trySendBlocking(name to file).isFailure) {
                        context.ensureActive()
                        throw CancellationException("Import ended")
                    }
                }
            }) { context.ensureActive() }
        } finally {
            feed.close()
        }
        consumer.join()
        result to (taker != null)
    }
}
