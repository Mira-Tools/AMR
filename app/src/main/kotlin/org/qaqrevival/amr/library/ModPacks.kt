package org.qaqrevival.amr.library

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.qaqrevival.amr.core.AppJson
import org.qaqrevival.amr.core.Hashes
import org.qaqrevival.amr.core.newId
import org.qaqrevival.amr.engine.Progress
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.io.UnityFormatException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Writes versions into an archive and takes them back, records and pictures included. The bundles
 * in it are ordinary ones, so any manager that imports bundles can import the archive too.
 */
class ModPacks(
    private val library: ModLibrary, private val app: String,
    private val reason: (Throwable) -> String = { it.message ?: it.javaClass.simpleName },
) {
    private val json = Json(AppJson) { prettyPrint = true }

    private fun now() = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()

    /** @param out is left open. */
    suspend fun write(out: OutputStream, mods: List<ModInfo>, presets: List<Preset> = emptyList(), progress: Progress = Progress { _, _, _ -> }) {
        val context = currentCoroutineContext()
        val width = mods.size.toString().length.coerceAtLeast(2)
        val items = mods.mapIndexed { i, info -> "mods/" + (i + 1).toString().padStart(width, '0') to info }
        val zip = ZipOutputStream(out)
        fun text(name: String, body: String) {
            zip.setLevel(Deflater.DEFAULT_COMPRESSION)
            zip.putNextEntry(ZipEntry(name))
            zip.write(body.toByteArray())
            zip.closeEntry()
        }
        fun file(name: String, source: File) {
            // Bundles and pictures are packed already.
            zip.setLevel(Deflater.NO_COMPRESSION)
            zip.putNextEntry(ZipEntry(name))
            source.inputStream().use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    context.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    zip.write(buffer, 0, n)
                }
            }
            zip.closeEntry()
        }
        fun pictures(info: ModInfo) = info.previews.map { it to library.previewOf(info.id, it) }.filter { picture.matches(it.first) && it.second.isFile }
        text(PackManifest.NAME, json.encodeToString(PackManifest.serializer(), PackManifest(app = app, time = now(), mods = items.map { (folder, info) ->
            PackManifest.Item(folder, info.name, info.author, info.note, info.labels, info.link, info.file.logical.orEmpty(), info.parts,
                info.file.path, info.file.size, info.file.sha1, info.cut, info.from?.sha1.orEmpty(), pictures(info).map { it.first })
        })))
        if (presets.isNotEmpty()) text(PackManifest.PRESETS, PresetExchange.file(presets, app, now()))
        for ((i, item) in items.withIndex()) {
            val (folder, info) = item
            progress.update(info.name, i, items.size)
            // Passwords of the archives it came from stay on this device.
            text("$folder/${Shelf.RECORD}", json.encodeToString(ModInfo.serializer(), info.copy(archiveKeys = emptyList())))
            file("$folder/${info.file.path}", library.fileOf(info))
            for ((name, picture) in pictures(info)) file("$folder/${ModLibrary.PREVIEWS}/$name", picture)
        }
        zip.finish()
        zip.flush()
        progress.update("", items.size, items.size)
    }

    /** An archive's versions on their way in: a folder at a time, put together under an id of its own. */
    private class Staged(val folder: String, val id: String) {
        var record: ModInfo? = null
        var bundle: File? = null
        val previews = ArrayList<String>()
        var failure: String? = null
    }

    /**
     * Takes in what [write] wrote. Nothing in the archive is trusted to name a place: the bundle and
     * the pictures get names made here, and the bundle's checksum is taken again.
     *
     * @param keep restores the versions as they were, for a backup; otherwise they are one new import.
     * @param record replaces the record of a version by a newer one.
     */
    suspend fun read(
        input: InputStream, keep: Boolean = false, progress: Progress = Progress { _, _, _ -> },
        record: (ModInfo) -> ModInfo = { it },
    ): PackResult {
        val context = currentCoroutineContext()
        val zip = ZipInputStream(input)
        var manifest: PackManifest? = null
        var presets = emptyList<Preset>()
        val added = ArrayList<ModInfo>()
        val known = HashMap<String, String>()
        val renamed = HashMap<String, String>()
        val failed = ArrayList<String>()
        val batch = newId()
        val time = System.currentTimeMillis()
        var staged: Staged? = null
        var done = 0

        fun copy(target: File, limit: Long): Long {
            target.parentFile?.mkdirs()
            var size = 0L
            target.outputStream().use { out ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    context.ensureActive()
                    val n = zip.read(buffer)
                    if (n < 0) break
                    size += n
                    if (size > limit) throw UnityFormatException("Too large")
                    out.write(buffer, 0, n)
                }
            }
            return size
        }

        fun text(limit: Int): String {
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val n = zip.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                if (out.size() > limit) throw UnityFormatException("Too large")
            }
            return out.toString("UTF-8")
        }

        suspend fun finish() {
            val folder = staged ?: return
            staged = null
            val saved = folder.record
            val file = folder.bundle
            val label = manifest?.mods?.firstOrNull { it.folder == folder.folder }?.name ?: saved?.name ?: folder.folder
            progress.update(label, done++, manifest?.mods?.size ?: 0)
            try {
                if (saved == null || file == null || folder.failure != null) throw UnityFormatException(folder.failure ?: "Incomplete")
                val info = checked(record(saved), folder, file) { id -> library.get(id) == null && added.none { it.id == id } }.let {
                    if (keep) it else it.copy(batch = batch, importedAt = time)
                }
                val same = library.sameVersion(info, except = "")
                if (same != null) {
                    known[saved.id] = same.id
                    return
                }
                renamed[saved.id] = info.id
                added += library.store(info)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failed += "$label · ${reason(e)}"
            } finally {
                library.incoming(folder.id).deleteRecursively()
            }
        }

        try {
            var entries = 0
            while (true) {
                context.ensureActive()
                val entry = zip.nextEntry ?: break
                if (++entries > MAX_ENTRIES) throw UnityFormatException("Too many files")
                if (entry.isDirectory) continue
                val name = entry.name.replace('\\', '/')
                if (name == PackManifest.NAME) {
                    manifest = AppJson.decodeFromString(PackManifest.serializer(), text(MAX_TEXT))
                    if (manifest.format != PackManifest.FORMAT) throw UnityFormatException("Not a pack")
                    continue
                }
                if (name == PackManifest.PRESETS) {
                    presets = try { PresetExchange.read(text(MAX_TEXT)) } catch (_: PresetFormatException) { emptyList() }
                    continue
                }
                if (manifest == null) throw UnityFormatException("Not a pack")
                val match = place.matchEntire(name) ?: continue
                val (path, rest) = match.destructured
                if (staged?.folder != path) {
                    finish()
                    staged = Staged(path, newId())
                }
                val folder = checkNotNull(staged)
                val dir = library.incoming(folder.id)
                when {
                    rest == Shelf.RECORD -> folder.record = runCatching { AppJson.decodeFromString(ModInfo.serializer(), text(MAX_TEXT)) }.getOrNull()
                    rest.startsWith("${ModLibrary.PREVIEWS}/") -> {
                        val shown = rest.substringAfter('/')
                        // A picture that is too large is no reason to lose the version.
                        if (picture.matches(shown) && folder.previews.size < MAX_PICTURES) {
                            val target = File(dir, "${ModLibrary.PREVIEWS}/$shown")
                            try { copy(target, MAX_PICTURE); folder.previews += shown } catch (_: UnityFormatException) { target.delete() }
                        }
                    }
                    '/' !in rest && folder.bundle == null -> folder.bundle = File(dir, "bundle").also { copy(it, MAX_BUNDLE) }
                }
            }
            finish()
            if (manifest == null) throw UnityFormatException("Not a pack")
        } finally {
            staged?.let { library.incoming(it.id).deleteRecursively() }
            // What was stored is in the library, also when the rest was called off.
            withContext(NonCancellable) { library.adopt(added) }
        }
        return PackResult(added, known, failed, presets, renamed)
    }

    /** [info] with everything that says where or what the file is taken from the file itself. */
    private fun checked(info: ModInfo, folder: Staged, bundle: File, free: (String) -> Boolean): ModInfo {
        val sha1 = Hashes.file("SHA-1", bundle)
        if (info.file.sha1.isNotEmpty() && !info.file.sha1.equals(sha1, true)) throw UnityFormatException("Damaged")
        val head = ByteArray(8)
        val unity = bundle.inputStream().use { it.read(head) } == 8 && BundleFile.isUnityFs(head)
        val logical = info.file.logical?.lowercase()?.takeIf { path.matches(it) }
        val name = (logical ?: info.file.path).substringAfterLast('/').substringAfterLast('\\').replace(unsafe, "_").trimStart('.').take(120)
            .let { if (it.isEmpty() || it == Shelf.RECORD || it == ModLibrary.PREVIEWS) "bundle.ab" else it }
        val target = File(bundle.parentFile, name)
        if (target != bundle && !bundle.renameTo(target)) throw IOException("Cannot move $name")
        return info.copy(
            id = info.id.takeIf { id.matches(it) && free(it) } ?: folder.id,
            name = info.name.trim().take(200).ifEmpty { name.removeSuffix(".ab") },
            file = info.file.copy(
                path = name, logical = logical, size = target.length(), sha1 = sha1, md5 = Hashes.file("MD5", target),
                kind = if (unity) FileKind.BUNDLE else FileKind.RAW,
            ),
            parts = info.parts.filter { it.length < 160 && '|' !in it && '/' !in it },
            previews = info.previews.filter { it in folder.previews }.ifEmpty { folder.previews.toList() },
            labels = info.labels.map { it.trim().take(30) }.filter { it.isNotEmpty() }.distinct().take(30),
            link = pageLink(info.link).orEmpty(), archiveKeys = emptyList(),
        ).also { result ->
            // It was put together under another name; the library looks for it under its own.
            if (result.id != folder.id) {
                val own = library.incoming(result.id)
                own.deleteRecursively()
                own.parentFile?.mkdirs()
                if (!library.incoming(folder.id).renameTo(own)) throw IOException("Cannot move ${result.id}")
            }
        }
    }

    companion object {
        private const val MAX_ENTRIES = 200_000
        private const val MAX_TEXT = 16 * 1024 * 1024
        private const val MAX_BUNDLE = 1L shl 31
        private const val MAX_PICTURE = 32L * 1024 * 1024
        private const val MAX_PICTURES = 40
        private val place = Regex("""(mods/[0-9A-Za-z_-]{1,40})/(.+)""")
        private val picture = Regex("""[\p{L}\p{N}_-][\p{L}\p{N}._-]{0,80}\.(?:webp|jpe?g|png)""", RegexOption.IGNORE_CASE)
        private val id = Regex("[0-9a-f]{12}")
        private val path = Regex("""[^\\:*?"<>|\u0000-\u001F]{1,240}""")
        private val unsafe = Regex("""[^\p{L}\p{N}._+#@\[\]-]""")

        /** Whether [input] starts as an archive [write] wrote: its first entry says what it is. */
        fun isPack(input: InputStream): Boolean = try {
            val zip = ZipInputStream(input.buffered())
            val entry = zip.nextEntry
            entry != null && entry.name == PackManifest.NAME && ByteArray(4096).let { head ->
                val n = zip.readNBytes(head, 0, head.size)
                String(head, 0, n).contains("\"${PackManifest.FORMAT}\"")
            }
        } catch (_: Exception) {
            false
        }

        /** A name for the archive of [mods]: the one they share, else the most used and how many more. */
        fun nameOf(mods: List<ModInfo>, fallback: String): String {
            val names = mods.groupingBy { it.name }.eachCount().entries.sortedByDescending { it.value }.map { it.key }
            val name = names.firstOrNull() ?: fallback
            return name.replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), "_").trim().trim('.').take(80).ifEmpty { fallback } + if (names.size > 1) " +${names.size - 1}" else ""
        }
    }
}
