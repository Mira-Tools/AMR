package org.qaqrevival.amr.library

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import org.qaqrevival.amr.R
import org.qaqrevival.amr.core.OperationLog
import org.qaqrevival.amr.core.reason
import org.qaqrevival.amr.engine.Progress
import org.qaqrevival.amr.privileged.GameFs
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.coroutineContext

/**
 * Brings what was picked to where it can be read: archives stay where they are and are opened by
 * descriptor, everything else is copied next to the library.
 */
internal class ImportStaging(
    private val context: Context, private val importer: ModImporter, private val log: OperationLog,
    private val dir: File, private val batch: String, private val remote: GameFs?, private val progress: Progress,
    private val failures: MutableList<String>,
) {
    /** One picked file, or one of a picked folder. [descriptor] is null where only a stream can be had. */
    private class Input(val name: String, val descriptor: () -> ParcelFileDescriptor?, val read: ((InputStream) -> Unit) -> Unit)
    private class Copy(val target: File, val input: Input)

    private fun t(id: Int, vararg args: Any) = importer.t(id, *args)

    private fun open(input: Input): ArchiveInput? {
        val descriptor = runCatching { input.descriptor() }.getOrNull() ?: return null
        val stream = ParcelFileDescriptor.AutoCloseInputStream(descriptor)
        // A provider can also hand out a pipe, which can only be read once and from the start.
        if (descriptor.statSize < 0) {
            stream.close()
            return null
        }
        return ArchiveInput.of(input.name, stream.channel, descriptor.fd, stream)
    }

    /** The files as an archive to be read in place; null when they are something else or cannot be. */
    private fun archive(inputs: List<Input>): ArchiveSource? {
        val names = inputs.map { it.name }
        val first = inputs.first()
        val extension = first.name.substringAfterLast('.', "").lowercase()
        if (inputs.size == 1 && !ArchiveVolumes.isPiece(first.name)) {
            val found = open(first)?.use { opened ->
                opened.type != null || !LooseFiles.usable(File(first.name)) && extension !in PLAIN &&
                    !importer.isUnity(opened.bytes(0, 8)) && DisguisedArchive.find(opened, thorough = extension !in COVERS) != null
            }
            if (found != true) return null
        } else if (open(first)?.use { true } != true) return null
        return ArchiveSource(ArchiveVolumes.title(names)) {
            val opened = ArrayList<ArchiveInput>()
            try {
                for (input in inputs) opened += open(input) ?: throw IOException(t(R.string.import_cannot_read, input.name))
                ArchiveInput.join(opened)
            } catch (e: Throwable) {
                opened.forEach { it.close() }
                throw e
            }
        }
    }

    private fun document(uri: Uri, name: String) = Input(name, { context.contentResolver.openFileDescriptor(uri, "r") }) { consume ->
        context.contentResolver.openInputStream(uri)?.use(consume) ?: throw IOException(t(R.string.import_cannot_read, name))
    }

    private fun remote(fs: GameFs, path: String) =
        Input(path.substringAfterLast('/'), { fs.descriptor(path) }) { consume -> fs.read(path, consume) }

    private suspend fun tree(tree: Uri, documentId: String, folder: String, depth: Int, found: MutableList<Pair<String, Input>>) {
        coroutineContext.ensureActive()
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)
        val children = context.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId), columns, null, null, null)?.use { cursor ->
            buildList<Triple<String, String?, String?>> {
                while (cursor.moveToNext()) add(Triple(cursor.getString(0), cursor.getString(1), cursor.getString(2)))
            }
        } ?: throw IOException(t(R.string.import_cannot_read, folder))
        for ((id, title, mime) in children) {
            val name = importer.sanitize(title ?: id)
            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                if (depth < 12) tree(tree, id, "$folder$name/", depth + 1, found)
                continue
            }
            if (found.size >= 20000) throw IOException(t(R.string.import_folder_too_many_files))
            found += folder + name to document(DocumentsContract.buildDocumentUriUsingTree(tree, id), name)
        }
    }

    /** The other volumes of a split archive the scan found one of. */
    private fun siblings(fs: GameFs, path: String): List<String> {
        val name = path.substringAfterLast('/')
        val folder = path.substringBeforeLast('/')
        val all = runCatching { fs.find(folder, emptyList(), maxDepth = 1, limit = 2000) }.getOrDefault(emptyList())
            .map { it.path }.filter { it.substringBeforeLast('/') == folder }
        return ArchiveVolumes.group(all) { it.substringAfterLast('/') }.firstOrNull { set -> set.any { it.substringAfterLast('/') == name } } ?: listOf(path)
    }

    /** Count actual documents first. A folder URI is not a unit of progress. */
    suspend fun run(items: List<ImportItem>): List<Staged> {
        val copies = ArrayList<Copy>()
        val units = ArrayList<Staged>()
        val pieces = mutableMapOf<File, String>()
        for ((i, item) in items.withIndex()) {
            coroutineContext.ensureActive()
            val source = item.source
            log.info("${source.name}\n${where(source)}\n${item.title}", "Import")
            progress.update(t(R.string.import_step_scan, source.name), 0, 0)
            val target = File(dir, "in/$i/${importer.sanitize(source.name)}")
            fun title(folder: Boolean) = item.title.trim().ifBlank { ModImporter.defaultTitle(source.name, folder) }
            try {
                val found = ArrayList<Pair<String, Input>>()
                val folder = when (source) {
                    is ImportSource.Document -> false.also { found += "" to document(source.uri, source.name) }
                    is ImportSource.Volumes -> false.also {
                        for (part in source.parts) found += "" to when (part) {
                            is ImportSource.Document -> document(part.uri, part.name)
                            else -> remote(remote ?: throw IOException(t(R.string.import_needs_access, part.name)), (part as ImportSource.Remote).path)
                        }
                    }
                    is ImportSource.Folder -> true.also { tree(source.uri, DocumentsContract.getTreeDocumentId(source.uri), "", 0, found) }
                    is ImportSource.Remote -> {
                        val fs = remote ?: throw IOException(t(R.string.import_needs_access, source.path))
                        val entry = fs.stat(source.path) ?: throw IOException(t(R.string.import_missing_file, source.path))
                        if (entry.isDirectory) for (file in fs.find(source.path, emptyList(), maxDepth = 12, limit = 20000)) {
                            val relative = file.path.removePrefix(source.path).trimStart('/')
                            require(relative.isNotEmpty() && ".." !in relative.split('/'))
                            found += relative to remote(fs, file.path)
                        } else for (path in siblings(fs, source.path)) found += "" to remote(fs, path)
                        entry.isDirectory
                    }
                }
                if (!folder) {
                    val archive = archive(found.map { it.second })
                    if (archive != null) {
                        units += Staged(source.name, title(false), target, batch, archive = archive)
                    } else if (found.size == 1) {
                        copies += Copy(target, found.single().second)
                        units += Staged(source.name, title(false), target, batch)
                        if (LooseFiles.isPiece(target)) pieces[target] = where(source).substringBeforeLast('/', "")
                    } else {
                        // Volumes that can only be streamed have to be there side by side.
                        val names = found.map { File(target, importer.sanitize(it.second.name)) }
                        found.forEachIndexed { n, (_, input) -> copies += Copy(names[n], input) }
                        units += Staged(source.name, title(false), target, batch)
                    }
                    continue
                }
                if (found.isEmpty()) failures += t(R.string.item_detail, source.name, t(R.string.import_no_bundles))
                var kept = 0
                val sets = ArchiveVolumes.group(found) { it.first }
                for (set in sets) {
                    coroutineContext.ensureActive()
                    val path = set.first().first
                    // Asking the provider to open every file of a large folder takes longer than reading a few names.
                    val archive = if (set.size > 1 || ArchiveVolumes.isPiece(path) || path.substringAfterLast('.', "").lowercase() in ARCHIVES)
                        archive(set.map { it.second }) else null
                    if (archive == null) {
                        for ((relative, input) in set) copies += Copy(File(target, relative), input)
                        kept += set.size
                    } else units += Staged("${source.name} / $path", title(true), File(target, path), batch, archive = archive)
                }
                if (kept > 0) units += Staged(source.name, title(true), target, batch, partial = kept < found.size)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log.error(source.name, e, "Import")
                failures += t(R.string.item_detail, source.name, importer.texts.reason(e))
            }
        }
        copy(copies)
        val ready = units.filter { it.archive != null || it.root.exists() }
        // Pictures, masks, models and recordings picked together from one folder belong together, side by side as they were.
        val grouped = ready.filter { it.root in pieces }.groupBy { pieces[it.root] }.values.flatMapIndexed { n, files ->
            val folder = File(dir, "in/together$n").apply { mkdirs() }
            if (files.size == 1 || files.distinctBy { it.root.name.lowercase() }.size != files.size) return@flatMapIndexed files
            val moved = files.map { file -> File(folder, file.root.name).also { if (!file.root.renameTo(it)) file.root.copyTo(it) } }
            val first = moved.indexOfFirst(LoosePng::isColor).coerceAtLeast(0)
            listOf(files[first].copy(root = moved[first], fileCount = files.size, looseFiles = moved))
        }
        return ready.filter { it.root !in pieces } + grouped
    }

    private fun where(source: ImportSource): String = when (source) {
        is ImportSource.Document -> "${source.uri.authority}|${source.uri.path}"
        is ImportSource.Folder -> source.uri.path.orEmpty()
        is ImportSource.Remote -> source.path
        is ImportSource.Volumes -> source.parts.joinToString("\n") { it.name }
    }

    private suspend fun copy(copies: List<Copy>) {
        val buffer = ByteArray(256 * 1024)
        val ctx = coroutineContext
        for ((i, copy) in copies.withIndex()) {
            coroutineContext.ensureActive()
            val step = t(R.string.import_step_copy, copy.target.name)
            progress.update(step, i, copies.size)
            try {
                copy.target.parentFile?.mkdirs()
                copy.input.read { input ->
                    copy.target.outputStream().use { output ->
                        while (true) {
                            ctx.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                }
            } catch (e: Exception) {
                copy.target.delete()
                if (e is CancellationException) throw e
                log.error(copy.target.name, e, "Import")
                failures += t(R.string.item_detail, copy.target.name, importer.texts.reason(e))
            }
            progress.update(step, i + 1, copies.size)
        }
        progress.update(t(R.string.import_step_scan, ""), 0, 0)
    }

    private companion object {
        val ARCHIVES = setOf("zip", "7z", "rar", "tar", "gz", "tgz", "xz", "txz", "bz2", "zst")
        val COVERS = setOf("png", "jpg", "jpeg", "webp")
        /** Never searched for an archive behind them. */
        val PLAIN = setOf("ab", "txt", "md", "json", "skel", "ini")
    }
}
