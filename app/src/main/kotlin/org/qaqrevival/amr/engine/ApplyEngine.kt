package org.qaqrevival.amr.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.qaqrevival.amr.core.Hashes
import org.qaqrevival.amr.core.ArtworkQuality
import org.qaqrevival.amr.core.bundleWorkLock
import org.qaqrevival.amr.core.formatBytes
import org.qaqrevival.amr.library.FileKind
import org.qaqrevival.amr.core.OperationLog
import org.qaqrevival.amr.core.Texts
import org.qaqrevival.amr.core.reason
import org.qaqrevival.amr.R
import org.qaqrevival.amr.game.AbInfo
import org.qaqrevival.amr.game.CheckLists
import org.qaqrevival.amr.game.GameIndex
import org.qaqrevival.amr.game.GamePaths
import org.qaqrevival.amr.game.GameServer
import org.qaqrevival.amr.game.InstalledGame
import org.qaqrevival.amr.game.OriginalSource
import org.qaqrevival.amr.library.LibraryMod
import org.qaqrevival.amr.library.COMPARISON_VERSION
import org.qaqrevival.amr.library.ContentTypes
import org.qaqrevival.amr.library.ModFile
import org.qaqrevival.amr.library.ModLibrary
import org.qaqrevival.amr.privileged.GameFs
import org.qaqrevival.amr.privileged.RemoteEntry
import org.qaqrevival.amr.unity.ark.LogicalPath
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.bundle.BundleOutput
import org.qaqrevival.amr.unity.hd.HdJob
import org.qaqrevival.amr.unity.hd.HdPages
import org.qaqrevival.amr.unity.merge.AstcFiles
import org.qaqrevival.amr.unity.merge.BundleMerger
import org.qaqrevival.amr.unity.merge.MergeLayer
import org.qaqrevival.amr.unity.merge.NodeLeftovers
import org.qaqrevival.amr.unity.merge.TextureCodec
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** Everything needed to touch one installed client. */
class GameSession(
    val server: GameServer,
    val installed: InstalledGame?,
    val fs: GameFs,
    val index: GameIndex,
    val paths: GamePaths = GamePaths(server),
    val originals: OriginalSource = OriginalSource(fs, paths, installed?.apkPath),
)

fun interface Progress {
    fun update(step: String, done: Int, total: Int)
}

data class SyncReport(
    val written: List<String> = emptyList(),
    val restored: List<String> = emptyList(),
    val unchanged: Int = 0,
    val skipped: List<String> = emptyList(),
    val errors: List<String> = emptyList(),
    /** null when a complete reconciliation was needed, otherwise the affected logical files. */
    val targets: Set<String>? = null,
    val rejected: Set<String> = emptySet(),
    /** Files that are in place but have pages still to be enlarged. */
    val hdWaiting: Set<String> = emptySet(),
) {
    val ok: Boolean get() = errors.isEmpty()
}

/**
 * Brings the game files in line with the versions in use.
 *
 * Every replaced bundle is rebuilt from its pristine original (kept in [BackupStore]) plus the
 * objects each version in use changes. No two are for the same part, so their order decides
 * nothing. When the game updates a bundle, the new file becomes the original and the versions are
 * laid over it again, keeping what the update added.
 */
class ApplyEngine(
    private val library: ModLibrary,
    private val backups: BackupStore,
    private val applied: AppliedStore,
    private val log: OperationLog,
    codecProvider: () -> TextureCodec = { TextureCodec() },
    private val qualityProvider: suspend () -> ArtworkQuality = { ArtworkQuality() },
    /** What identifies the enlarged pages wanted now: the model and its settings. */
    private val hdModel: () -> String = { "" },
    private val freeSpace: (String) -> Long = { java.io.File(it).usableSpace },
    private val texts: Texts,
) {
    internal val codec by lazy(codecProvider)
    private val LibraryMod.file: ModFile get() = info.file

    /** The parts to take from a version's file; null when the file is taken for everything it changes. */
    private val LibraryMod.only: Set<String>? get() = info.parts.toSet().takeIf { info.cut }

    /** @param saved whether a copy is in the backups already; one that is not is stored before the file is replaced. */
    private class Original(val bytes: ByteArray, val md5: String, val location: OriginalLocation, val saved: Boolean)

    private fun desiredLayers(chosen: List<LibraryMod>, version: String, selected: Set<String>? = null): Map<String, List<LibraryMod>> {
        val desired = linkedMapOf<String, MutableList<LibraryMod>>()
        for (mod in chosen) {
            val key = mod.file.logical?.lowercase() ?: continue
            if (selected != null && key !in selected) continue
            if (mod.info.changesNothing && !needsComparison(mod.file, version)) continue
            desired.getOrPut(key) { ArrayList() } += mod
        }
        return desired
    }

    suspend fun sync(
        session: GameSession,
        chosen: List<LibraryMod>,
        force: Set<String> = emptySet(),
        progress: Progress = Progress { _, _, _ -> },
        targets: Set<String>? = null,
        quality: Map<String, Boolean> = emptyMap(),
        clearQuality: Boolean = false,
        stopRequested: () -> Boolean = { false },
        repair: Boolean = false,
    ): SyncReport = withContext(Dispatchers.IO) {
        val server = session.server
        val fs = session.fs
        val state = applied.load(server)
        val policy = qualityProvider()
        val managed = state.artwork.toMutableSet()
        if (clearQuality) managed.clear() else state.bundles.filterValues { it.enhancedPages > 0 && !it.oldHd }.keys.forEach { managed += it }
        // A client/resource update needs a full reconciliation. Ordinary switches only touch
        // their own files, including every version in use that shares any of those files.
        // A one-bundle quality action must not reapply unrelated MODs, even if a
        // client update is pending. Leave the global version stamp for a full sync.
        val scopedQuality = quality.isNotEmpty()
        val selected = if (scopedQuality) quality.keys else targets?.map { it.lowercase() }?.toSet()?.takeIf {
            state.versionId == session.index.versionId &&
                (session.installed == null || state.apkVersionCode == session.installed.versionCode)
        }
        val records = state.bundles.toMutableMap()
        val returned = state.returned.toMutableMap()
        val desired = desiredLayers(chosen, session.index.versionId, selected)
        if (repair) progress.update(texts.get(R.string.op_check_mods), 0, 0)
        val modDigests = library.mods.value.flatMap { listOfNotNull(it.file.md5, it.info.from?.md5) }.filter { it.isNotEmpty() }.toSet()
        // Ownership can identify interrupted writes, but an in-place game update keeps the old owner.
        val gameUid = runCatching { fs.stat(session.paths.bundles)?.owner }.getOrNull()?.takeIf { it >= 0 }
        val strangers = if (gameUid == null) emptyMap() else runCatching { strangers(session, gameUid, selected) }.getOrDefault(emptyMap())
        returned.keys.retainAll { key -> (selected != null && key !in selected) || strangers[key]?.modified == returned[key] }
        val saved by lazy { backups.entries(server).filter { it.versionId == session.index.versionId }.groupBy { it.logical.lowercase() } }

        val written = ArrayList<String>()
        val restored = ArrayList<String>()
        val skipped = ArrayList<String>()
        val errors = ArrayList<String>()
        val rejected = hashSetOf<String>()
        val hdWaiting = linkedSetOf<String>()
        var hdLeftOut = 0
        var unchanged = 0
        val listChanges = HashMap<String, Pair<String, Long>>()

        // A stranger no record and no mod accounts for is left from a run that was cut short.
        val leftovers = strangers.keys.filter { it !in records && it !in desired && it !in returned }
        // A file the game can crash on does not wait behind hundreds of others.
        val candidates = (records.keys + desired.keys + leftovers + quality.keys).filter { selected == null || it in selected }
            .sortedBy { records[it]?.wholeNodes != false }
        fun wantsEnhancement(key: String, layers: List<LibraryMod>) = !clearQuality && policy.permits(key) &&
            (ArtworkQuality.supports(key) || layers.isNotEmpty() && ArtworkQuality.supportsMod(key)) &&
            layers.all { it.file.kind == FileKind.BUNDLE } &&
            (quality[key] ?: (key in managed || layers.isNotEmpty()))

        /** Puts a finished file on record before the next one is touched. */
        fun note(key: String) = applied.note(server, key, records[key], returned[key], key in managed)

        /** In effect as it is. Its old pages go when [untidy] has its turn, not in the middle of something else. */
        fun clearedLater(key: String, record: AppliedBundle) = record.oldHd && !clearQuality && key !in quality

        fun matches(key: String, record: AppliedBundle, layers: List<LibraryMod>, hd: Boolean, excluded: Set<String>) =
            (layers.isNotEmpty() || hd || clearedLater(key, record)) && key !in force && record.layers == layers.map { it.layerKey } &&
                record.matchesSpineVersion() && record.wholeNodes != false && layers.all { record.matchesPreloads(it) } && (record.matchesQuality(hd, excluded) || clearedLater(key, record)) &&
                layers.none { needsComparison(it.file, session.index.versionId) }

        fun keepUnchanged(key: String, record: AppliedBundle) {
            listChanges[key] = record.outputMd5 to record.outputSize
            if (record.hdWaiting > 0 && policy.permits(key)) hdWaiting += key
            unchanged++
        }

        // Inspect every managed file, but only count actual repair candidates.
        // Keep correct entries in the checklist, including HD-only originals.
        val keys = if (!repair) candidates else buildList {
            for (batch in candidates.asSequence().chunked(128)) {
                coroutineContext.ensureActive()
                val probes = batch.mapNotNull { key ->
                    val record = records[key] ?: return@mapNotNull null
                    val layers = desired[key].orEmpty()
                    val hd = wantsEnhancement(key, layers)
                    if (!matches(key, record, layers, hd, if (hd) policy.excluded(key) else emptySet())) return@mapNotNull null
                    probe(session, key, record)
                }
                // A failed probe is retried on the normal per-file path. Never
                // use a batched observation to decide what to overwrite.
                val intact = try { intactKeys(fs, probes) } catch (_: IOException) { emptySet() }
                for (key in batch) {
                    if (key in intact) keepUnchanged(key, records.getValue(key)) else add(key)
                }
            }
        }
        /** Has the system read the files of the next bundle while this one is built. Nothing is kept here. */
        fun readAhead(key: String): Job? {
            val info = session.index.resolve(key) ?: return null
            val record = records[key]
            val files = desired[key].orEmpty().map { library.fileOf(it.info) } +
                listOfNotNull(record?.takeIf { it.originalLocation == OriginalLocation.DOWNLOADED }?.let { backups.fileOf(server, it.originalMd5) })
            return launch {
                runCatching {
                    val buffer = ByteArray(256 * 1024)
                    fun drain(input: java.io.InputStream) { while (isActive && input.read(buffer) > 0) Unit }
                    for (file in files) if (file.isFile) file.inputStream().use(::drain)
                    val path = session.paths.bundle(info.stored)
                    if (record == null && fs.exists(path)) fs.read(path, ::drain)
                }
            }
        }
        var ahead: Job? = null
        try {
            for ((i, key) in keys.withIndex()) {
                coroutineContext.ensureActive()
                if (stopRequested()) {
                    skipped += texts.get(R.string.stopped)
                    // What was not reached keeps what it has, and so do the choices made for it.
                    rejected += keys.subList(i, keys.size)
                    break
                }
                ahead?.cancel()
                ahead = keys.getOrNull(i + 1)?.let(::readAhead)
                val layers = desired[key].orEmpty()
                val record = records[key]
                val enhance = wantsEnhancement(key, layers)
                val excluded = if (enhance) policy.excluded(key) else emptySet()
                val display = record?.logical ?: layers.firstOrNull()?.file?.logical ?: key
                progress.update(display, i, keys.size)
                val info = session.index.resolve(key)
                var originalSize: Int? = null
                fun context() = buildString {
                    append(session.server.packageName).append(" · ").append(session.index.versionId)
                    if (info != null) append("\n").append(session.paths.bundle(info.stored))
                    for (layer in layers) append("\n").append(library.describe(layer.info))
                    if (layers.isEmpty() && record != null) append("\n").append(record.layers.joinToString())
                    originalSize?.let { append("\noriginalBytes=$it · modBytes=${layers.sumOf { layer -> layer.file.size }}") }
                }
                if (info == null) {
                    if (layers.isNotEmpty() || enhance) {
                        rejected += key
                        skipped += texts.get(R.string.sync_missing_in_game, display)
                        log.warn("${skipped.last()}\n${context()}", "Apply")
                    }
                    continue
                }
                if (info.pendingDownload) {
                    rejected += key
                    skipped += texts.get(R.string.sync_pending_update, display)
                    log.warn("${skipped.last()}\n${context()}", "Apply")
                    continue
                }
                try {
                    val path = session.paths.bundle(info.stored)
                    val intact = record != null && isIntact(fs, path, info, record)
                    if (record != null && record.physical != info.stored) removeOrphan(fs, session.paths, record)

                    // Not the game's own file, and not an original this app put back there.
                    val foreign = strangers[key]?.path == path && key !in returned

                    if (layers.isEmpty() && !enhance && !(record != null && intact && matches(key, record, layers, false, excluded))) {
                        if (record != null && intact) {
                            restore(session, info, record, listChanges, returned)
                            restored += display
                        } else if (record != null && !record.sameRevision(info) && fs.md5(path) == record.outputMd5) {
                            // Both lists can advance before the download replaces our output.
                            // Keep its record and backup until the new original is available.
                            throw IOException(texts.get(R.string.sync_pending_update, info.logical))
                        } else if (record == null && foreign) {
                            // Left over. With its original in the backups or the APK it is put back; without, it is not this app's to judge.
                            interruptedOriginal(session, info, saved)?.let { original ->
                                if (fs.md5(path) == original.md5) {
                                    strangers[key]?.let { returned[key] = it.modified }
                                } else if (original.location == OriginalLocation.APK) {
                                    // The game goes back to the file in its APK once this one is gone. A copy in the backups tells
                                    // that this app replaced the file; nothing does here, so it goes only when everything is taken back.
                                    if (clearQuality) {
                                        if (!fs.delete(path)) throw IOException(texts.get(R.string.sync_failed_log, info.logical))
                                        listChanges[key] = original.md5 to original.bytes.size.toLong()
                                        restored += display
                                    }
                                } else {
                                    putBack(session, info, original.bytes, original.md5, listChanges, returned)
                                    restored += display
                                }
                            }
                        }
                        records.remove(key)
                        note(key)
                        continue
                    }
                    if (record != null && intact && matches(key, record, layers, enhance, excluded)) {
                        keepUnchanged(key, record)
                        continue
                    }

                    val original = when {
                        record != null && intact -> pristine(session, info, record)
                        else -> currentOriginal(session, info, path, modDigests, foreign, record, saved)
                    }
                    if (original == null) {
                        rejected += key
                        skipped += texts.get(R.string.sync_replaced_by_other, display)
                        log.warn("${skipped.last()}\n${context()}", "Apply")
                        continue
                    }
                    originalSize = original.bytes.size
                    // A newly imported copy of an unchanged game file must not become
                    // a request to enhance the original merely because HD is on by default.
                    if ((!enhance || key !in quality && key !in managed) && layers.none { it.info.cut } &&
                        layers.all { it.file.md5.equals(original.md5, ignoreCase = true) }) {
                        // The mod is the game's own file, byte for byte: nothing to lay over it, now or after an update.
                        if (record != null && intact) restore(session, info, record, listChanges, returned)
                        records.remove(key)
                        note(key)
                        log.info("Skipped identical · $display\n${context()}", "Apply")
                        learnDeltas(layers, layers.associate { it.id to emptySet<Long>() }, session.index.versionId)
                        unchanged++
                        continue
                    }
                    var built = bundleWorkLock.withLock { build(session, original.bytes, layers, enhance, excluded) }
                    val backup = if (original.saved) 0 else original.bytes.size
                    val free = freeSpace(session.paths.storageRoot)
                    var waiting = built.waiting
                    if (built.enhanced > 0 && free in 1 until built.output!!.size.toLong() + backup + HD_RESERVE) {
                        // Enlarged pages are the first thing to do without. The Mod itself always goes in.
                        waiting += built.enhanced
                        built = bundleWorkLock.withLock { build(session, original.bytes, layers, enhance = false) }
                        hdLeftOut++
                    }
                    if (waiting > 0) hdWaiting += key
                    val output = built.output
                    if (output == null) {
                        // The mods change nothing here; make sure the original is in place.
                        if (record != null && intact) restore(session, info, record, listChanges, returned)
                        records.remove(key)
                        note(key)
                        log.info("No changed objects · $display\n${context()}", "Apply")
                        learnDeltas(layers, built.deltas, session.index.versionId)
                        unchanged++
                        continue
                    }
                    val needed = output.size.toLong() + backup + WRITE_RESERVE
                    if (free in 1 until needed) throw IOException(texts.get(R.string.hd_no_space, formatBytes(needed - free)))
                    val outMd5 = Hashes.hex(output.digest(MessageDigest.getInstance("MD5")))
                    // The original is kept before the file that holds it is replaced.
                    if (!original.saved && original.location == OriginalLocation.DOWNLOADED) {
                        backups.save(server, info.logical, info.stored, session.index.versionId, original.bytes, original.md5, info.revision)
                    }
                    fs.writeAtomic(path, output::writeTo)
                    returned.remove(key)
                    // From here the file is replaced, so nothing may come between the write and its record.
                    val stat = runCatching { fs.stat(path) }.getOrNull()
                    records[key] = AppliedBundle(
                        logical = info.logical,
                        physical = info.stored,
                        originalMd5 = original.md5,
                        originalSize = original.bytes.size.toLong(),
                        originalLocation = original.location,
                        outputMd5 = outMd5,
                        outputSize = output.size.toLong(),
                        outputModified = stat?.modified ?: 0,
                        layers = layers.map { it.layerKey },
                        versionId = session.index.versionId,
                        appliedAt = System.currentTimeMillis(),
                        warnings = built.warnings,
                        enhancedPages = built.enhanced,
                        enhancementVersion = if (enhance) HD_VERSION else 0,
                        hdModel = if (enhance) hdModel() else null,
                        hdWaiting = waiting,
                        excludedParts = excluded,
                        revision = info.revision,
                        gameSpineVersion = true,
                        preloadAdditions = true,
                        wholeNodes = true,
                        plainTextures = true,
                        wholeLevels = true,
                    )
                    if (built.enhanced > 0) managed += key
                    note(key)
                    listChanges[info.logical.lowercase()] = outMd5 to output.size.toLong()
                    written += display
                    log.info("${texts.get(R.string.logs_written)} · $display\n${context()}" +
                        "\noriginalMd5=${original.md5} · revision=${info.revision} · saved=${original.saved}" +
                        "\nobjects=${built.types} · hdRequested=$enhance · enhancedPages=${built.enhanced} · hdWaiting=$waiting" +
                        "\n${output.size} bytes · $outMd5", "Apply")
                    if (built.warnings.isNotEmpty()) log.warn("$display\n${context()}\n${built.warnings.joinToString("\n")}", "Apply")
                    learnDeltas(layers, built.deltas, session.index.versionId)
                } catch (e: Throwable) {
                    // Running out of memory on one large bundle is that bundle's failure, not the end of the run.
                    if (e is CancellationException) throw e
                    rejected += key
                    log.error(texts.get(R.string.sync_failed_log, display) + "\n" + context(), e, "Apply")
                    val reason = if (e is OutOfMemoryError) texts.get(R.string.sync_bundle_memory) else texts.reason(e)
                    errors += texts.get(R.string.sync_item_detail, display, reason)
                    // What is still there can end the game. Its own file is better than that while the version cannot be used.
                    if (record?.wholeNodes == false) try {
                        if (isIntact(fs, session.paths.bundle(info.stored), info, record)) {
                            restore(session, info, record, listChanges, returned)
                            restored += display
                            records.remove(key)
                            note(key)
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        log.error(texts.get(R.string.sync_failed_log, display), e, "Restore")
                    }
                }
            }
        } finally {
            ahead?.cancel()
            // Whatever stops the run, what it wrote goes on record: a replaced file without a record
            // would be taken for the game's own the next time, and backed up as the original.
            if (hdLeftOut > 0) skipped += texts.get(R.string.hd_left_out, hdLeftOut)
            progress.update(texts.get(R.string.sync_step_check_lists), keys.size, keys.size)
            runCatching { CheckLists.patch(fs, session.paths, listChanges, session.index) }
                .onFailure { errors += texts.get(R.string.sync_item_detail, texts.get(R.string.sync_check_lists), it.message ?: ""); log.error(texts.get(R.string.sync_check_lists_failed), it) }
            applied.save(
                server,
                state.copy(
                    server = server.packageName,
                    versionId = if (scopedQuality) state.versionId else session.index.versionId,
                    apkVersionCode = if (scopedQuality) state.apkVersionCode else session.installed?.versionCode ?: state.apkVersionCode,
                    bundles = records,
                    checkedAt = System.currentTimeMillis(),
                    returned = returned,
                    qualityPaths = managed,
                    qualityVersion = HD_VERSION,
                ),
            )
        }
        SyncReport(written, restored, unchanged, skipped, errors, selected, rejected, hdWaiting)
    }

    private fun AppliedBundle.matchesSpineVersion() =
        gameSpineVersion || layers.isEmpty() || ContentTypes.classify(logical) != ContentTypes.DYNAMIC

    private fun AppliedBundle.matchesPreloads(mod: LibraryMod) = preloadAdditions || mod.info.cut ||
        mod.file.kind != FileKind.BUNDLE || mod.file.textureOnly || mod.file.added == 0 ||
        mod.file.platform == 5 || mod.file.platform == 19

    /** Pages that are not ready yet are no reason to touch a file: it is in effect without them. */
    private fun AppliedBundle.matchesQuality(enabled: Boolean, excluded: Set<String>) =
        if (enabled) enhancementVersion == HD_VERSION && excludedParts == excluded else enhancedPages == 0

    /** Written with another model, or before all of its pages were ready. */
    private fun AppliedBundle.wantsNewPages() = enhancementVersion == HD_VERSION && (hdModel != hdModel() || hdWaiting > 0)

    /**
     * Files that work but should be written again: with enlarged pages nobody asked for, made without a model by an
     * older version or left when enlarging was switched off, with enlarged pages the game may not show, and with
     * textures drawn out of place. Must not run beside an operation that writes game files; what was looked at goes on record.
     */
    suspend fun untidy(server: GameServer, chosen: List<LibraryMod>): Set<String> = withContext(Dispatchers.IO) {
        val policy = qualityProvider()
        val state = applied.load(server)
        val large = state.bundles.filter { (key, record) -> record.oldHd || record.cutLevels || record.enhancedPages > 0 && !policy.permits(key) }.keys
        val byLayer = chosen.associateBy { it.layerKey }
        val verdicts = survey(state.bundles.entries.filter { (key, record) -> record.plainTextures == null && key !in large }, ::AstcFiles) { files, _, record ->
            val layers = record.layers.map { byLayer[it] ?: return@survey null }
            layers.none { it.file.kind == FileKind.BUNDLE && it.file.platform == 13 && !it.file.textureOnly && files.found(library.fileOf(it.info)) }
        }
        if (verdicts.isNotEmpty()) applied.save(server, state.copy(bundles = state.bundles.mapValues { (key, record) ->
            verdicts[key]?.let { record.copy(plainTextures = it) } ?: record
        }))
        large + state.bundles.filter { (key, record) -> (verdicts[key] ?: record.plainTextures) == false }.keys
    }

    /** Looks at many records on several threads, each with a [tool] of its own. Without an entry for what could not be told. */
    private suspend fun <T> survey(
        records: List<Map.Entry<String, AppliedBundle>>, tool: () -> T, look: (T, String, AppliedBundle) -> Boolean?,
    ): Map<String, Boolean> = kotlinx.coroutines.coroutineScope {
        val found = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        val next = java.util.concurrent.atomic.AtomicInteger()
        if (records.isNotEmpty()) repeat(Runtime.getRuntime().availableProcessors().coerceIn(2, 6)) {
            launch {
                val own = tool()
                while (true) {
                    val (key, record) = records.getOrNull(next.getAndIncrement()) ?: break
                    ensureActive()
                    runCatching { look(own, key, record) }.getOrNull()?.let { found[key] = it }
                }
            }
        }
        found
    }

    /** Whether building [key] again would put more enlarged pages in it, with [missing] of them still not there. */
    fun hdGain(session: GameSession, key: String, missing: Int): Boolean {
        val record = applied.load(session.server).bundles[key] ?: return true
        return record.enhancementVersion < HD_VERSION || record.hdModel != hdModel() || missing < record.hdWaiting
    }

    /** Files whose enlarged pages are to be computed or put in place: with [used] those a version is laid over, without the game's own. */
    fun hdOutdated(session: GameSession, used: Boolean = true): List<String> =
        applied.load(session.server).bundles.filterValues { it.layers.isNotEmpty() == used && it.wantsNewPages() }.keys.toList()

    /**
     * The pages of [key] that are still to be enlarged, as the file would be built from [chosen] now; empty when
     * all are ready, null when the file is not one to enlarge.
     */
    suspend fun hdJobs(session: GameSession, chosen: List<LibraryMod>, key: String, ready: HdPages): List<HdJob>? = withContext(Dispatchers.IO) {
        val info = session.index.resolve(key)?.takeUnless { it.pendingDownload } ?: return@withContext null
        val policy = qualityProvider()
        val layers = desiredLayers(chosen, session.index.versionId, setOf(key))[key].orEmpty()
        if (!policy.permits(key) || !ArtworkQuality.scalable(key) || layers.any { it.file.kind != FileKind.BUNDLE }) return@withContext null
        val original = pristineOriginal(session, info) ?: return@withContext null
        if (!BundleFile.isUnityFs(original)) return@withContext null
        val base = readForApply { BundleFile.read(original) }
        if (base.serializedNodes.size != 1) return@withContext null
        BundleMerger.waitingPages(base, mergeLayers(session, layers), codec.with(ready), policy.excluded(key))
    }

    /** Compares the game with what this app last wrote. */
    suspend fun check(
        session: GameSession, chosen: List<LibraryMod>, targets: Set<String>? = null,
        previous: UpdateReport? = null, progress: Progress? = null,
    ): UpdateReport = withContext(Dispatchers.IO) {
        val state = applied.load(session.server)
        val policy = qualityProvider()
        val selected = targets?.map { it.lowercase() }?.toSet()?.takeIf {
            previous != null && previous.newVersion == session.index.versionId &&
                previous.checkedServer == session.server.packageName && previous.checkedApkVersion == session.installed?.versionCode
        }
        val overwritten = if (selected == null) ArrayList() else ArrayList(previous!!.overwritten.filter { it.lowercase() !in selected })
        val missing = if (selected == null) ArrayList() else ArrayList(previous!!.missing.filter { it.lowercase() !in selected })
        val desired = desiredLayers(chosen, session.index.versionId)
        val selectionChanges = ArrayList<String>()
        val total = state.bundles.size
        var done = 0
        for (batch in state.bundles.entries.asSequence().chunked(128)) {
            coroutineContext.ensureActive()
            val probes = ArrayList<Probe>()
            for ((key, record) in batch) {
                val info = session.index.resolve(key)
                // A removed layer matters even if every remaining version is present.
                if (info != null && record.layers.isNotEmpty() && record.layers != desired[key].orEmpty().map { it.layerKey }) {
                    selectionChanges += key
                }
                if (selected != null && key !in selected) continue
                if (progress != null && done++ % 16 == 0) progress.update(record.logical, done - 1, total)
                if (info == null) missing += record.logical
                else probes += Probe(key, record, info, session.paths.bundle(info.stored))
            }
            val intact = intactKeys(session.fs, probes)
            for (probe in probes) if (probe.key !in intact) overwritten += probe.record.logical
        }
        if (total > 0) progress?.update(state.bundles.values.last().logical, total, total)
        val overwrittenKeys = overwritten.toHashSet()
        val affected = chosen.filter { mod ->
            val logical = mod.file.logical?.lowercase() ?: return@filter false
            if (mod.info.changesNothing) return@filter false
            val record = state.bundles[logical]
            val wantsHd = mod.file.kind == FileKind.BUNDLE && ArtworkQuality.supportsMod(logical) && policy.permits(logical)
            session.index.resolve(logical) != null &&
                (record == null || record.logical in overwrittenKeys || mod.layerKey !in record.layers ||
                    !record.matchesSpineVersion() || record.wholeNodes == false || !record.matchesPreloads(mod) ||
                    !record.oldHd && !record.matchesQuality(wantsHd, policy.excluded(logical)))
        }.map { it.id }
        val absent = chosen.filter { mod -> mod.file.logical?.let { session.index.resolve(it) == null } == true }.map { it.id }
        UpdateReport(
            state.versionId,
            session.index.versionId,
            state.apkVersionCode != 0L && session.installed != null && session.installed.versionCode != state.apkVersionCode,
            overwritten,
            affected,
            missing,
            absent,
            session.server.packageName,
            session.installed?.versionCode,
            selectionChanges,
        ).withCrashing(state, chosen)
    }

    /** Adds the versions of [chosen] in files the game can crash on. */
    private fun UpdateReport.withCrashing(state: AppliedState, chosen: List<LibraryMod>): UpdateReport {
        val found = chosen.filter { mod ->
            state.bundles[mod.file.logical?.lowercase()]?.let { it.wholeNodes == false && mod.layerKey in it.layers } == true
        }
        return copy(crashing = found.map { it.id }, crashingFiles = found.distinctBy { it.file.logical?.lowercase() }.size)
    }

    /**
     * Finds the files an older version of this app mixed two versions of a prefab in. It works from the mods and the
     * originals this app keeps, so it needs no access to the game and can be told the moment the app is opened. What
     * is found goes on record, and no file is looked at twice.
     *
     * Must not run beside an operation that writes game files. [found] is given the versions known so far.
     *
     * @param apk the client's package, for originals that only come with it.
     */
    suspend fun findCrashing(server: GameServer, apk: String?, chosen: List<LibraryMod>, found: (UpdateReport) -> Unit): Unit = withContext(Dispatchers.IO) {
        val state = applied.load(server)
        fun report(bundles: Map<String, AppliedBundle>) {
            val report = UpdateReport(state.versionId, state.versionId, false, emptyList(), emptyList(), emptyList()).withCrashing(state.copy(bundles = bundles), chosen)
            if (report.crashing.isNotEmpty()) found(report.copy(affectedMods = report.crashing))
        }
        report(state.bundles)
        val byLayer = chosen.associateBy { it.layerKey }
        // What has the most nodes first: a finding is told at once, and what has none can wait.
        val open = state.bundles.entries.filter { it.value.wholeNodes == null && it.value.layers.isNotEmpty() }.sortedBy {
            when (ContentTypes.classify(it.key)) {
                ContentTypes.DYNAMIC -> 0
                ContentTypes.ORIGINAL, ContentTypes.SKIN, ContentTypes.CHIBI -> 1
                ContentTypes.STORY, ContentTypes.CG, ContentTypes.VOICE, ContentTypes.MUSIC, ContentTypes.SOUND -> 3
                else -> 2
            }
        }
        if (open.isEmpty()) return@withContext
        val started = System.nanoTime()
        val mixedNow = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val results = survey(open, ::NodeLeftovers) { tables, key, record ->
            // A version that is gone shows as a changed selection, and the file is built again for that.
            val layers = record.layers.map { byLayer[it] ?: return@survey null }
            val bundles = layers.filter { it.file.kind == FileKind.BUNDLE && it.file.platform == 13 && !it.file.textureOnly }
            if (bundles.isEmpty()) return@survey true
            val copy = backups.fileOf(server, record.originalMd5).takeIf { it.isFile }
            val original = if (copy != null) tables.original(copy) else
                tables.original(apk?.let { OriginalSource.shipped(it, GamePaths(server), record.physical) } ?: return@survey null)
            val mixed = original != null && bundles.any { tables.found(original, library.fileOf(it.info), it.only, it.file.delta) }
            if (mixed) synchronized(mixedNow) {
                mixedNow += key
                report(state.bundles + mixedNow.associateWith { state.bundles.getValue(it).copy(wholeNodes = false) })
            }
            !mixed
        }
        if (results.isEmpty()) return@withContext
        applied.save(server, state.copy(bundles = state.bundles.mapValues { (key, record) -> results[key]?.let { record.copy(wholeNodes = it) } ?: record }))
        val mixed = results.filterValues { !it }.keys
        val summary = "Prefab nodes · ${results.size}/${open.size} files · ${(System.nanoTime() - started) / 1_000_000} ms · mixed ${mixed.size}"
        if (mixed.isEmpty()) log.info(summary, "Check") else log.warn("$summary\n${mixed.sorted().joinToString("\n")}", "Check")
    }


    /** Restore current originals and keep records of any files we could not restore. */
    suspend fun restoreAll(session: GameSession, progress: Progress = Progress { _, _, _ -> }): SyncReport =
        sync(session, emptyList(), emptySet(), progress, clearQuality = true)

    fun appliedState(server: GameServer): AppliedState = applied.load(server)

    /**
     * Rewrites the layers in the record of every replaced file, for every client: [transform] is
     * given the file's path and its layers, and returns their new names, or null for a record that
     * stays as it is. The game files are not touched, so the new names must stand for the same result.
     */
    fun rewriteLayers(transform: (String, List<String>) -> List<String>?) {
        for (server in GameServer.entries) {
            val state = applied.load(server)
            var changed = false
            val bundles = state.bundles.mapValues { (key, bundle) ->
                val layers = transform(key, bundle.layers)?.takeIf { it != bundle.layers } ?: return@mapValues bundle
                changed = true
                bundle.copy(layers = layers)
            }
            if (changed) applied.save(server, state.copy(bundles = bundles))
        }
    }

    /**
     * The unmodified game file for [info], for measuring what a mod changes: the backup when this
     * app has replaced the file, otherwise the current file unless it is itself a mod.
     */
    fun pristineOriginal(session: GameSession, info: AbInfo, preview: Boolean = false): ByteArray? {
        if (info.pendingDownload) return null
        val record = applied.load(session.server).bundles[info.logical.lowercase()]
        val path = session.paths.bundle(info.stored)
        if (record != null && runCatching { isIntact(session.fs, path, info, record) }.getOrDefault(false)) {
            return runCatching { pristine(session, info, record).bytes }.getOrNull()
        }
        val bytes = session.originals.read(info) ?: return null
        if (preview && record == null) return bytes
        val md5 = Hashes.md5(bytes)
        if (md5 == record?.outputMd5) return null
        if (!preview && library.mods.value.any { it.file.md5 == md5 || it.info.from?.md5 == md5 }) return null
        if (info.md5.isNotEmpty() && !info.lists(md5)) {
            // The game may keep a differently packed copy of the same content
            // (e.g. Logos). Never treat a helper/replacement file as the baseline.
            if (record != null || info.sameRevisionSize != bytes.size.toLong()) return null
            val owner = session.fs.stat(session.paths.bundles)?.owner ?: return null
            val stored = session.fs.stat(path) ?: return null
            if (owner < 0 || stored.owner != owner || stored.size != info.sameRevisionSize) return null
            val bundle = runCatching { org.qaqrevival.amr.unity.merge.BundleParts.inspect(bytes) }.getOrNull()
            if (bundle?.name != info.logical.lowercase()) return null
        }
        return bytes
    }

    /** The applied layers own the marks, not the bundle or its HD output. Use
     * stored object deltas for the current revision. Older whole-file imports
     * must be checked against today's pristine file without enabling new edits. */
    internal fun visibleEdits(session: GameSession, info: AbInfo, record: AppliedBundle): Set<Long> {
        if (record.layers.isEmpty() || record.versionId != session.index.versionId) return emptySet()
        val layers = record.layers.mapNotNull { key ->
            library.get(key.substringBefore(':'))?.takeIf { it.inUse && it.layerKey == key }
        }
        if (layers.isEmpty() || !isIntact(session.fs, session.paths.bundle(info.stored), info, record)) return emptySet()
        val base by lazy { BundleFile.read(pristine(session, info, record).bytes) }
        return buildSet {
            for (layer in layers) {
                val file = layer.file
                val saved = file.delta
                if (saved != null && file.deltaVersion == session.index.versionId && !needsComparison(file, session.index.versionId)) {
                    addAll(saved)
                } else if (file.kind == FileKind.BUNDLE) {
                    val mod = BundleFile.read(library.fileOf(layer.info))
                    val diff = BundleMerger.delta(base, mod, codec)
                    if (diff.matchedFile) addAll(if (saved == null) diff.delta else diff.delta.intersect(saved.toSet()))
                }
            }
        }
    }

    /** Read-only A/B preview. Reuse the real merge order, never substitute a stale
     * backup or omit a version in use when comparing with the installed output. */
    internal fun beforeEnhancement(session: GameSession, info: AbInfo): ByteArray? {
        val key = info.logical.lowercase()
        val record = applied.load(session.server).bundles[key] ?: return null
        if (record.enhancedPages == 0 || !isIntact(session.fs, session.paths.bundle(info.stored), info, record)) return null
        val layers = library.chosen().filter { it.file.logical?.lowercase() == key && !it.info.changesNothing }
        if (layers.map { it.layerKey } != record.layers) return null
        val pristine = pristine(session, info, record).bytes
        return if (layers.isEmpty()) pristine else build(session, pristine, layers, enhance = false).output?.toByteArray() ?: pristine
    }

    private fun AppliedBundle.sameRevision(info: AbInfo): Boolean {
        if (originalSize > 0 && info.size == originalSize && info.md5.equals(originalMd5, true)) return true
        if (revision != null && info.revision != null) return revision == info.revision
        // Older records have no content hash. A new checklist can precede the actual download.
        return info.md5.isEmpty() || info.lists(outputMd5) || info.lists(originalMd5)
    }

    private class Probe(val key: String, val record: AppliedBundle, val info: AbInfo, val path: String)

    private fun probe(session: GameSession, key: String, record: AppliedBundle): Probe? =
        session.index.resolve(key)?.let { Probe(key, record, it, session.paths.bundle(it.stored)) }

    private fun AppliedBundle.canProbe(info: AbInfo) = physical == info.stored && !info.pendingDownload && sameRevision(info)

    private fun intactKeys(fs: GameFs, probes: List<Probe>): Set<String> {
        val current = probes.filter { it.record.canProbe(it.info) }
        if (current.isEmpty()) return emptySet()
        val stats = fs.statMany(current.map { it.path })
        return buildSet {
            for ((i, file) in current.withIndex()) {
                val stat = stats[i] ?: continue
                if (matchesOutput(fs, file.path, file.info, file.record, stat)) add(file.key)
            }
        }
    }

    private fun isIntact(fs: GameFs, path: String, info: AbInfo, record: AppliedBundle): Boolean {
        if (!record.canProbe(info)) return false
        return matchesOutput(fs, path, info, record, fs.stat(path) ?: return false)
    }

    private fun matchesOutput(fs: GameFs, path: String, info: AbInfo, record: AppliedBundle, stat: RemoteEntry): Boolean {
        if (stat.size != record.outputSize) return false
        if (record.outputModified != 0L && stat.modified == record.outputModified && info.md5.equals(record.outputMd5, true)) return true
        return fs.md5(path) == record.outputMd5
    }

    private fun removeOrphan(fs: GameFs, paths: GamePaths, record: AppliedBundle) {
        val old = paths.bundle(record.physical)
        runCatching { if (fs.md5(old) == record.outputMd5) fs.delete(old) }
    }

    private fun pristine(session: GameSession, info: AbInfo, record: AppliedBundle): Original {
        backups.read(session.server, record.originalMd5)?.let { return Original(it, record.originalMd5, record.originalLocation, saved = true) }
        if (record.originalLocation == OriginalLocation.APK) {
            session.originals.readFromApk(info.name)?.let { bytes ->
                val md5 = Hashes.md5(bytes)
                if (md5 == record.originalMd5) return Original(bytes, md5, OriginalLocation.APK, saved = true)
            }
        }
        throw IOException(texts.get(R.string.sync_backup_missing))
    }

    /**
     * Bundles in the game's folder that the game does not own, by logical path, each under the
     * name it is stored by. Half-written files of a run that was cut short are cleared away.
     */
    private fun strangers(session: GameSession, gameUid: Int, targets: Set<String>? = null): Map<String, RemoteEntry> {
        val root = session.paths.bundles
        val found = HashMap<String, RemoteEntry>()
        val candidates = if (targets == null) session.fs.strangers(root, gameUid) else {
            val paths = targets.mapNotNull { key -> session.index.resolve(key)?.let { session.paths.bundle(it.stored) } }
            session.fs.statMany(paths).filterNotNull().filter { it.owner >= 0 && it.owner != gameUid }
        }
        for (entry in candidates) {
            if (entry.name.startsWith(".") && (entry.name.endsWith(".amr-tmp") || entry.name.endsWith(".amr-copy"))) {
                runCatching { session.fs.delete(entry.path) }
                continue
            }
            if (!entry.name.endsWith(".ab", ignoreCase = true)) continue
            val key = LogicalPath.of(entry.path.removePrefix(root).trimStart('/')).lowercase()
            val info = session.index.resolve(key) ?: continue
            if (session.paths.bundle(info.stored) == entry.path) found[key] = entry
        }
        return found
    }

    /** Only a missing record can be an interrupted write. Never fall back to a superseded record. */
    private fun interruptedOriginal(session: GameSession, info: AbInfo, saved: Map<String, List<BackupEntry>>): Original? {
        val entry = saved[info.logical.lowercase()]?.filter { it.revision == null || it.revision == info.revision }
            ?.maxByOrNull { it.savedAt }
        if (entry != null) backups.read(session.server, entry.md5)?.let { return Original(it, entry.md5, OriginalLocation.DOWNLOADED, saved = true) }
        // A file only the APK has is never backed up: the APK is its backup.
        val shipped = session.originals.readFromApk(info.name) ?: return null
        val md5 = Hashes.md5(shipped)
        return if (info.lists(md5)) Original(shipped, md5, OriginalLocation.APK, saved = true) else null
    }

    /**
     * The game's own copy of [info] as it stands on disk, or null when what is there is not the game's.
     *
     * @param foreign the file belongs to someone other than the game: this app's helper wrote it, or another tool.
     */
    private fun currentOriginal(
        session: GameSession,
        info: AbInfo,
        path: String,
        modDigests: Set<String>,
        foreign: Boolean,
        record: AppliedBundle?,
        saved: Map<String, List<BackupEntry>>,
    ): Original? {
        fun verifyUpdate(md5: String) {
            if (record != null && (md5 == record.outputMd5 || !record.sameRevision(info) && !info.lists(md5))) {
                throw IOException(texts.get(R.string.sync_pending_update, info.logical))
            }
        }
        val fs = session.fs
        if (!fs.exists(path)) {
            val shipped = session.originals.readFromApk(info.name) ?: throw IOException(texts.get(R.string.sync_original_missing, info.name))
            val md5 = Hashes.md5(shipped)
            verifyUpdate(md5)
            return Original(shipped, md5, OriginalLocation.APK, saved = true)
        }
        // A file this app replaced and lost the record of still has its original in the backups.
        if (foreign && record == null) interruptedOriginal(session, info, saved)?.let { return it }
        val bytes = fs.readBytes(path)
        val md5 = Hashes.md5(bytes)
        verifyUpdate(md5)
        // A pack may carry the game's own files along; one that is byte for byte what the game has on
        // record is an original all the same. Anything else that is a mod's file, or that the game
        // did not write, is not.
        if ((md5 in modDigests || foreign) && !info.lists(md5)) return null
        return Original(bytes, md5, OriginalLocation.DOWNLOADED, saved = false)
    }

    private fun restore(session: GameSession, info: AbInfo, record: AppliedBundle, changes: MutableMap<String, Pair<String, Long>>, returned: MutableMap<String, Long>) {
        if (record.originalLocation == OriginalLocation.APK) {
            if (!session.fs.delete(session.paths.bundle(info.stored))) {
                throw IOException(texts.get(R.string.sync_failed_log, info.logical))
            }
            log.info("${texts.get(R.string.logs_restored)} · APK\n${session.paths.bundle(info.stored)}\n${record.layers}", "Restore")
            returned.remove(info.logical.lowercase())
            changes[info.logical.lowercase()] = record.originalMd5 to record.originalSize
        } else {
            val bytes = backups.read(session.server, record.originalMd5)
                ?: throw IOException(texts.get(R.string.sync_backup_missing))
            putBack(session, info, bytes, record.originalMd5, changes, returned)
        }
    }

    /** Writes an original back and notes that this file, though this app wrote it, is the game's content. */
    private fun putBack(session: GameSession, info: AbInfo, bytes: ByteArray, md5: String, changes: MutableMap<String, Pair<String, Long>>, returned: MutableMap<String, Long>) {
        val path = session.paths.bundle(info.stored)
        val key = info.logical.lowercase()
        session.fs.writeBytes(path, bytes)
        log.info("${texts.get(R.string.logs_restored)} · ${info.logical}\n$path\n$md5", "Restore")
        changes[key] = md5 to bytes.size.toLong()
        runCatching { session.fs.stat(path) }.getOrNull()?.let { returned[key] = it.modified }
    }

    private class Built(
        val output: BundleOutput?, val warnings: List<String> = emptyList(), val deltas: Map<String, Set<Long>> = emptyMap(),
        val enhanced: Int = 0, val waiting: Int = 0, val types: Map<String, Int> = emptyMap(),
    )

    private inline fun readForApply(modName: String? = null, read: () -> BundleFile): BundleFile {
        return try {
            read()
        } catch (e: Exception) {
            if (e !is IOException && e !is org.qaqrevival.amr.unity.io.UnityFormatException) throw e
            val label = if (modName == null) texts.get(R.string.sync_game_bundle_read)
                else texts.get(R.string.sync_mod_bundle_read, modName)
            throw IOException(texts.get(R.string.sync_item_detail, label, e.message ?: e.javaClass.simpleName), e)
        }
    }

    private fun needsComparison(file: ModFile, version: String): Boolean =
        !file.textureOnly && file.comparisonVersion < COMPARISON_VERSION &&
            (file.platform in setOf(5, 19) || file.platform == 13 && file.deltaVersion == version)

    /** Each version's file is parsed and let go of at once, and the merge empties the parsed bundles as
     * it takes their data: a voice mod of a hundred megabytes otherwise does not fit the heap. */
    private fun mergeLayers(session: GameSession, layers: List<LibraryMod>): List<MergeLayer> =
        layers.map { mod ->
            val file = library.fileOf(mod.info)
            MergeLayer(mod.id, {
                readForApply(mod.info.name) {
                    val mismatch: (() -> Nothing)? = if (mod.info.cut || mod.file.textureOnly) {
                        { throw IOException(texts.get(R.string.parts_refresh)) }
                    } else null
                    library.opened.open(file, mod.file, preview = false, mismatch)
                }
            }, mod.file.delta?.takeUnless { needsComparison(mod.file, session.index.versionId) }?.toSet(),
                mod.only, textureOnly = mod.file.textureOnly)
        }

    private fun build(session: GameSession, original: ByteArray, layers: List<LibraryMod>, enhance: Boolean, excluded: Set<String> = emptySet()): Built {
        val files = layers.map { it to library.fileOf(it.info) }
        // Never silently fall back to replacing a Unity bundle with raw bytes (or vice versa).
        val unity = BundleFile.isUnityFs(original)
        if (files.any { isUnityFs(it.second) != unity }) throw IOException(texts.get(R.string.parts_incompatible))
        if (!unity) {
            // Such a file has no parts, so one version of it is in use at most.
            if (files.isEmpty()) throw IOException(texts.get(R.string.quality_unavailable))
            val bytes = files.single().second.readBytes()
            return Built(bytes.takeUnless { it.contentEquals(original) }?.let(::BundleOutput), types = mapOf("RawFile" to 1))
        }
        val base = readForApply { BundleFile.read(original) }
        val mergeLayers = mergeLayers(session, layers)
        val result = try {
            BundleMerger.merge(base, mergeLayers, consume = true, codec = codec,
                enhance = enhance && base.serializedNodes.size == 1, excludedParts = excluded)
        } catch (e: org.qaqrevival.amr.unity.io.UnityFormatException) {
            if (layers.none { it.info.cut }) throw e
            throw IOException(texts.get(R.string.parts_incompatible) + " " + e.message, e)
        }
        val names = layers.associate { it.id to it.info.name }
        val warnings = result.layers.flatMap { report -> report.warnings.map { "${names[report.id]}: $it" } } +
            // Two parts only meet in an object that is the same in both or that a tie was not known for.
            result.conflicts.map { "shared object ${it.pathId} ${it.name}: ${it.layers.mapNotNull(names::get).joinToString(" / ")}" }
        return Built(result.output, warnings + listOfNotNull(if (result.unfit > 0) "hd-memory: ${result.unfit}" else null),
            result.layers.associate { it.id to it.completeDelta }, result.enhancedPages, result.waiting.size, result.changedTypes)
    }

    /** Lays [mod] alone over [original] as an apply would and lets the result go; false when it changes nothing. */
    internal fun tryBuild(session: GameSession, original: ByteArray, mod: LibraryMod): Boolean =
        build(session, original, listOf(mod), enhance = false).output != null

    private fun isUnityFs(file: java.io.File): Boolean {
        val head = ByteArray(8)
        return file.inputStream().use { it.read(head) } == 8 && BundleFile.isUnityFs(head)
    }

    /** Remembers which objects each version changes, measured against a pristine original. */
    private suspend fun learnDeltas(layers: List<LibraryMod>, deltas: Map<String, Set<Long>>, versionId: String) {
        for (layer in layers) {
            if (layer.file.delta != null && !needsComparison(layer.file, versionId)) continue
            val delta = deltas[layer.id] ?: continue
            library.update(layer.id) { info ->
                if (info.file.sha1 != layer.file.sha1 || info.file.delta != null && !needsComparison(info.file, versionId)) info
                else info.copy(file = info.file.copy(delta = delta.sorted(), deltaVersion = versionId, comparisonVersion = COMPARISON_VERSION))
            }
        }
    }

    companion object {
        private const val WRITE_RESERVE = 32L * 1024 * 1024
        private const val HD_RESERVE = 512L * 1024 * 1024
    }
}
