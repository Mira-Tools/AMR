package org.qaqrevival.amr.core

import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.qaqrevival.amr.BuildConfig
import org.qaqrevival.amr.R
import org.qaqrevival.amr.engine.HealthCheck
import org.qaqrevival.amr.engine.HealthReport
import org.qaqrevival.amr.library.BackupFolder
import org.qaqrevival.amr.library.BackupPlace
import org.qaqrevival.amr.library.ChangeCause
import org.qaqrevival.amr.library.ChangeKind
import org.qaqrevival.amr.library.ContentTypes
import org.qaqrevival.amr.library.ImportSource
import org.qaqrevival.amr.library.LibraryBackup
import org.qaqrevival.amr.library.ModPacks
import org.qaqrevival.amr.library.Preset
import org.qaqrevival.amr.library.PresetExchange
import org.qaqrevival.amr.library.PresetFormatException
import org.qaqrevival.amr.library.PresetItem
import org.qaqrevival.amr.library.PresetLookup
import org.qaqrevival.amr.library.RotationPool
import org.qaqrevival.amr.library.SavedState
import org.qaqrevival.amr.library.StorageReport
import org.qaqrevival.amr.library.changesTo
import org.qaqrevival.amr.library.pageLink
import org.qaqrevival.amr.transfer.LanTransfer
import org.qaqrevival.amr.ui.LibraryTools
import org.qaqrevival.amr.ui.ShareForm
import org.qaqrevival.amr.work.OperationProgress
import org.qaqrevival.amr.work.OperationReporter
import org.qaqrevival.amr.work.OperationResult
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** [LibraryTools] over the real library. */
class GraphTools(private val graph: AppGraph, private val files: () -> File) : LibraryTools {
    /** What only an activity can do. */
    interface Host {
        fun pickArchiveTarget(name: String)
        fun pickPresetTarget(name: String)
        fun pickPresets()
        /** Asked for one way or the other from the start: the app can be gone before the answer comes. */
        fun pickBackupFolder(restore: Boolean)
        fun send(intent: Intent)
        fun requestLocalNetwork()
        fun keepScreenOn(on: Boolean)
    }

    @Volatile var host: Host? = null

    private val app get() = graph.app
    private val scope get() = graph.scope
    private val library get() = graph.library
    private val book get() = graph.book
    private val name = "AMR ${BuildConfig.VERSION_NAME}"
    private val texts = ContextTexts(app)
    private val packs by lazy { ModPacks(library, name, texts::reason) }
    private val backups by lazy { LibraryBackup(library, book, packs, texts::reason) }

    private fun t(id: Int, vararg args: Any): String = app.getString(id, *args)
    private fun q(id: Int, count: Int): String = app.resources.getQuantityString(id, count, count)
    private fun mods() = library.mods.value

    // ---- presets ---------------------------------------------------------------------------------

    override val presets: StateFlow<List<Preset>> = book.presets.value.map { it.presets }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    override suspend fun createPreset(name: String, only: Boolean, items: List<PresetItem>): String = book.createPreset(name, only, items).id
    override fun changePreset(id: String, change: (Preset) -> Preset) { scope.launch { book.changePreset(id, change) } }
    override fun movePreset(id: String, step: Int) { scope.launch { book.movePreset(id, step) } }
    override fun deletePreset(id: String) { scope.launch { book.deletePreset(id) } }

    override fun usePreset(id: String) {
        val preset = if (id == Preset.ORIGINAL) Preset(id, t(R.string.preset_original)) else presets.value.firstOrNull { it.id == id } ?: return
        val plan = PresetLookup(mods()).plan(preset)
        val kind = if (id == Preset.ORIGINAL) ChangeKind.RESTORE else ChangeKind.PRESET
        graph.operations.choose(plan.use, plan.drop, ChangeCause(kind, if (kind == ChangeKind.PRESET) preset.name else ""))
    }

    override suspend fun readPresets(text: String): Int = try {
        withContext(Dispatchers.Default) { book.addPresets(PresetExchange.read(text)).size }
    } catch (_: PresetFormatException) {
        0
    }

    override fun pickPresets() { host?.pickPresets() }

    fun onPresetsPicked(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val archives = uris.filter { isPack(document(it)) }
            if (archives.isNotEmpty()) importPacks(archives.map(::document))
            var added = 0
            for (uri in uris - archives.toSet()) added += runCatching {
                app.contentResolver.openInputStream(uri)?.use { readPresets(it.readNBytes(MAX_PRESETS).decodeToString()) }
            }.getOrNull() ?: 0
            if (archives.size < uris.size) graph.operations.report(OperationResult(t(R.string.preset_title),
                if (added > 0) q(R.plurals.preset_added, added) else t(R.string.preset_unreadable), added > 0))
        }
    }

    private var presetToSave: String? = null

    override fun sharePreset(id: String, form: ShareForm) {
        val preset = presets.value.firstOrNull { it.id == id } ?: return
        when (form) {
            ShareForm.TEXT -> scope.launch {
                val text = withContext(Dispatchers.Default) { t(R.string.preset_text, preset.name, preset.parts) + "\n" + PresetExchange.code(listOf(preset)) }
                host?.send(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text))
            }
            ShareForm.FILE -> {
                presetToSave = id
                host?.pickPresetTarget(fileName(preset.name) + ".json")
            }
            ShareForm.MODS -> {
                val used = PresetLookup(mods()).plan(preset).entries.mapNotNull { it.mod?.id }
                share(used, listOf(preset), preset.name)
            }
        }
    }

    fun onPresetTarget(uri: Uri?) {
        val preset = presets.value.firstOrNull { it.id == presetToSave }
        presetToSave = null
        if (uri == null || preset == null) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                output(uri).use { it.write(PresetExchange.file(listOf(preset), name, java.time.Instant.now().toString()).toByteArray()) }
            }.onSuccess { graph.operations.report(OperationResult(t(R.string.preset_share), t(R.string.export_saved), true)) }
                .onFailure { graph.operations.report(OperationResult(t(R.string.preset_share), texts.reason(it), false)) }
        }
    }

    override fun copied(): String = runCatching {
        app.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(app)?.toString()
    }.getOrNull().orEmpty()

    // ---- rotation --------------------------------------------------------------------------------

    override val rotations: StateFlow<List<RotationPool>> = book.rotations.value.map { it.pools }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    override fun setRotation(pool: RotationPool) { scope.launch { book.setRotation(pool) } }
    override fun rotateNow(part: String) = graph.operations.rotateNow(part)

    // ---- history ---------------------------------------------------------------------------------

    override val history get() = book.history.value
    override val usage get() = book.usage.value

    override fun undo(id: String) {
        history.value.entries.firstOrNull { it.id == id }?.let { goBackTo(it.before) }
    }

    override fun goBackTo(chosen: List<String>) {
        val (use, drop) = changesTo(chosen, mods())
        graph.operations.choose(use, drop, ChangeCause(ChangeKind.UNDO))
    }

    // ---- versions --------------------------------------------------------------------------------

    override suspend fun describe(id: String, author: String, note: String, labels: List<String>, link: String) {
        library.update(id) {
            it.copy(author = author.trim().take(60), note = note.trim().take(4000), link = pageLink(link).orEmpty(),
                labels = labels.map { label -> label.trim().take(30) }.filter { label -> label.isNotEmpty() }.distinct().take(30))
        }
    }

    override fun pin(id: String, pinned: Boolean) { scope.launch { library.update(id) { it.copy(pinned = pinned) } } }

    // ---- archives --------------------------------------------------------------------------------

    private class Export(val ids: List<String>, val presets: List<Preset>, val name: String)

    private var pending: Export? = null

    private fun fileName(text: String) = text.replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), "_").trim().trim('.').take(80).ifEmpty { "AMR" }

    override fun export(ids: List<String>, share: Boolean) {
        val chosen = ids.toSet()
        val infos = mods().filter { it.id in chosen }.map { it.info }
        if (infos.isEmpty()) return
        val label = ModPacks.nameOf(infos, "AMR")
        if (share) share(ids, emptyList(), label) else {
            pending = Export(ids, emptyList(), label)
            host?.pickArchiveTarget("$label.zip")
        }
    }

    fun onArchiveTarget(uri: Uri?) {
        val export = pending ?: return
        pending = null
        if (uri != null) write(export, done = { OperationResult(t(R.string.export_title), t(R.string.export_saved), true) },
            discard = { DocumentsContract.deleteDocument(app.contentResolver, uri) }) { output(uri) }
    }

    private fun share(ids: List<String>, presets: List<Preset>, label: String) {
        val folder = File(app.cacheDir, "share")
        val file = File(folder, fileName(label) + ".zip")
        write(Export(ids, presets, label), done = {
            val uri = androidx.core.content.FileProvider.getUriForFile(app, "${app.packageName}.files", file)
            withContext(Dispatchers.Main) {
                host?.send(Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }
            null
        }, discard = { file.delete() }) {
            // Only the last archive is kept for the app it was handed to.
            folder.deleteRecursively()
            folder.mkdirs()
            file.outputStream()
        }
    }

    /** @param discard removes an archive that did not get to its end. */
    private fun write(export: Export, done: suspend () -> OperationResult?, discard: () -> Unit, open: () -> OutputStream) {
        graph.operations.run(t(R.string.export_title)) { progress ->
            val chosen = export.ids.toSet()
            withContext(Dispatchers.IO) {
                try {
                    open().buffered(256 * 1024).use { packs.write(it, mods().filter { mod -> mod.id in chosen }.map { mod -> mod.info }, export.presets, progress) }
                } catch (e: Throwable) {
                    runCatching { discard() }
                    throw e
                }
            }
            done()
        }
    }

    private fun output(uri: Uri): OutputStream = app.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("No output stream")

    /** A file wherever it is: open for as long as what it is given to runs. */
    private interface Archive {
        suspend fun <T> read(block: suspend (InputStream) -> T): T
    }

    private fun document(uri: Uri) = object : Archive {
        override suspend fun <T> read(block: suspend (InputStream) -> T): T =
            (app.contentResolver.openInputStream(uri) ?: throw IOException(t(R.string.import_nothing))).use { block(it) }
    }

    /** One the scan found, read through the file service. */
    private fun remote(path: String) = object : Archive {
        override suspend fun <T> read(block: suspend (InputStream) -> T): T = coroutineScope {
            graph.games.remote().read(path) { input -> runBlocking(coroutineContext.job) { block(input) } }
        }
    }

    private fun archiveOf(source: ImportSource): Archive? = when (source) {
        is ImportSource.Document -> document(source.uri)
        is ImportSource.Remote -> if (source.path.endsWith(".zip", true)) remote(source.path) else null
        // What AMR writes is always one file.
        is ImportSource.Folder, is ImportSource.Volumes -> null
    }

    private suspend fun isPack(archive: Archive): Boolean = try {
        archive.read { ModPacks.isPack(it) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    /** Takes the archives AMR wrote out of [sources] and brings them back as they were; the others are left to the import. */
    suspend fun takePacks(sources: List<ImportSource>): List<ImportSource> {
        val packs = sources.mapNotNull { source -> archiveOf(source)?.takeIf { isPack(it) }?.let { source to it } }
        if (packs.isNotEmpty()) importPacks(packs.map { it.second })
        return sources - packs.mapTo(HashSet()) { it.first }
    }

    private fun importPacks(archives: List<Archive>) = graph.operations.run(t(R.string.op_import)) { progress ->
        val results = withContext(Dispatchers.IO) { archives.map { archive -> archive.read { packs.read(it.buffered(256 * 1024), progress = progress) } } }
        val added = results.flatMap { it.added }
        val presets = results.flatMap { book.addPresets(it.presets) }
        val failed = results.flatMap { it.failed }
        val message = buildList {
            if (added.isNotEmpty()) add(q(R.plurals.import_imported, added.size))
            results.sumOf { it.known.size }.takeIf { it > 0 }?.let { add(q(R.plurals.import_duplicates, it)) }
            if (presets.isNotEmpty()) add(q(R.plurals.preset_added, presets.size))
            if (failed.isNotEmpty()) add(q(R.plurals.import_failures, failed.size))
        }.joinToString(t(R.string.list_separator)).ifEmpty { t(R.string.import_nothing) }
        // A preset says itself what to use; without one it is asked as after any import.
        if (presets.isEmpty()) graph.operations.offer(added.map { it.id })
        OperationResult(t(R.string.op_import), message, failed.isEmpty() || added.isNotEmpty(), failed)
    }

    // ---- health ----------------------------------------------------------------------------------

    private val healthState = SavedState(File(app.filesDir, "state/health.json"), HealthReport.serializer(), HealthReport("", "", 0, emptyList()))
    override val health: StateFlow<HealthReport?> = healthState.value.map { it.takeIf { report -> report.time > 0 } }.stateIn(scope, SharingStarted.Eagerly, null)
    private val _healthProgress = MutableStateFlow<OperationProgress?>(null)
    override val healthProgress: StateFlow<OperationProgress?> = _healthProgress.asStateFlow()
    private var healthJob: Job? = null
    @Volatile private var healthStop = false

    init {
        scope.launch(Dispatchers.IO) { healthState.load() }
    }

    @Synchronized
    override fun checkHealth() {
        if (healthJob?.isActive == true) return
        healthStop = false
        healthJob = scope.launch {
            val title = t(R.string.health_title)
            _healthProgress.value = OperationProgress(title)
            try {
                val session = graph.games.session()
                val report = HealthCheck(graph.engine, texts::reason).run(session, mods(), OperationReporter(title) { _healthProgress.value = it }) { healthStop }
                healthState.update { report }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                graph.operations.report(OperationResult(title, texts.reason(e), false))
            } finally {
                _healthProgress.value = null
            }
        }
    }

    override fun stopHealth() { healthStop = true }

    // ---- storage ---------------------------------------------------------------------------------

    private fun size(dir: File) = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    override suspend fun storage(): StorageReport = withContext(Dispatchers.IO) {
        val sizes = mods().associate { mod ->
            // The bundle's size is on record; only the pictures need the disk.
            val pictures = File(library.dir(mod.id), "previews").listFiles().orEmpty().sumOf { it.length() }
            mod.id to mod.info.file.size + pictures
        }
        StorageReport(
            types = mods().groupBy { ContentTypes.classify(it.info.file.logical) }.mapValues { (_, list) -> list.sumOf { sizes[it.id] ?: 0 } },
            originals = org.qaqrevival.amr.game.GameServer.entries.sumOf { graph.backups.totalSize(it) },
            replaced = size(File(files(), "replaced-mods")),
            cache = size(app.cacheDir),
            hd = graph.hd.store.size(),
            oldLibrary = graph.upgrade.size(),
            free = files().usableSpace,
            mods = sizes,
        )
    }

    override suspend fun clearCache() = withContext(Dispatchers.IO) {
        // An import that waits for a password goes on with what it has unpacked.
        if (graph.operations.busy || graph.operations.password.value != null) return@withContext
        // The code cache and what an open page reads from stay out of this.
        for (name in listOf("part-thumbnails", "parts", "share", "import")) File(app.cacheDir, name).deleteRecursively()
        // The image cache is open, so it has to clear itself.
        coil3.SingletonImageLoader.get(app).run { memoryCache?.clear(); diskCache?.clear() }
        Unit
    }

    // ---- backup ----------------------------------------------------------------------------------

    private val backupState = SavedState(File(app.filesDir, "state/backup.json"), BackupPlace.serializer(), BackupPlace())
    override val backup: StateFlow<BackupPlace> get() = backupState.value

    init {
        scope.launch(Dispatchers.IO) { backupState.load() }
    }

    /** Whether the folder of the last backup can still be written to. */
    private fun reachable(uri: String): Boolean = uri.isNotEmpty() &&
        app.contentResolver.persistedUriPermissions.any { it.uri.toString() == uri && it.isReadPermission && it.isWritePermission }

    override fun backUp(elsewhere: Boolean) {
        val place = backup.value
        if (elsewhere || !reachable(place.uri)) host?.pickBackupFolder(restore = false) else backUpTo(Uri.parse(place.uri))
    }

    override fun restoreBackup() { host?.pickBackupFolder(restore = true) }

    fun onBackupFolder(uri: Uri?, restore: Boolean) {
        if (uri == null) return
        runCatching { app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        if (restore) restoreFrom(uri) else backUpTo(uri)
    }

    private fun backUpTo(uri: Uri) = graph.operations.run(t(R.string.backup_title)) { progress ->
        val folder = TreeFolder(uri)
        val result = withContext(Dispatchers.IO) { backups.save(folder, progress) }
        backupState.update { BackupPlace(uri.toString(), folder.name, System.currentTimeMillis(), result.copied + result.kept, result.bytes) }
        OperationResult(t(R.string.backup_title), if (result.failed.isEmpty()) t(R.string.backup_done, result.copied, result.kept)
            else t(R.string.backup_partly, result.copied + result.kept, result.failed.size), result.failed.isEmpty(), result.failed)
    }

    private fun restoreFrom(uri: Uri) = graph.operations.run(t(R.string.backup_restore)) { progress ->
        val folder = TreeFolder(uri)
        withContext(Dispatchers.IO) { backups.count(folder) } ?: throw IOException(t(R.string.backup_none))
        val date = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date())
        val result = withContext(Dispatchers.IO) { backups.restore(folder, t(R.string.backup_preset, date), progress) }
        OperationResult(t(R.string.backup_restore), if (result.failed.isEmpty()) t(R.string.backup_restored, result.copied, result.kept)
            else t(R.string.backup_partly, result.copied + result.kept, result.failed.size), result.failed.isEmpty(), result.failed)
    }

    /** A folder of the system's folder picker. Its files are listed once; asking for each by name takes far longer. */
    private inner class TreeFolder(private val tree: Uri) : BackupFolder {
        private val resolver = app.contentResolver
        private val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        private val known: HashMap<String, Pair<Uri, Long>> by lazy {
            val found = HashMap<String, Pair<Uri, Long>>()
            val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_SIZE)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            resolver.query(children, columns, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) found[cursor.getString(1) ?: continue] = DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0)) to cursor.getLong(2)
            }
            found
        }

        val name: String get() = DocumentsContract.getTreeDocumentId(tree).substringAfterLast(':').ifEmpty { "/" }

        override fun files(): Map<String, Long> = known.mapValues { it.value.second }

        override suspend fun write(name: String, block: suspend (OutputStream) -> Unit) {
            val uri = known[name]?.first ?: DocumentsContract.createDocument(resolver, root, if (name.endsWith(".zip")) "application/zip" else "application/json", name)
                ?: throw IOException(name)
            known[name] = uri to 0
            output(uri).buffered(256 * 1024).use { block(it) }
        }

        override fun read(name: String): InputStream? = known[name]?.first?.let { resolver.openInputStream(it) }
        override fun delete(name: String) {
            known.remove(name)?.let { DocumentsContract.deleteDocument(resolver, it.first) }
        }
    }

    // ---- while the game runs ---------------------------------------------------------------------

    override val gate get() = graph.operations.gate.state
    override fun answerGate(close: Boolean) = graph.operations.gate.answer(close)

    // ---- transfer --------------------------------------------------------------------------------

    /** Offers files as if they had been picked. */
    var offer: (List<ImportSource>) -> Unit = {}
    /** Whether files that were offered still wait for a name, and so have to stay. They do for a password as well. */
    var offered: () -> Boolean = { false }
    private val lan by lazy {
        LanTransfer(app, graph, scope, { offered() || graph.operations.busy || graph.operations.password.value != null }) { files, names ->
            offer(files.mapIndexed { i, file -> ImportSource.Document(Uri.fromFile(file), names[i]) })
        }
    }
    override val transfer get() = lan.state
    private var closing: Job? = null

    override fun openTransfer() {
        closing?.cancel()
        lan.open()
        host?.keepScreenOn(true)
    }

    override fun closeTransfer() {
        host?.keepScreenOn(false)
        // A page that is only drawn anew, as when the phone is turned, keeps its code.
        closing = scope.launch {
            kotlinx.coroutines.delay(1000)
            lan.close()
        }
    }

    override fun allowTransfer() { host?.requestLocalNetwork() }

    private companion object {
        const val MAX_PRESETS = 4 * 1024 * 1024
    }
}
