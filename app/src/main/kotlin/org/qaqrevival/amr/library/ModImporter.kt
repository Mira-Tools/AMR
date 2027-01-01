package org.qaqrevival.amr.library

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import org.qaqrevival.amr.work.LockedArchive
import org.qaqrevival.amr.work.HeldImport
import org.qaqrevival.amr.work.SimilarImport
import org.qaqrevival.amr.work.ImportDecision
import org.qaqrevival.amr.work.Stopper
import org.qaqrevival.amr.work.TargetQuestion
import org.qaqrevival.amr.unity.assets.BundleContents
import org.qaqrevival.amr.unity.merge.ImportMatch
import org.qaqrevival.amr.unity.merge.TextureReview
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.qaqrevival.amr.R
import org.qaqrevival.amr.catalog.CharacterCatalog
import org.qaqrevival.amr.core.AppJson
import org.qaqrevival.amr.core.ContextTexts
import org.qaqrevival.amr.core.Hashes
import org.qaqrevival.amr.core.OperationLog
import org.qaqrevival.amr.core.Texts
import org.qaqrevival.amr.core.bundleWorkLock
import org.qaqrevival.amr.core.formatBytes
import org.qaqrevival.amr.core.newId
import org.qaqrevival.amr.core.reason
import org.qaqrevival.amr.core.writeAtomically
import org.qaqrevival.amr.engine.GameSession
import org.qaqrevival.amr.engine.Progress
import org.qaqrevival.amr.privileged.GameFs
import org.qaqrevival.amr.unity.ark.LogicalPath
import org.qaqrevival.amr.unity.assets.BundleSummary
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.bundle.BundleOutput
import org.qaqrevival.amr.unity.merge.BundleMerger
import org.qaqrevival.amr.unity.merge.ImportBundle
import org.qaqrevival.amr.unity.merge.LooseArtwork
import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

sealed interface ImportSource {
    val name: String

    data class Document(val uri: Uri, override val name: String) : ImportSource
    /** A folder picked with the system's folder picker (a document tree), imported with all it holds. */
    data class Folder(val uri: Uri, override val name: String) : ImportSource
    data class Remote(val path: String) : ImportSource {
        override val name: String get() = path.substringAfterLast('/')
    }
    /** The volumes of one archive in their order, all picked by the user. */
    data class Volumes(val parts: List<ImportSource>, override val name: String) : ImportSource
}

/** A source and the name its mods get; a blank [title] keeps the source's own name. */
data class ImportItem(val source: ImportSource, val title: String = "")

data class ImportOutcome(
    val imported: List<ModInfo> = emptyList(),
    val duplicates: List<String> = emptyList(),
    val failures: List<String> = emptyList(),
    val locked: List<LockedArchive> = emptyList(),
    val skipped: List<String> = emptyList(),
    val sessionId: String? = null,
    /** Exact originals, skipped without asking. */
    val identical: List<String> = emptyList(),
    /** Only newly accepted versions are offered for activation. */
    val usable: List<String> = emptyList(),
    val reapply: Set<String> = emptySet(),
    val absent: List<String> = emptyList(),
    /** Ended by the user; what is listed here was done before. */
    val stopped: Boolean = false,
)

/**
 * Turns archives, folders and loose bundles into versions of parts: unpacks, finds the game file
 * each bundle replaces, cuts the bundle into the parts it changes and saves each as a version of
 * its own, named after what was imported. A pack of two hundred bundles becomes hundreds of
 * versions with one name; what tells them apart is the part they are for.
 */
class ModImporter(
    private val context: Context,
    private val library: ModLibrary,
    private val catalog: CharacterCatalog,
    private val engine: org.qaqrevival.amr.engine.ApplyEngine,
    private val log: OperationLog,
    private val media: org.qaqrevival.amr.viewer.ViewerMedia,
    internal val texts: Texts = ContextTexts(context),
    /** Where files wait until they are in the library: on the same storage, so that moving them there copies nothing. */
    private val staging: () -> File = { File(context.externalCacheDir ?: context.cacheDir, "import") },
    internal val pixels: (File) -> LooseArtwork.Pixels = LoosePng::decode,
) {
    internal fun t(id: Int, vararg args: Any): String = texts.get(id, *args)

    private fun describe(result: ExtractResult.Failed): String = when (result.reason) {
        ExtractFailure.NOT_ARCHIVE -> t(R.string.extract_not_archive)
        ExtractFailure.TOO_MANY_FILES -> t(R.string.extract_too_many_files)
        ExtractFailure.TOO_LARGE -> t(R.string.extract_too_large)
        ExtractFailure.MEMORY -> t(R.string.extract_memory)
        ExtractFailure.SPACE -> result.value.toLongOrNull()?.let { t(R.string.extract_space, formatBytes(it)) } ?: t(R.string.cause_space)
        ExtractFailure.MISSING_VOLUME -> t(R.string.extract_missing_volume, result.value)
        ExtractFailure.UNSUPPORTED -> t(R.string.extract_unsupported)
        ExtractFailure.DAMAGED -> t(R.string.extract_damaged)
    }

    internal class Pending(val info: ModInfo, val comparison: SimilarImport)

    /** Unambiguous imports are committed immediately. Similar versions stay in
     * .incoming across archive password retries until the whole batch is known. */
    internal class Session(val dir: File, internal val archives: ArchiveBatch) {
        val pending = linkedMapOf<String, Pending>()
        val pendingByPart = hashMapOf<PartRef, MutableList<Pending>>()
        val reapply = linkedSetOf<String>()
        val imported = ArrayList<ModInfo>()
        val duplicates = ArrayList<String>()
        val failures = ArrayList<String>()
        val identical = ArrayList<String>()
        val present = LinkedHashSet<String>()
        /** Asks which of several places in the game a file is for. */
        var choose: suspend (TargetQuestion) -> Set<Int> = { emptySet() }
        val names = GameNames()
        val count get() = imported.size + duplicates.size + failures.size + identical.size + pending.size
    }

    /** Who owns each game folder looked at, so that a file the game did not write is not taken for its own. */
    private val folderOwners = HashMap<String, Int>()

    private val sessions = java.util.concurrent.ConcurrentHashMap<String, Session>()
    private val knownRoots = listOf(
        "chararts", "skinpack", "charpack", "arts", "avg", "audio", "battle", "spritepack", "refs", "ui",
        "activity", "building", "scenes", "retro", "graphics", "pkgrps", "raw", "crisisv2longterm", "crisisv2seasons",
    )

    fun cleanupStale() {
        // Earlier versions unpacked on internal storage.
        for (dir in setOf(staging(), File(context.cacheDir, "import"))) dir.listFiles()?.forEach { if (it.name !in sessions.keys) it.deleteRecursively() }
    }

    fun discard(sessionId: String) {
        val session = sessions.remove(sessionId) ?: return
        session.pending.keys.forEach { library.incoming(it).deleteRecursively() }
        session.dir.deleteRecursively()
    }

    /** [source] under the name its provider shows for it, which a content URI does not carry. */
    fun named(source: ImportSource): ImportSource = when (source) {
        is ImportSource.Document -> displayName(source.uri)?.let { source.copy(name = it) } ?: source
        is ImportSource.Folder -> runCatching {
            displayName(DocumentsContract.buildDocumentUriUsingTree(source.uri, DocumentsContract.getTreeDocumentId(source.uri)))
        }.getOrNull()?.let { source.copy(name = it) } ?: source
        is ImportSource.Remote, is ImportSource.Volumes -> source
    }

    /** The volumes of a split archive as one source; everything else as it is. */
    fun joined(sources: List<ImportSource>): List<ImportSource> {
        val (folders, files) = sources.partition { it is ImportSource.Folder }
        return folders + ArchiveVolumes.group(files) { it.name }.map { parts ->
            parts.singleOrNull() ?: ImportSource.Volumes(parts, ArchiveVolumes.title(parts.map { it.name }))
        }
    }

    suspend fun import(
        items: List<ImportItem>,
        remote: GameFs?,
        game: GameSession?,
        answers: Map<Int, String>?,
        resumeSession: String?,
        progress: Progress,
        stopper: Stopper = Stopper(),
        choose: suspend (TargetQuestion) -> Set<Int> = { emptySet() },
        ask: suspend (HeldImport) -> Map<String, ImportDecision>,
    ): ImportOutcome = withContext(Dispatchers.IO) {
        val id = resumeSession ?: newId()
        val session = if (resumeSession == null) {
            val dir = File(staging(), id)
            Session(dir, ArchiveBatch(dir, log, ::isUnityFs)).also { sessions[id] = it }
        } else sessions.getValue(id)
        session.choose = choose
        try {
            var locked = emptyList<LockedArchive>()
            // Stopping ends this part only. What it has finished is reported and stays.
            val finished = stopper.run {
                locked = work(items, session, id, remote, game, answers, progress)
            }
            val keep = finished && locked.isNotEmpty()
            if (!keep) {
                // What still needed a look at an earlier version is not brought in unseen.
                if (!finished) for (left in session.pending.values) session.failures += t(R.string.item_detail, left.info.name, t(R.string.import_left_out))
                if (finished && session.pending.isNotEmpty()) {
                    val pages = session.pending.values.map { it.comparison }
                    progress.update(t(R.string.import_review_waiting), 0, 0)
                    val accepted = ask(HeldImport(id, pages.map { it.incoming }, pages))
                    finishReview(session, accepted, progress)
                }
                discard(id)
            }
            val imported = session.imported.mapTo(hashSetOf()) { it.id }
            // The catalog observer can still be starting up. Prefer this import's own list.
            val absent = mutableListOf<String>()
            val usable = hashSetOf<String>()
            if (imported.isNotEmpty()) for (mod in library.mods.value) {
                if (mod.id !in imported) continue
                val info = mod.info
                if (game?.index?.excludes(info.file.logical) ?: mod.absent) {
                    absent += t(R.string.sync_missing_in_game, info.file.logical.orEmpty())
                } else if (!info.changesNothing && !info.awaitingSplit && !info.unresolved) usable += mod.id
            }
            ImportOutcome(
                session.imported, session.duplicates, session.failures, locked, session.archives.skipped,
                sessionId = id.takeIf { keep }, identical = session.identical, reapply = session.reapply,
                usable = session.imported.mapNotNull { it.id.takeIf(usable::contains) },
                absent = absent, stopped = !finished,
            )
        } catch (e: Throwable) {
            discard(id)
            throw e
        }
    }

    private suspend fun work(
        items: List<ImportItem>, session: Session, id: String, remote: GameFs?, game: GameSession?, answers: Map<Int, String>?, progress: Progress,
    ): List<LockedArchive> {
        val sources = if (answers == null) ImportStaging(context, this, log, session.dir, id, remote, progress, session.failures).run(items) else emptyList()
        fun nested(unit: Staged, done: Int, total: Int) = if (total == 1) progress else Progress { step, index, count ->
            // A loose file counts individually. Multiple bundles inside one
            // archive share its position in the outer queue.
            val completed = done + index.coerceAtMost(unit.fileCount - 1)
            val detail = if (unit.fileCount == 1 && count > 1) "$step (${index + 1}/$count)" else step
            progress.update(detail, completed, total)
        }
        return session.archives.run(sources, answers,
            progress = { name, done, total, archive ->
                val step = if (archive) R.string.import_step_extract else R.string.import_step_analyze
                progress.update(t(step, name), done, total)
            },
            failed = { name, error ->
                log.warn(t(R.string.item_detail, name, describe(error)) + "\n" + error.detail, "Import")
                session.failures += t(R.string.item_detail, name, describe(error))
            },
            stream = { unit, files, done, total -> streamed(unit, files, game, nested(unit, done, total), session) },
        ) { unit, done, total ->
            val before = session.count
            analyze(unit, game, nested(unit, done, total), session)
            if (session.count == before) {
                session.failures += t(R.string.item_detail, unit.sourceName, t(R.string.import_no_bundles))
            }
        }
    }

    private fun displayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    internal fun sanitize(name: String): String = name.replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), "_").takeUnless { it.isBlank() || it == "." || it == ".." } ?: "mod"

    /** A bundle found in a source. [unity] is false for a file that is only named like one. */
    internal class Found(val relative: String, val file: File, val unity: Boolean)

    private val images = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")
    private fun isPicture(name: String) = name.substringAfterLast('.', "").lowercase() in images
    private fun isNote(name: String): Boolean {
        val file = name.substringAfterLast('/').lowercase()
        return file.substringAfterLast('.', "") in setOf("txt", "md") || file.startsWith("readme") || file.startsWith("说明")
    }

    /** Saves every bundle of [unit] as versions of the parts it changes, and notes in [session] what became of each. */
    private suspend fun analyze(unit: Staged, game: GameSession?, progress: Progress, session: Session) {
        val root = unit.root
        val base = if (root.isFile) root.parentFile!! else root
        val files = if (root.isFile) listOf(root) else root.walkTopDown().filter { it.isFile }.toList()
        val bundles = ArrayList<Found>()
        val sidecars = HashMap<String, File>()
        for (file in files) {
            val relative = file.relativeTo(base).invariantSeparatorsPath
            when {
                isUnityFs(file) -> bundles += Found(relative, file, unity = true)
                isPicture(relative) || isNote(relative) -> sidecars[relative] = file
                // Not UnityFS but named like a bundle: replace the whole file if the game has it.
                file.extension.equals("ab", true) && game?.index?.match(relative) != null -> bundles += Found(relative, file, unity = false)
            }
        }
        if (bundles.isEmpty()) {
            // Existing AB imports keep their own cover images. A source without any
            // instead lays its files over the game's own bundles, by their names.
            LooseImport(this, unit, base, game, progress, session).run(unit.looseFiles.ifEmpty { files })
            return
        }
        val run = BundleRun(unit, bundles.map { it.relative }, sidecars.keys, game, progress, session)
        for (found in bundles) {
            coroutineContext.ensureActive()
            run.save(found, sidecars::get)
        }
        run.finish()
    }

    /** The bundles of one source, saved one after another with the pictures and notes that describe them. */
    private inner class BundleRun(
        private val unit: Staged, bundles: List<String>, sidecars: Collection<String>, private val game: GameSession?,
        private val progress: Progress, private val session: Session,
    ) {
        private val total = bundles.size
        private val renders = if (bundles.size > SHARED_LIMIT) 1 else 2
        private val picturesOf: Map<String, List<String>>
        private val notesOf: Map<String, List<String>>
        private var done = 0
        private var saved = 0

        init {
            val owners = if (sidecars.isEmpty()) emptyMap() else ownersByFolder(bundles)
            picturesOf = shared(sidecars.filter(::isPicture), owners)
            notesOf = shared(sidecars.filter { !isPicture(it) }, owners)
        }

        /** What has to be there before [bundle] can be saved. */
        fun wants(bundle: String): List<String> = picturesOf[bundle].orEmpty() + notesOf[bundle].orEmpty()

        suspend fun save(found: Found, sidecar: (String) -> File?) {
            progress.update(t(R.string.import_step_analyze, found.file.name), done++, total)
            try {
                val digest = identify(found.file)
                // Recordings for a language that is not on this phone can be used for one that is.
                val other = saveNow(found, digest, sidecar, foreign = true) ?: return
                if (!LooseImport(this@ModImporter, unit, found.file.parentFile!!, game, progress, session).forAnotherLanguage(found, other))
                    saveNow(found, digest, sidecar, foreign = false)
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                log.error(t(R.string.import_failed_log, found.relative), e)
                session.failures += t(R.string.item_detail, found.file.name, texts.reason(e))
            } finally {
                originals.clear()
                // Its copy for this import has been read; the archive or document it came from is untouched.
                if (found.file.path.startsWith(session.dir.path + File.separator)) found.file.delete()
            }
        }

        /** With [foreign] a voice bundle whose language is not installed is only named, by its path in the game. */
        private suspend fun saveNow(found: Found, digest: ImportedFile, sidecar: (String) -> File?, foreign: Boolean): String? = bundleWorkLock.withLock {
            val bundle = if (found.unity) ImportBundle.open(found.file) else null
            val summary = bundle?.let { runCatching { it.summary() }.getOrNull() }
            val logical = if (found.unity) resolveLogical(found.relative, summary, game) else game?.index?.match(found.relative)?.logical
            val existing = library.imported(logical, found.relative, digest.sha1)
            if (existing.isNotEmpty()) {
                val known = existing.first()
                log.warn(t(R.string.import_duplicate, found.relative, known.info.name) + "\n${unit.sourceName}\n${library.dir(known.id)}", "Import")
                session.duplicates += t(R.string.import_duplicate, found.file.name, known.info.name)
                session.present += existing.map { it.id }
            } else if (game != null && logical != null && isGamesOwn(game, logical, digest)) {
                log.info("Identical to game · ${unit.sourceName}\n$logical\n${found.relative}", "Import")
                session.identical += found.file.name
            } else if (foreign && game != null && bundle != null && logical != null && LooseImport.languages(game, logical).isNotEmpty()) {
                return logical
            } else {
                val note = notesOf[found.relative].orEmpty().minByOrNull { it.length }?.let(sidecar)
                saved += save(unit, found, digest, bundle, summary, logical,
                    picturesOf[found.relative].orEmpty().mapNotNull { name -> sidecar(name)?.let { name to it } }, note, renders, game, session).size
            }
            null
        }

        fun finish() {
            if (saved > 0) log.info(t(R.string.import_done_log, unit.title, saved))
        }
    }

    /**
     * Takes an archive whose list tells what every file is: bundles are saved as soon as they and
     * what describes them are unpacked, and deleted at once. Null where the files have to be seen first.
     */
    private fun streamed(unit: Staged, files: List<ArchiveEntry>, game: GameSession?, progress: Progress, session: Session): Streamed? {
        val names = files.map { it.name.replace('\\', '/').trimStart('/') }
        val bundles = names.filter { it.endsWith(".ab", true) }
        if (bundles.size < 2) return null
        val sidecars = names.filter { isPicture(it) || isNote(it) }.toSet()
        // Anything else could be a bundle under another name, which would share the pictures.
        if (names.any { !it.endsWith(".ab", true) && it !in sidecars && it.substringAfterLast('.', "").lowercase() !in KNOWN_COMPANIONS }) return null
        val run = BundleRun(unit, bundles, sidecars, game, progress, session)
        return object : Streamed {
            private val here = HashMap<String, File>()
            private val waiting = LinkedHashMap<String, File>()
            private val before = session.count

            override suspend fun take(name: String, file: File) {
                if (name in sidecars) here[name] = file else if (name.endsWith(".ab", true)) waiting[name] = file
                for ((bundle, content) in waiting.toList()) if (run.wants(bundle).all(here::containsKey)) {
                    waiting -= bundle
                    save(bundle, content)
                }
            }

            private suspend fun save(name: String, file: File) {
                val unity = isUnityFs(file)
                if (unity || game?.index?.match(name) != null) run.save(Found(name, file, unity), here::get) else file.delete()
            }

            override suspend fun finish() {
                for ((name, file) in waiting) save(name, file)
                run.finish()
                if (session.count == before) session.failures += t(R.string.item_detail, unit.sourceName, t(R.string.import_no_bundles))
            }
        }
    }

    /** Saves a bundle made here from the game's own and what was imported. */
    internal suspend fun store(
        unit: Staged, label: String, file: File, logical: String, bytes: ByteArray, game: GameSession, session: Session,
        textures: Set<Long>? = null, description: String = "",
    ) {
        val sha1 = Hashes.sha1(bytes)
        val existing = library.imported(logical, label, sha1)
        if (existing.isNotEmpty()) {
            session.duplicates += t(R.string.import_duplicate, label, existing.first().info.name)
            session.present += existing.map { it.id }
            return
        }
        val bundle = ImportBundle(BundleFile.read(bytes))
        save(unit, Found(label, file, true), ImportedFile(sha1, Hashes.md5(bytes), bytes.size.toLong()),
            bundle, bundle.summary(), logical, emptyList(), null, 1, game, session, textures = textures, generated = bytes, about = description)
    }

    /** The game's own copy of [logical]; fails with a sentence for the user when there is none to trust. */
    internal fun original(game: GameSession, logical: String): ByteArray {
        val info = game.index.resolve(logical) ?: throw java.io.IOException(t(R.string.png_target, logical))
        return engine.pristineOriginal(game, info) ?: throw java.io.IOException(t(R.string.import_original_missing, logical))
    }

    internal fun warn(label: String, error: Throwable) = log.warn("$label\n${error.stackTraceToString().take(4096)}", "Import")
    internal val codec get() = engine.codec
    internal val operators get() = catalog.operators.value

    /** One bounded pass supplies both the import identity and the game checksum. */
    private suspend fun identify(file: File): ImportedFile {
        val sha1 = MessageDigest.getInstance("SHA-1")
        val md5 = MessageDigest.getInstance("MD5")
        val buffer = ByteArray(128 * 1024)
        var size = 0L
        file.inputStream().use { input ->
            while (true) {
                coroutineContext.ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                sha1.update(buffer, 0, n)
                md5.update(buffer, 0, n)
                size += n
            }
        }
        return ImportedFile(Hashes.hex(sha1.digest()), Hashes.hex(md5.digest()), size)
    }

    /**
     * Whether [digest] identifies the game's own file for [logical] as it stands on disk:
     * the checksum is one the game has on record, the file there is the game's and not one this
     * app or another tool wrote, and it holds the same bytes.
     */
    private fun isGamesOwn(game: GameSession, logical: String, digest: ImportedFile): Boolean = runCatching {
        val info = game.index.resolve(logical) ?: return false
        val md5 = digest.md5
        if (!info.lists(md5)) return false
        val path = game.paths.bundle(info.stored)
        val stat = game.fs.stat(path) ?: return false
        if (stat.size != digest.size) return false
        val owner = folderOwners.getOrPut(game.paths.bundles) { game.fs.stat(game.paths.bundles)?.owner ?: -1 }
        if (owner >= 0 && stat.owner >= 0 && stat.owner != owner) return false
        game.fs.md5(path) == md5
    }.getOrDefault(false)

    /** Stop retaining descendants once a folder is known to describe the pack as a whole. */
    private fun ownersByFolder(bundles: List<String>): Map<String, List<String>> {
        val byFolder = hashMapOf<String, MutableList<String>>()
        for (bundle in bundles) {
            var dir = bundle.substringBeforeLast('/', "")
            while (true) {
                val owners = byFolder.getOrPut(dir) { ArrayList() }
                if (owners.size > SHARED_LIMIT) break
                owners += bundle
                if (dir.isEmpty()) break
                dir = dir.substringBeforeLast('/', "")
            }
        }
        return byFolder
    }

    /**
     * Pictures and notes by the bundle they describe. One belongs to the bundles under its folder
     * (or under the nearest folder above that holds any); when those are many it describes the
     * pack rather than a mod, and goes to none.
     */
    private fun shared(entries: List<String>, byFolder: Map<String, List<String>>): Map<String, List<String>> {
        val out = HashMap<String, MutableList<String>>()
        for (entry in entries) {
            var dir = entry.substringBeforeLast('/', "")
            while (dir.isNotEmpty() && dir !in byFolder) dir = dir.substringBeforeLast('/', "")
            val owners = byFolder[dir].orEmpty()
            if (owners.size <= SHARED_LIMIT) owners.forEach { out.getOrPut(it) { ArrayList() } += entry }
        }
        return out
    }

    internal fun isUnity(head: ByteArray) = head.size >= 8 && BundleFile.isUnityFs(head)

    private fun isUnityFs(file: File): Boolean = runCatching {
        val head = ByteArray(8)
        file.inputStream().use { it.read(head) } == 8 && BundleFile.isUnityFs(head)
    }.getOrDefault(false)

    private fun resolveLogical(relative: String, summary: BundleSummary?, game: GameSession?): String? {
        val index = game?.index
        summary?.logicalName?.let { named ->
            if (index == null) return named
            index.resolve(named)?.let { return it.logical }
        }
        if (index != null) index.match(relative, summary?.logicalName)?.let { return it.logical }
        // Keep the bundle's own path when the installed game no longer lists it.
        summary?.logicalName?.let { return it }
        val segments = LogicalPath.of(relative).split('/')
        val start = segments.indexOfFirst { it.lowercase() in knownRoots }
        return if (start >= 0 && relative.endsWith(".ab", true)) segments.drop(start).joinToString("/").lowercase() else null
    }

    /** Inspect a newly imported or refreshed file without applying it to the game. */
    private suspend fun inspectFile(
        path: String, name: String, origin: String, logical: String?, digest: ImportedFile,
        bundle: ImportBundle?, summary: BundleSummary?, game: GameSession?, warnings: MutableCollection<ModWarning>,
        previous: ModFile? = null,
    ): ModFile {
        val (sha1, md5, size) = digest
        if (summary != null && summary.targetPlatform != 0 && summary.targetPlatform != BundleSummary.PLATFORM_ANDROID) {
            val pc = summary.targetPlatform in setOf(BundleSummary.PLATFORM_WINDOWS, BundleSummary.PLATFORM_WINDOWS64)
            warnings += ModWarning(if (pc) ModWarning.PC_TEXTURES else ModWarning.PLATFORM, name, BundleSummary.platformName(summary.targetPlatform))
        }
        if (logical == null) warnings += ModWarning(ModWarning.UNRESOLVED, name)
        var delta: List<Long>? = null
        var deltaVersion: String? = null
        var replaced = 0
        var added = 0
        var identical = 0
        var comparisonVersion = COMPARISON_VERSION
        if (previous != null && previous.delta != null && previous.sha1 == sha1 && previous.logical == logical &&
            (previous.textureOnly || previous.comparisonVersion >= COMPARISON_VERSION || game == null ||
                (previous.platform == 13 && previous.deltaVersion != game.index.versionId))) {
            comparisonVersion = previous.comparisonVersion
            // A delta is based on the original at import. Keep it across game upgrades.
            delta = previous.delta
            deltaVersion = previous.deltaVersion
            replaced = previous.replaced
            added = previous.added
            identical = previous.identical
            if (delta.isEmpty()) warnings += ModWarning(ModWarning.NO_CHANGE, name)
        } else if (game != null && logical != null && bundle != null) {
            runCatching {
                val info = game.index.resolve(logical) ?: return@runCatching
                val stored = game.paths.bundle(info.stored)
                // Only a file of the same length can be the same.
                if (game.fs.stat(stored)?.size == size && game.fs.md5(stored) == md5) {
                    warnings += ModWarning(ModWarning.SAME_AS_GAME, name)
                }
                // Measure against the unmodified original; skip when none can be trusted.
                val original = originals.bundle(game, info) ?: return@runCatching
                val result = bundle.delta(original, engine.codec)
                if (result.matchedFile) {
                    delta = result.delta.sorted()
                    deltaVersion = game.index.versionId
                    replaced = result.replaced
                    added = result.added
                    identical = result.identical
                    if (result.delta.isEmpty()) warnings += ModWarning(ModWarning.NO_CHANGE, name)
                } else {
                    warnings += ModWarning(ModWarning.FILE_MISMATCH, name)
                }
            }.onFailure { if (it is CancellationException) throw it else log.warn(t(R.string.import_compare_failed, name, it.message ?: "")) }
        }
        val type = ContentTypes.classify(logical)
        return ModFile(
            path = path,
            logical = logical,
            kind = if (bundle == null) FileKind.RAW else FileKind.BUNDLE,
            size = size,
            sha1 = sha1,
            md5 = md5,
            assetBundleName = summary?.assetBundleName,
            platform = summary?.targetPlatform ?: 0,
            unityVersion = summary?.unityVersion.orEmpty(),
            delta = delta,
            deltaVersion = deltaVersion,
            replaced = replaced,
            added = added,
            identical = identical,
            contents = listOf(type),
            origin = origin,
            comparisonVersion = comparisonVersion,
        )
    }

    // Drop the packed game file before comparing its decoded objects and pixels.
    private fun pristineBundle(game: GameSession, info: org.qaqrevival.amr.game.AbInfo): BundleFile? =
        engine.pristineOriginal(game, info)?.let { BundleFile.read(it) }

    /**
     * The game's own file while the parts of one bundle are measured and compared: read and
     * unpacked once instead of once for every part. A large one is let go of when memory is short.
     */
    private inner class Originals {
        private var key: String? = null
        private var bundle: BundleFile? = null
        private var contents: BundleContents? = null

        fun bundle(game: GameSession, info: org.qaqrevival.amr.game.AbInfo): BundleFile? {
            val wanted = "${game.server}|${game.index.versionId}|${info.logical}"
            if (key == wanted) return bundle
            clear()
            val read = pristineBundle(game, info)
            if (read != null && read.nodes.sumOf { it.data.size.toLong() } > Runtime.getRuntime().maxMemory() / 6) return read
            key = wanted
            bundle = read
            return read
        }

        fun contents(game: GameSession, info: org.qaqrevival.amr.game.AbInfo): BundleContents? {
            val source = bundle(game, info) ?: return null
            if (source !== bundle) return BundleContents.read(source, consume = true)
            return contents ?: BundleContents.read(source).also { contents = it }
        }

        fun clear() {
            key = null
            bundle = null
            contents = null
        }
    }

    private val originals = Originals()

    private suspend fun finishReview(session: Session, accepted: Map<String, ImportDecision>, progress: Progress) {
        val kept = arrayListOf<ModInfo>()
        val total = session.pending.size
        for ((index, candidate) in session.pending.values.withIndex()) {
            coroutineContext.ensureActive()
            val info = candidate.info
            progress.update(t(R.string.import_review_apply, info.name), index, total)
            if (accepted.getValue(info.id) == ImportDecision.EXISTING) {
                session.duplicates += t(R.string.import_declined, info.name, candidate.comparison.part)
                library.incoming(info.id).deleteRecursively()
                continue
            }
            try {
                val existing = library.sameVersion(info)
                if (existing != null) {
                    session.duplicates += t(R.string.import_duplicate, info.name, existing.info.name)
                    continue
                }
                kept += library.store(info)
                log.info("${t(R.string.op_import)} · ${info.name}\n${info.source}\n${library.fileOf(info)}\n${info.file.logical} · ${info.parts.joinToString()}\nID ${info.id}", "Import")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error(t(R.string.import_failed_log, info.name), e)
                session.failures += t(R.string.item_detail, info.name, texts.reason(e))
            }
        }
        library.adopt(kept)
        session.imported += kept
        val saved = kept.mapTo(hashSetOf()) { it.id }
        // If several pages use the same reference, preserve it whenever a
        // decision requires it. Never remove a linked part or a game original.
        val byReference = session.pending.values.groupBy { it.comparison.existingLayer }
        for ((layer, candidates) in byReference) {
            if (layer == null || candidates.any { accepted[it.info.id] != ImportDecision.NEW || it.info.id !in saved }) continue
            val incoming = candidates.last().info
            try {
                if (library.archiveReplaced(layer, incoming.id)) session.reapply += checkNotNull(incoming.file.logical).lowercase()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error(t(R.string.import_failed_log, incoming.name), e)
                session.failures += t(R.string.item_detail, incoming.name, texts.reason(e))
            }
        }
        progress.update(t(R.string.import_review_done), total, total)
    }

    private fun reviewPair(info: ModInfo, other: BundleContents, incoming: BundleContents) =
        TextureReview(other, incoming, info.parts.single(), info.file.delta.orEmpty().toSet(), previewPage = { texture, limit ->
            media.decode(texture, limit)?.let { org.qaqrevival.amr.unity.merge.Surface(it.width, it.height, it.argb, false) }
        })

    /** Do not capture the decoded bundles, staged archive or caller's byte arrays. */
    private fun candidate(info: ModInfo, name: String, layer: String?, original: () -> BundleContents?): Pending {
        val logical = requireNotNull(info.file.logical)
        return Pending(info, SimilarImport(info.id, logical, info.parts.single(), name, info.name, layer) {
            val left = checkNotNull(original())
            val right = BundleContents.forReview(File(library.incoming(info.id), info.file.path))
            reviewPair(info, left, right)
        })
    }

    /** Look for exact matches, including pending versions in this batch,
     * before queuing the first similarity against a known version. */
    private suspend fun accept(info: ModInfo, session: Session, game: GameSession?, opened: ImportBundle?): Boolean {
        val logical = info.file.logical ?: return true
        val key = info.parts.singleOrNull() ?: return true
        if (info.file.kind != FileKind.BUNDLE) return true
        val ctx = coroutineContext
        val incoming by lazy(LazyThreadSafetyMode.NONE) {
            opened?.contents() ?: BundleContents.forReview(File(library.incoming(info.id), info.file.path))
        }
        val edits = info.file.delta?.toSet()
        var similar: Pending? = null
        fun compare(
            name: String, ids: Set<Long>?, layer: String? = null, pending: Boolean = false, later: (() -> BundleContents?)? = null, read: () -> BundleContents?,
        ): Boolean {
            ctx.ensureActive()
            return try {
                val other = read() ?: return false
                val review = reviewPair(info, other, incoming)
                when (review.importMatch(engine.codec, ids, edits) { ctx.ensureActive() }) {
                    ImportMatch.EXACT -> true
                    ImportMatch.SIMILAR -> {
                        if (!pending && similar == null) similar = candidate(info, name, layer, later ?: read)
                        false
                    }
                    ImportMatch.DISTINCT -> false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }
        val part = PartRef(logical.lowercase(), key)
        for (item in session.pendingByPart[part].orEmpty()) {
            val earlier = item.info
            if (earlier.file.sha1.isNotBlank() && earlier.file.sha1 == info.file.sha1 || compare(earlier.name, earlier.file.delta?.toSet(), pending = true) {
                    BundleContents.forReview(File(library.incoming(earlier.id), earlier.file.path))
                }) {
                session.duplicates += t(R.string.import_duplicate, info.name, earlier.name)
                return false
            }
        }
        val peers = library.mods.value.filter { mod -> mod.info.file.logical.equals(logical,true) &&
            !mod.info.awaitingSplit && mod.info.file.kind == FileKind.BUNDLE && key in mod.info.parts }.sortedByDescending { it.inUse }
        for (peer in peers) {
            if (compare(peer.info.name, peer.info.file.delta?.toSet(), peer.layerKey.takeIf { peer.info.parts == info.parts }) { BundleContents.forReview(library.fileOf(peer.info)) }) {
                session.duplicates += t(R.string.import_duplicate, info.name, peer.info.name)
                return false
            }
        }
        if (game != null && compare(t(R.string.parts_original), null, later = {
                // The review can be opened much later, from the file as it is then.
                game.index.resolve(logical)?.let { pristineBundle(game, it) }?.let { BundleContents.read(it, consume = true) }
            }) { game.index.resolve(logical)?.let { originals.contents(game, it) } }) {
            session.identical += info.name
            return false
        }
        val pending = similar ?: return true
        session.pending[info.id] = pending
        session.pendingByPart.getOrPut(part) { ArrayList() } += pending
        return false
    }

    /** Saves one bundle as a version of each part it changes; what the library has already is left out. */
    private suspend fun save(
        unit: Staged,
        found: Found,
        digest: ImportedFile,
        bundle: ImportBundle?,
        summary: BundleSummary?,
        logical: String?,
        pictures: List<Pair<String, File>>,
        note: File?,
        renders: Int,
        game: GameSession?,
        session: Session,
        textures: Set<Long>? = null,
        generated: ByteArray? = null,
        about: String = "",
    ): List<ModInfo> {
        val origin = newId()
        val name = sanitize(logical?.substringAfterLast('/') ?: found.file.name)
        val warnings = LinkedHashSet<ModWarning>()
        val file = inspectFile(name, found.file.name, found.relative, logical, digest, bundle, summary,
            game.takeIf { textures == null }, warnings).let { info ->
            if (textures == null) info else info.copy(textureOnly = true, delta = textures.sorted(),
                deltaVersion = game?.index?.versionId, replaced = textures.size)
        }
        if (file.delta?.isEmpty() == true) {
            session.identical += found.file.name
            return emptyList()
        }
        val skippedBefore = session.count
        val description = note?.let { readText(it) } ?: about
        val author = Regex("""(?:作者|制作|author)\s*[:：]\s*(.+)""", RegexOption.IGNORE_CASE).find(description)?.groupValues?.get(1)?.trim().orEmpty()
        val source = ModInfo(
            id = origin,
            name = unit.title,
            author = author.take(60),
            description = description.take(4000),
            source = unit.sourceName,
            importedAt = System.currentTimeMillis(),
            characters = operatorsOf(logical) { summary },
            skins = skinsOf(logical),
            tags = listOf(ContentTypes.classify(logical)),
            file = file,
            warnings = warnings.toList(),
            fingerprint = Pieces.fingerprint(logical, found.relative, digest.sha1),
            batch = unit.batch,
            archiveKeys = unit.archiveKeys,
            previewVersion = PREVIEW_VERSION,
        )
        val covers = pictures
            .sortedWith(compareByDescending<Pair<String, File>> { it.second.nameWithoutExtension.lowercase().let { n -> n.startsWith("preview") || n.startsWith("cover") || n.contains("预览") } }.thenBy { it.first })
            .take(8).map { it.second }
        // A part has its own still drawn when a list shows it, so only a bundle kept whole gets a picture here.
        val plan = Pieces.plan(file, trim = true) { runCatching { bundle?.parts() }.getOrNull() }
        if (!plan.first().cut) bundle?.resident?.let { library.opened.offer(file.sha1, it) }
        val stored = write(source, found.file, plan, skip = session.present, session = session, game = game, opened = bundle, generated = generated) { info, dir ->
            covers.mapIndexedNotNull { i, picture -> savePreview(picture, File(dir, "image$i.webp"))?.name }.ifEmpty {
                if (info.cut || bundle == null) emptyList()
                else {
                    val preview = if (plan.first().cut) ImportBundle.open(File(dir.parentFile, info.file.path)) else bundle
                    renderPreviews(preview, dir, renders, changed = info.file.delta, textureOnly = file.textureOnly)
                }
            }
        }
        library.adopt(stored)
        session.imported += stored
        if (stored.isEmpty() && session.count == skippedBefore) session.duplicates += t(R.string.import_duplicate, found.file.name, session.present.lastOrNull()?.let(library::get)?.info?.name.orEmpty())
        for (info in stored) log.info("${t(R.string.op_import)} · ${info.name}\n${unit.sourceName} / ${found.relative}\n${library.fileOf(info)}\n${logical.orEmpty()} · ${info.parts.joinToString()}\nID ${info.id}", "Import")
        return stored
    }

    /**
     * Puts the [pieces] of [input] into the library without listing them yet, each with the
     * pictures [draw] makes for it. A bundle that turns out not to come apart is kept whole. A
     * piece the library has already is left out, and its id added to [skip].
     */
    private suspend fun write(
        source: ModInfo, input: File, pieces: List<Piece>, skip: MutableSet<String>,
        session: Session? = null, game: GameSession? = null, opened: ImportBundle?, generated: ByteArray? = null,
        draw: (ModInfo, File) -> List<String>,
    ): List<ModInfo> {
        val staged = ArrayList<ModInfo>()
        fun put(info: ModInfo, data: BundleOutput?) {
            library.sameVersion(info, source.id)?.let {
                skip += it.id
                return
            }
            val dir = library.incoming(info.id)
            val target = File(dir, info.file.path)
            // The entire .incoming directory is unpublished until store() renames it.
            if (data != null) target.writeAtomically(data::writeTo)
            else if (session != null && input.path.startsWith(session.dir.path + File.separator) && input.renameTo(target)) opened?.moved(target)
            else input.copyTo(target, overwrite = true, bufferSize = 128 * 1024)
            staged += info.copy(previews = draw(info, File(dir, ModLibrary.PREVIEWS).apply { mkdirs() }))
        }
        try {
            var plan = pieces
            if (plan.first().cut) {
                try {
                    Pieces.writeCuts(source, checkNotNull(opened).cutter(), plan, ::put)
                } catch (e: Exception) {
                    if (e is CancellationException || !Pieces.uncuttable(e)) throw e
                    log.warn("Kept in one piece · ${source.file.logical} · ${e.message}", "Import")
                    staged.forEach { library.incoming(it.id).deleteRecursively() }
                    staged.clear()
                    plan = listOf(Pieces.whole(plan, source.file.delta))
                }
                // A failed cut also needs to release the source before opening the fallback.
                opened?.resident?.nodes?.clear()
            }
            if (!plan.first().cut) {
                val piece = plan.single()
                put(source.copy(
                    parts = piece.parts, pending = piece.pending,
                    from = ImportedFile(source.file.sha1, source.file.md5, source.file.size),
                ), generated?.let(::BundleOutput))
            }
            // Keep small imports in hand. Release a large bank before opening
            // the comparison peer, and fetch pages from the private staged file.
            val whole = opened?.takeUnless { pieces.first().cut || (it.resident?.nodes?.sumOf { node -> node.data.size.toLong() } ?: 0L) >= (8L shl 20) }
            if (whole == null) opened?.resident?.nodes?.clear()
            return staged.filter { session == null || accept(it, session, game, whole) }.map { library.store(it) }
        } finally {
            for (info in staged) if (session?.pending?.containsKey(info.id) != true) library.incoming(info.id).deleteRecursively()
        }
    }

    /** What could not be measured against a version of the game is not tried with it again until the app restarts. */
    private val unmeasured = java.util.Collections.synchronizedSet(HashSet<String>())

    /** Versions that are still in one piece because what they change was not known when they were stored. */
    fun unsettled(game: GameSession): List<LibraryMod> =
        library.mods.value.filter { it.info.pending && it.info.file.logical != null && "${game.index.versionId}|${it.id}" !in unmeasured }

    /**
     * Takes apart what was imported before the game could be read, now that it can: what each such
     * file changes is measured, and it becomes a version of every part it does change. What was in
     * use stays in use. [original] is given a file that has been cut, before it is deleted.
     */
    suspend fun settle(game: GameSession, progress: Progress, original: (String, File) -> Unit = { _, _ -> }): Int = withContext(Dispatchers.IO) {
        val waiting = unsettled(game)
        for ((i, mod) in waiting.withIndex()) {
            coroutineContext.ensureActive()
            val info = mod.info
            unmeasured += "${game.index.versionId}|${mod.id}"
            progress.update(t(R.string.import_step_analyze, info.file.logical!!), i, waiting.size)
            try {
                val current = game.index.resolve(info.file.logical) ?: continue
                val input = library.fileOf(info)
                val opened = ImportBundle.open(input)
                val result = opened.delta(pristineBundle(game, current) ?: continue, engine.codec)
                val file = if (!result.matchedFile) info.file else info.file.copy(
                    delta = result.delta.sorted(), deltaVersion = game.index.versionId, comparisonVersion = COMPARISON_VERSION,
                    replaced = result.replaced, added = result.added, identical = result.identical,
                )
                val source = info.copy(file = file, pending = false, warnings = info.warnings + listOfNotNull(when {
                    !result.matchedFile -> ModWarning(ModWarning.FILE_MISMATCH, info.file.path)
                    result.delta.isEmpty() -> ModWarning(ModWarning.NO_CHANGE, info.file.path)
                    else -> null
                }))
                val pieces = Pieces.plan(file, trim = true) { runCatching { opened.parts() }.getOrNull() }
                if (!pieces.first().cut) {
                    val measured = source.copy(parts = pieces.single().parts)
                    val duplicate = library.sameVersion(measured)
                    if (duplicate == null) {
                        library.relocate(measured)
                    } else {
                        if (mod.inUse) library.choose(listOf(duplicate.id), listOf(info.id))
                        original(info.id, library.fileOf(info))
                        library.delete(listOf(info.id))
                    }
                    continue
                }
                val covers = info.previews.filter { !it.startsWith("render") }
                val present = LinkedHashSet<String>()
                val stored = write(source, input, pieces, present, opened = opened) { _, dir ->
                    covers.filter { name -> runCatching { library.previewOf(info.id, name).copyTo(File(dir, name), overwrite = true) }.isSuccess }
                }
                if (stored.any { it.id == info.id }) {
                    // It did not come apart, and has been put back whole.
                    library.adopt(stored)
                    continue
                }
                library.adopt(stored)
                if (mod.inUse) library.choose(stored.map { it.id } + present, listOf(info.id))
                original(info.id, library.fileOf(info))
                library.delete(listOf(info.id))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log.warn("${info.file.logical} · ${e.message}", "Import")
            }
        }
        waiting.size
    }

    /**
     * The operators a bundle is for. Its path names them; a bundle that names none there but many
     * inside (an avatar hub) belongs to no one. [summary] is only asked for when the path is silent.
     */
    private fun operatorsOf(logical: String?, summary: () -> BundleSummary?): List<String> {
        if (logical != null && ContentTypes.classify(logical) == ContentTypes.STORY) {
            return listOfNotNull(catalog.resources.portraitOwner(logical)?.let { catalog.operator(it)?.id })
        }
        val named = logical?.let { LogicalPath.characterIds(it) }.orEmpty()
        val ids = named.ifEmpty { summary()?.characterIds.orEmpty().takeIf { it.size <= SHARED_LIMIT }.orEmpty() }
        return ids.mapNotNull { catalog.operator(it)?.id }.distinct()
    }

    /** Only a bundle made for one outfit (animated artwork) names it; `skinpack/` holds them all. */
    private fun skinsOf(logical: String?): List<String> = logical?.let { catalog.skinsIn(listOf(it)) }.orEmpty().toList()

    /** Renders up to [limit] textures of [bundle] into [dir]; returns the file names. */
    private fun renderPreviews(
        bundle: ImportBundle, dir: File, limit: Int, prefix: String = "render${PREVIEW_VERSION}", changed: List<Long>? = null,
        textureOnly: Boolean = false,
    ): List<String> {
        dir.mkdirs()
        val names = ArrayList<String>()
        runCatching {
            PreviewRenderer.render(bundle, limit, media, changed.orEmpty().toSet(), textureOnly).forEachIndexed { i, bitmap ->
                val out = File(dir, "${prefix}_$i.webp")
                try {
                    out.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 88, it)) }
                    names += out.name
                } finally {
                    bitmap.recycle()
                }
            }
        }.onFailure { log.warn(t(R.string.import_preview_failed, it.message ?: "")) }
        return names
    }

    private fun readText(file: File): String {
        val bytes = ByteArray(minOf(file.length(), 16L * 1024).toInt())
        file.inputStream().buffered().use { java.io.DataInputStream(it).readFully(bytes) }
        val utf8 = String(bytes, Charsets.UTF_8)
        return if (utf8.contains('\uFFFD')) String(bytes, charset("GBK")) else utf8.removePrefix("\uFEFF")
    }

    private fun savePreview(source: File, target: File): File? = runCatching {
        writePreview(target) { source.inputStream() }
        target
    }.getOrNull()

    private fun writePreview(target: File, open: () -> java.io.InputStream) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, bounds) }
        check(bounds.outWidth > 0 && bounds.outHeight > 0) { t(R.string.preview_invalid) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
        val bitmap = open().use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
            ?: error(t(R.string.preview_invalid))
        try {
            target.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 88, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    /** The editor holds document URIs until Save. Only app-owned file names reach the record. */
    suspend fun edit(id: String, name: String, description: String, previews: List<String>) = withContext(Dispatchers.IO) {
        val old = library.get(id)?.info ?: error(t(R.string.mod_deleted))
        val created = mutableListOf<File>()
        try {
            val names = previews.map { source ->
                if (source in old.previews) return@map source
                val uri = Uri.parse(source)
                require(uri.scheme == "content") { t(R.string.preview_invalid) }
                val target = library.previewOf(id, "custom_${newId()}.webp")
                target.parentFile?.mkdirs()
                created += target
                writePreview(target) { context.contentResolver.openInputStream(uri) ?: error(t(R.string.preview_invalid)) }
                target.name
            }
            library.commitPreviews(old, old.copy(
                name = name.trim().ifEmpty { old.name }, description = description.trim().take(4000),
                previews = names, previewVersion = if (names == old.previews) old.previewVersion else PREVIEW_VERSION,
            ))
        } finally {
            val saved = library.get(id)?.info?.previews.orEmpty()
            created.filterNot { it.name in saved }.forEach { it.delete() }
        }
    }

    /** Inspect the installed copy, without reimporting it or changing which version is in use. */
    suspend fun refreshMod(id: String, game: GameSession?): Boolean = withContext(Dispatchers.IO) {
        val previous = library.get(id)?.info ?: error(t(R.string.mod_deleted))
        val dir = library.dir(id)
        val disk = AppJson.decodeFromString(ModInfo.serializer(), File(dir, Shelf.RECORD).readText())
        val file = disk.file
        check(disk.id == id && file.path == previous.file.path)
        val generated = mutableListOf<String>()
        val warnings = mutableListOf<ModWarning>()
        try {
            val source = library.fileOf(previous)
            val digest = identify(source)
            val bundle = if (file.kind == FileKind.BUNDLE || isUnityFs(source)) ImportBundle.open(source) else null
            val summary = bundle?.summary()
            val logical = resolveLogical(file.origin.ifEmpty { file.path }, summary, game) ?: file.logical
            val sha1 = digest.sha1
            if (file.textureOnly && (sha1 != file.sha1 || logical != file.logical || file.delta.isNullOrEmpty()))
                throw java.io.IOException(t(R.string.png_target, source.name))
            val refreshed = inspectFile(
                file.path, source.name, file.origin, logical, digest, bundle, summary, game, warnings, previous = file,
            ).copy(textureOnly = file.textureOnly)
            if (bundle != null && !disk.cut) {
                generated += renderPreviews(bundle, File(dir, ModLibrary.PREVIEWS), 2, "render${PREVIEW_VERSION}_${newId()}", refreshed.delta, refreshed.textureOnly)
            }
            val kept = disk.previews.filter { name ->
                File(name).name == name && library.previewOf(id, name).isFile && (generated.isEmpty() || !name.startsWith("render"))
            }
            library.commitPreviews(previous, disk.copy(
                file = refreshed, tags = refreshed.contents, characters = operatorsOf(logical) { summary }, skins = skinsOf(logical),
                warnings = warnings, fingerprint = Pieces.fingerprint(logical, file.origin, sha1), previews = kept + generated,
                previewVersion = if (generated.isNotEmpty()) PREVIEW_VERSION else disk.previewVersion,
            ))
            if (disk.pending && game != null) unmeasured.remove("${game.index.versionId}|$id")
            generated.isNotEmpty() || disk.cut
        } finally {
            val saved = library.get(id)?.info?.previews.orEmpty()
            generated.filterNot { it in saved }.forEach { library.previewOf(id, it).delete() }
        }
    }

    /** Generated pictures affected by renderer fixes; supplied pictures are left intact. */
    fun previewsToRedraw(): List<ModInfo> = library.mods.value.map { it.info }.filter(::needsPreviewRedraw)

    /**
     * Draws the pictures of [mods] again with the current renderer: a still of animated artwork
     * or a model instead of its atlas page, or artwork with corrected transparency. Pictures
     * supplied with a mod are never touched; unreadable bundles keep their old thumbnails.
     */
    suspend fun redrawPreviews(mods: List<ModInfo>, progress: Progress) = withContext(Dispatchers.IO) {
        mods.forEachIndexed { i, info ->
            progress.update(info.name, i, mods.size)
            val file = info.file
            val source = library.fileOf(info)
            val pictures = if (source.isFile) {
                runCatching { PreviewRenderer.render(BundleFile.read(source), 1, media, file.delta.orEmpty().toSet(), file.textureOnly) }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            if (library.get(info.id)?.info != info) {
                pictures.forEach { it.recycle() }
                return@forEachIndexed
            }
            // A failed render has not upgraded the stored picture; keep it eligible for retry.
            if (pictures.isEmpty()) return@forEachIndexed
            val names = run {
                val dir = File(library.dir(info.id), "previews")
                dir.mkdirs()
                pictures.mapIndexed { n, bitmap ->
                    // A new name each time, so no cached copy of the old picture is shown.
                    val out = File(dir, "render${PREVIEW_VERSION}_$n.webp")
                    out.outputStream().use { bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 88, it) }
                    bitmap.recycle()
                    out.name
                }
            }
            library.update(info.id) { current ->
                if (current.previews == info.previews) current.copy(previews = names, previewVersion = PREVIEW_VERSION) else current
            }
            val saved = library.get(info.id)?.info?.previews.orEmpty()
            File(library.dir(info.id), "previews").listFiles()
                ?.filter { it.name.startsWith("render") && it.name !in saved }?.forEach { it.delete() }
        }
        progress.update("", mods.size, mods.size)
    }

    companion object {
        /** Bumped when rendered pictures change enough to redraw old ones. */
        const val PREVIEW_VERSION = 5
        private const val REDRAW_LIMIT = 96L * 1024 * 1024

        internal fun needsPreviewRedraw(info: ModInfo): Boolean {
            // A part is drawn when a list shows it. Audio-only bundles intentionally have no generated image.
            if (info.cut) return false
            if (info.tags.isNotEmpty() && info.tags.all { it in setOf(ContentTypes.VOICE, ContentTypes.MUSIC, ContentTypes.SOUND) }) return false
            val required = when {
                // Version 5 shows a picture the mod changes, which only an album known to be changed in part can gain from.
                info.tags.any { it == ContentTypes.CG } && !info.file.delta.isNullOrEmpty() -> 5
                info.previews.isEmpty() || info.tags.any { it in setOf(ContentTypes.ORIGINAL, ContentTypes.SKIN, ContentTypes.STORY) } -> 4
                // Version 3 already fixed animated/model thumbnails; don't redraw them again
                // for version 4's static-artwork transparency correction.
                info.tags.any { it in setOf(ContentTypes.DYNAMIC, ContentTypes.CHIBI, ContentTypes.ENEMY) } -> 3
                else -> 0
            }
            return info.previewVersion < required && info.previews.all { it.startsWith("render") } &&
                info.file.kind == FileKind.BUNDLE && info.file.size <= REDRAW_LIMIT
        }

        /** Up to this many bundles share the pictures and notes beside them, and get a second rendered preview. */
        private const val SHARED_LIMIT = 4

        /** Files found beside bundles that are no bundles themselves. Archives among them are opened afterwards. */
        private val KNOWN_COMPANIONS = setOf(
            "zip", "7z", "rar", "mp4", "webm", "psd", "skel", "atlas", "json", "ini", "url", "html", "htm", "pdf", "doc", "docx",
            "wav", "ogg", "mp3", "bat", "exe", "db", "nomedia", "ds_store", "xml", "lnk",
        )

        /** The name versions from [source] get unless another is typed: its own, without a file's extension. */
        fun defaultTitle(source: ImportSource): String = defaultTitle(source.name, source is ImportSource.Folder)

        /** Folder names keep their dots ("skin v1.2"); only files lose the extension. */
        internal fun defaultTitle(name: String, folder: Boolean): String = (if (folder) name else name.substringBeforeLast('.')).ifBlank { name }
    }
}
