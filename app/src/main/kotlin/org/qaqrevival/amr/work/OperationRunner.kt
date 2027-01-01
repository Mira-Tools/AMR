package org.qaqrevival.amr.work

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.qaqrevival.amr.R
import org.qaqrevival.amr.core.AppGraph
import org.qaqrevival.amr.core.AppRelease
import org.qaqrevival.amr.core.ArtworkQuality
import org.qaqrevival.amr.core.ContextTexts
import org.qaqrevival.amr.core.QualityScope
import org.qaqrevival.amr.core.WhileRunning
import org.qaqrevival.amr.core.formatBytes
import org.qaqrevival.amr.core.reason
import org.qaqrevival.amr.engine.GameSession
import org.qaqrevival.amr.engine.Progress
import org.qaqrevival.amr.engine.SyncReport
import org.qaqrevival.amr.engine.UpdateReport
import org.qaqrevival.amr.game.GameInstalls
import org.qaqrevival.amr.hd.HdScope
import org.qaqrevival.amr.library.ArchiveVolumes
import org.qaqrevival.amr.library.ChangeCause
import org.qaqrevival.amr.library.ChangeKind
import org.qaqrevival.amr.library.RotateAt
import org.qaqrevival.amr.library.ImportItem
import org.qaqrevival.amr.library.PartRef
import org.qaqrevival.amr.library.ImportSource
import org.qaqrevival.amr.library.LibrarySpaceException
import org.qaqrevival.amr.privileged.RemoteEntry
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs every operation that touches files, one at a time, and reports progress to the UI
 * and to the foreground service.
 */
class OperationRunner(private val context: Context, private val graph: AppGraph, private val scope: CoroutineScope) {
    private val mutex = Mutex()
    private val _progress = MutableStateFlow<OperationProgress?>(null)
    val progress: StateFlow<OperationProgress?> = _progress.asStateFlow()

    private val _results = MutableSharedFlow<OperationResult>(extraBufferCapacity = 8)
    val results: SharedFlow<OperationResult> = _results.asSharedFlow()

    private val _update = MutableStateFlow<UpdateReport?>(null)
    val update: StateFlow<UpdateReport?> = _update.asStateFlow()

    private val _password = MutableStateFlow<PasswordRequest?>(null)
    val password: StateFlow<PasswordRequest?> = _password.asStateFlow()

    private val _found = MutableStateFlow<List<RemoteEntry>?>(null)
    val found: StateFlow<List<RemoteEntry>?> = _found.asStateFlow()

    private val _held = MutableStateFlow<HeldImport?>(null)
    val held: StateFlow<HeldImport?> = _held.asStateFlow()

    private val _target = MutableStateFlow<TargetQuestion?>(null)
    /** Files of the running import that fit several places in the game. */
    val target: StateFlow<TargetQuestion?> = _target.asStateFlow()

    private val _usable = MutableStateFlow<UsableImport?>(null)
    val usable: StateFlow<UsableImport?> = _usable.asStateFlow()

    /** Set once the older library is back in its place: this version of the app has nothing to work with. */
    private val _closing = MutableStateFlow(false)
    val closing: StateFlow<Boolean> = _closing.asStateFlow()

    /** Why the older library could not be converted; nothing that needs the library runs until it is. */
    private val _stopped = MutableStateFlow<String?>(null)
    val stopped: StateFlow<String?> = _stopped.asStateFlow()

    private val selections = ApplySelections(graph.library)
    private val applyQueue = ApplyQueue(scope, save = ::choose, apply = ::apply, failed = { failure(t(R.string.op_apply), it) })

    internal val gate = GameGate(
        running = { gameRunning(ask = true) },
        mode = { graph.settings.current.whileRunning },
        // The notification keeps the app alive until the game is closed.
        waiting = ::startService,
    )
    private suspend fun gameRunning(ask: Boolean): Boolean =
        runCatching { graph.games.remote(ask).isRunning(graph.games.selectedServer().packageName) }.getOrDefault(false)

    val busy: Boolean get() = _progress.value != null

    /** An import adds to the library again and again; whoever shows the library can take its time. */
    @Volatile var importing = false
        private set

    /** The running operation's, when it can be ended before it is through. */
    @Volatile private var stopper: Stopper? = null

    /** Ends the running operation: an import where it is, anything that writes game files after the current one. */
    fun stop() {
        val running = stopper ?: return
        running.stop()
        _target.value?.answer?.complete(emptySet())
        _progress.update { it?.copy(stopping = true) }
    }

    private val texts = ContextTexts(context)
    private fun t(id: Int, vararg args: Any): String = texts.get(id, *args)
    private fun q(id: Int, count: Int): String = context.resources.getQuantityString(id, count, count)

    private fun startService() {
        runCatching {
            ContextCompat.startForegroundService(context, Intent(context, OperationService::class.java))
        }
    }

    /** The library is read, and an older one converted, before anything works with it. */
    private suspend fun awaitLibrary() {
        if (graph.library.loaded.value) return
        val reason = combine(graph.library.loaded, stopped) { loaded, reason -> if (loaded) "" else reason }.first { it != null }
        if (!reason.isNullOrEmpty()) throw IllegalStateException(t(R.string.upgrade_stopped, reason))
    }

    private suspend fun <T> exclusive(title: String, detailed: Boolean = false, stopper: Stopper? = null, block: suspend (Progress) -> T): T {
        awaitLibrary()
        return alone(title, detailed, stopper, block)
    }

    private suspend fun <T> turn(block: suspend () -> T): T {
        tidying?.set(true)
        return mutex.withLock { block() }
    }

    private suspend fun <T> alone(title: String, detailed: Boolean, stopper: Stopper? = null, block: suspend (Progress) -> T): T = turn {
        fun shown(progress: OperationProgress) = progress.copy(canStop = stopper != null, stopping = stopper?.requested == true)
        this.stopper = stopper
        _progress.value = shown(OperationProgress(title, detailed = detailed))
        startService()
        try {
            graph.log.measure(title) { block(OperationReporter(title, detailed) { _progress.value = shown(it) }) }
        } finally {
            this.stopper = null
            graph.games.invalidate()
            _progress.value = null
        }
    }

    private fun emit(result: OperationResult) {
        _results.tryEmit(result)
        if (!AppVisibility.visible) Notifications.result(context, result.title, result.message)
        if (result.success) graph.log.info(t(R.string.item_detail, result.title, result.message), "Result") else graph.log.warn(t(R.string.item_detail, result.title, result.message), "Result")
    }

    private fun failure(title: String, error: Throwable) {
        graph.log.error(title, error, "Operation")
        val reason = texts.reason(error)
        _results.tryEmit(OperationResult(title, reason, false))
        if (!AppVisibility.visible) Notifications.result(context, title, reason)
    }

    // ---- choosing --------------------------------------------------------------------------

    /**
     * Has the game use the versions [use] for their parts, and its own files for the parts of
     * [drop]. Choices show at once and are written together shortly after.
     */
    fun choose(use: Collection<String>, drop: Collection<String> = emptyList(), cause: ChangeCause = ChangeCause()): Unit =
        applyQueue.choose(use, drop, cause)

    private suspend fun choose(choice: Choice): Set<String> {
        awaitLibrary()
        return recorded(choice.cause) { selections.save(choice) { t(R.string.parts_pending) } }
    }

    /** Notes what [change] does to the choices, so it can be taken back. */
    private suspend fun <T> recorded(cause: ChangeCause, change: suspend () -> T): T {
        val before = graph.library.chosen().mapTo(HashSet()) { it.id }
        return change().also { graph.book.record(cause, before, graph.library.mods.value) }
    }

    /**
     * A turn for what changes the game's files: taken once they can be changed. A game that was started while
     * others had theirs is waited for again. [block] is told whether to close a game that runs.
     */
    private suspend fun <T> writing(title: String, detailed: Boolean = false, stopper: Stopper? = null, block: suspend (Progress, Boolean) -> T): T {
        while (true) {
            val close = gate.pass()
            var ran = false
            val result = exclusive(title, detailed, stopper) { progress ->
                if (!close && gameRunning(ask = false)) null else block(progress, close).also { ran = true }
            }
            @Suppress("UNCHECKED_CAST")
            if (ran) return result as T
        }
    }

    fun requestApply() {
        applyQueue.request()
    }

    /** @param close the player said, now or in the settings, that the game may be closed for this. */
    private suspend fun prepare(session: GameSession, close: Boolean) {
        if (session.fs.isRunning(session.server.packageName)) {
            if (close) {
                session.fs.forceStop(session.server.packageName)
                delay(600)
            } else {
                throw IllegalStateException(t(R.string.error_game_running))
            }
        }
    }

    private suspend fun apply(targets: Set<String>?) {
        val title = t(R.string.op_apply)
        val stopper = Stopper()
        runCatching {
            writing(title, stopper = stopper) { progress, close ->
                val open = selections.take(targets)
                val session: GameSession
                val report = try {
                    session = graph.games.session()
                    prepare(session, close)
                    settle(session, progress)
                    graph.engine.sync(session, graph.library.chosen(), progress = progress, targets = targets, stopRequested = { stopper.requested })
                } catch (e: Throwable) {
                    selections.revert(open)
                    graph.book.settle(graph.library.mods.value)
                    throw e
                }
                selections.revert(open.filterKeys { it in report.rejected })
                if (report.rejected.isNotEmpty()) graph.book.settle(graph.library.mods.value)
                _update.value = graph.engine.check(session, graph.library.chosen(), targets = report.targets, previous = _update.value)
                graph.hd.enqueue(report.hdWaiting)
                if (!stopper.requested) tidyBackups(session, report)
                report
            }
        }.onSuccess { emit(summary(title, it).copy(undo = graph.book.takeFresh())) }.onFailure { failure(title, it) }
    }

    /** Once every file is as it should be, originals of versions the game has left behind go, down to the number that is to be kept. */
    private fun tidyBackups(session: GameSession, report: SyncReport) {
        if (report.targets != null || !report.ok) return
        val referenced = graph.engine.appliedState(session.server).bundles.values.mapTo(HashSet()) { it.originalMd5 }
        val freed = runCatching { graph.backups.prune(session.server, referenced, graph.settings.current.keepBackupVersions) }.getOrDefault(0)
        if (freed > 0) graph.log.info(t(R.string.log_backups_cleared, formatBytes(freed)))
    }

    /** Deletes the originals nothing in use needs; returns the bytes freed. Between operations: one that is writing has saved originals it has not noted yet. */
    suspend fun clearBackups(): Long = turn {
        val server = graph.games.selectedServer()
        graph.backups.prune(server, graph.engine.appliedState(server).bundles.values.mapTo(HashSet()) { it.originalMd5 }, 0)
    }

    /** Files imported before the game could be read are cut into their parts now that it can. */
    private suspend fun settle(session: GameSession, progress: Progress) {
        if (graph.importer.unsettled(session).isNotEmpty()) graph.importer.settle(session, progress, graph.upgrade::keep)
    }

    private fun summary(title: String, report: SyncReport): OperationResult {
        val stopped = t(R.string.stopped)
        val skipped = report.skipped - stopped
        val parts = buildList {
            if (stopped in report.skipped) add(stopped)
            if (report.written.isNotEmpty()) add(q(R.plurals.sync_written, report.written.size))
            if (report.restored.isNotEmpty()) add(q(R.plurals.sync_restored, report.restored.size))
            if (report.ok && report.written.isEmpty() && report.restored.isEmpty() && report.skipped.isEmpty()) add(t(R.string.sync_nothing))
            if (skipped.isNotEmpty()) add(q(R.plurals.sync_skipped, skipped.size))
            if (report.errors.isNotEmpty()) add(q(R.plurals.sync_errors, report.errors.size))
        }
        return OperationResult(title, parts.joinToString(t(R.string.list_separator)), report.ok, report.errors + skipped)
    }

    // ---- updates & repair ------------------------------------------------------------------

    private var appUpdateJob: Job? = null

    @Synchronized
    fun installAppUpdate(release: AppRelease) {
        if (busy || appUpdateJob?.isActive == true) return
        appUpdateJob = scope.launch(Dispatchers.IO) {
            // A previous selection can still be coalescing. Do not let package replacement
            // kill a write, including one triggered by the background repair worker.
            applyQueue.flush()
            try {
                alone(t(R.string.update_title, release.version), detailed = true) { progress ->
                    graph.selfUpdate.install(release, progress)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure(t(R.string.update_failed), e)
            }
        }
    }

    private val _checking = MutableStateFlow<OperationProgress?>(null)
    val checking: StateFlow<OperationProgress?> = _checking.asStateFlow()

    private val examined = CompletableDeferred<Unit>()

    /**
     * Tells of files the game can crash on as soon as the library is read. Whoever opens the app after it was updated
     * may be off to the game before that could even be reached. Called once, when the process starts.
     */
    fun warnCrashing(): Job = scope.launch(Dispatchers.IO) {
        try {
            graph.library.loaded.first { it }
            mutex.withLock {
                val server = graph.games.savedServer()
                graph.engine.findCrashing(server, GameInstalls.find(context, server)?.apkPath, graph.library.chosen()) { report ->
                    if (_update.value?.checkedServer == null) _update.value = report
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            graph.log.warn("Prefab nodes · ${e.javaClass.simpleName} · ${e.message}", "Check")
        } finally {
            examined.complete(Unit)
        }
        if (_update.value?.crashing.isNullOrEmpty()) return@launch
        // The first screen comes up beside this. Without one, or once it was left, a notification has to tell.
        delay(1500)
        _update.value?.takeIf { it.crashing.isNotEmpty() && !AppVisibility.visible && !busy }?.let { Notifications.crashing(context, it.crashingFiles) }
    }

    // The game files change throughout sync, but their applied record is committed
    // once at the end. Keep the check and publication in the same critical section.
    internal suspend fun checkWhenIdle(session: GameSession): UpdateReport? {
        examined.await()
        if (!mutex.tryLock()) return null
        return try {
            val title = t(R.string.op_check_mods)
            _checking.value = OperationProgress(title)
            val reporter = OperationReporter(title) { _checking.value = it }
            graph.engine.check(session, graph.library.chosen(), progress = reporter).also { _update.value = it }
        } finally {
            _checking.value = null
            mutex.unlock()
        }
    }

    /** Set while [tidyHd] writes: true has it end after the file it is at. */
    @Volatile private var tidying: AtomicBoolean? = null
    /** Files it could not rid of their pages; they are not tried again by themselves while the app runs. */
    private val untidy = ConcurrentHashMap.newKeySet<String>()
    /** Until when the game is about to start though it cannot be seen yet. */
    @Volatile private var departure = 0L
    private suspend fun gameSoon() = departure - System.nanoTime() > 0 || gameRunning(ask = false)

    /**
     * Writes files again that work, but not as they should: artwork older versions enlarged without a model, which
     * took a lot of space and brought nothing, and textures that are drawn out of place. It can be hundreds of files,
     * so it runs by itself beside everything else, makes way for whatever is started, the game above all, and goes on afterwards.
     */
    private suspend fun tidyHd() {
        val title = t(R.string.op_tidy_hd)
        var files = 0
        var freed = 0L
        while (true) {
            val server = graph.games.savedServer()
            // What a game update did is settled first, and that is the player's to start.
            if (_update.value.let { it == null || it.versionChanged || it.apkChanged } || gameSoon()) break
            val ended = AtomicBoolean()
            val went = mutex.withLock {
                val wanted = graph.engine.untidy(server, graph.library.chosen()) - untidy
                if (wanted.isEmpty()) return@withLock null
                val session = graph.games.session(askPermission = false)
                if (session.server != server) return@withLock null
                tidying = ended
                _checking.value = OperationProgress(title, yields = true)
                try {
                    coroutineScope {
                        val watch = launch { while (true) { if (gameSoon()) ended.set(true); delay(1000) } }
                        val before = graph.engine.appliedState(server).bundles
                        val report = try {
                            graph.log.measure(title) {
                                graph.engine.sync(session, graph.library.chosen(), force = wanted, targets = wanted, stopRequested = ended::get,
                                    progress = OperationReporter(title) { _checking.value = it.copy(yields = true) })
                            }
                        } finally {
                            watch.cancel()
                        }
                        val after = graph.engine.appliedState(server).bundles
                        val done = wanted.filter { key -> after[key]?.let { it.oldHd || it.cutLevels || it.plainTextures == false } != true }
                        files += done.size
                        freed += done.sumOf { key -> before.getValue(key).let { it.outputSize - (after[key]?.outputSize ?: it.originalSize) } }
                        if (!ended.get()) untidy += wanted - done.toSet()
                        graph.hd.enqueue(report.hdWaiting)
                        _update.value = graph.engine.check(session, graph.library.chosen())
                    }
                } finally {
                    tidying = null
                    _checking.value = null
                    graph.games.invalidate()
                }
            }
            if (went == null || !ended.get()) break
            // Whoever wanted the turn has it now, and this stands in line again.
        }
        if (files > 0) emit(OperationResult(title, if (freed > 1L shl 20) t(R.string.tidy_hd_done, files, formatBytes(freed)) else t(R.string.tidy_done, files), true))
    }

    fun checkForUpdates() {
        if (busy) return
        scope.launch {
            runCatching {
                awaitLibrary()
                if (busy) return@launch
                val session = graph.games.session(askPermission = false)
                if (graph.importer.unsettled(session).isNotEmpty() && !busy) exclusive(t(R.string.op_import)) { settle(session, it) }
                checkWhenIdle(session)
                rotateDue()
                tidyHd()
                graph.hd.resume()
            }.onFailure {
                if (it is CancellationException) throw it
                graph.log.warn("Update check · ${it.javaClass.simpleName} · ${it.message}", "Check")
            }
        }
    }

    fun repair() {
        scope.launch {
            val title = t(R.string.op_repair)
            val stopper = Stopper()
            runCatching { writing(title, stopper = stopper) { progress, close -> repairNow(progress, stopper, close) } }
                .onSuccess { emit(summary(title, it)) }
                .onFailure { failure(title, it) }
        }
    }

    /** Called under mutex by both the UI and the background worker. */
    private suspend fun repairNow(progress: Progress, stopper: Stopper, close: Boolean): SyncReport {
        val session = graph.games.session(askPermission = false)
        prepare(session, close)
        settle(session, progress)
        _update.value = null
        Notifications.cancel(context, Notifications.ID_UPDATE)
        return try {
            graph.engine.sync(session, graph.library.chosen(), progress = progress, repair = true, stopRequested = { stopper.requested }).also {
                graph.hd.enqueue(it.hdWaiting)
                if (!stopper.requested) tidyBackups(session, it)
            }
        } finally {
            // Only publish the post-commit state, even after a partial repair.
            _update.value = graph.engine.check(session, graph.library.chosen())
        }
    }

    /** Called by the worker: run [repairNow] under the shared lock. Only when it was [asked] for may it close the game. */
    suspend fun repairExclusive(asked: Boolean, progress: (OperationProgress) -> Unit): SyncReport {
        awaitLibrary()
        return turn {
            val title = t(R.string.op_repair)
            val close = asked && graph.settings.current.whileRunning == WhileRunning.CLOSE
            val stopper = Stopper().also { this.stopper = it }
            fun shown(it: OperationProgress) = it.copy(canStop = true, stopping = stopper.requested)
            _progress.value = shown(OperationProgress(title))
            try {
                graph.log.measure(title) { repairNow(OperationReporter(title, foreground = { progress(shown(it)) }) { _progress.value = shown(it) }, stopper, close) }
            } finally {
                this.stopper = null
                _progress.value = null
            }
        }
    }

    /** Rebuilds files whose enlarged pages are ready. It never stops a running game for that; false asks to try later. */
    internal suspend fun placeHd(keys: Set<String>): Boolean {
        if (gameRunning(ask = false)) return false
        return exclusive(t(R.string.hd_placing)) { progress ->
            val session = graph.games.session(askPermission = false)
            // It may have been started while another operation had its turn.
            if (session.fs.isRunning(session.server.packageName)) return@exclusive false
            val report = graph.engine.sync(session, graph.library.chosen(), force = keys, progress = progress, quality = keys.associateWith { true })
            _update.value = graph.engine.check(session, graph.library.chosen(), targets = report.targets, previous = _update.value)
            if (report.errors.isNotEmpty()) graph.log.warn(report.errors.joinToString("\n"), "HD")
            true
        }
    }

    fun setTextureQuality(choice: QualityScope, enabled: Boolean) = updateArtwork(choice, enabled)

    /** A preference applies immediately to previews even when game storage is offline.
     * A master toggle revisits installed layers and previously managed originals only. */
    private fun updateArtwork(choice: QualityScope, enabled: Boolean) {
        scope.launch {
            val title = t(if (enabled) R.string.quality_on else R.string.quality_off)
            // The switch itself and the previews do not wait for a game that runs.
            graph.settings.setQuality(choice, enabled)
            if (enabled) graph.hd.allow() else graph.hd.prune(graph.settings.readQuality()::permits)
            val stopper = Stopper()
            runCatching {
                writing(title, detailed = choice.logical == null, stopper = stopper) { progress, close ->
                    val policy = graph.settings.readQuality()
                    val session = graph.games.session()
                    val previous = graph.engine.appliedState(session.server)
                    val mods = graph.library.chosen()
                    val keys = linkedSetOf<String>()
                    keys += previous.artwork
                    // The game's own files an older version enlarged are to be as they came, not enlarged again.
                    keys += previous.bundles.filterValues { it.layers.isNotEmpty() || !it.oldHd }.keys
                    for (mod in mods) if (mod.info.file.kind == org.qaqrevival.amr.library.FileKind.BUNDLE)
                        mod.info.file.logical?.lowercase()?.let(keys::add)
                    if (enabled && choice.operators.isNotEmpty()) keys += originals(session, policy, choice::matches)
                    if (enabled) choice.logical?.lowercase()?.let(keys::add)
                    val target = keys.filter { path ->
                        ArtworkQuality.supportsMod(path) && choice.matches(path) &&
                            (policy.permits(path) || (previous.bundles[path]?.enhancedPages ?: 0) > 0)
                    }.associateWith(policy::permits)
                    if (target.isEmpty()) return@writing SyncReport()
                    prepare(session, close)
                    val report = graph.engine.sync(session, mods, progress = progress, quality = target, stopRequested = { stopper.requested })
                    graph.hd.enqueue(report.hdWaiting)
                    _update.value = graph.engine.check(session, graph.library.chosen(), targets = report.targets, previous = _update.value)
                    report
                }
            }.onSuccess { report ->
                if (report.ok && report.written.isEmpty() && report.restored.isEmpty() && report.skipped.isEmpty())
                    emit(OperationResult(title, t(R.string.quality_saved), true))
                else emit(summary(title, report))
            }.onFailure { failure(title, it) }
        }
    }

    /** The game's own files of the kinds with artwork that [wanted] picks, of those that are on the phone. */
    private fun originals(session: GameSession, policy: ArtworkQuality, wanted: (String) -> Boolean): List<String> =
        session.index.logicalPaths.asSequence().filter { ArtworkQuality.supports(it) && policy.permits(it) && wanted(it) }
            .mapNotNull(session.index::resolve).chunked(128).flatMap(session.originals::available).map { it.logical.lowercase() }.toList()

    /** The files a scope of enlarging takes in, with their size. */
    internal suspend fun hdFiles(which: HdScope): Pair<List<String>, Long> = withContext(Dispatchers.IO) {
        awaitLibrary()
        val session = graph.games.session()
        val policy = graph.settings.readQuality()
        val chosen = graph.library.chosen().filter { it.info.file.kind == org.qaqrevival.amr.library.FileKind.BUNDLE }.mapNotNull { it.info.file.logical?.lowercase() }
        val used = (chosen + graph.engine.appliedState(session.server).artwork).filter { ArtworkQuality.supportsMod(it) && policy.permits(it) }
        fun of(operators: Set<String>) = QualityScope(operators = operators).let { originals(session, policy, it::matches) }
        val more = when (which) {
            HdScope.USED -> emptyList()
            HdScope.ALL -> originals(session, policy) { true }
            HdScope.FAVORITES -> graph.settings.current.favoriteCharacters.flatMapTo(hashSetOf()) { id -> graph.catalog.operator(id)?.resourceIds ?: setOf(id) }
                .takeIf { it.isNotEmpty() }?.let(::of).orEmpty()
            HdScope.WITH_MODS -> graph.library.mods.value.flatMapTo(hashSetOf()) { it.info.characters }
                .flatMapTo(hashSetOf()) { id -> graph.catalog.operator(id)?.resourceIds ?: setOf(id) }.takeIf { it.isNotEmpty() }?.let(::of).orEmpty()
        }
        val files = (used + more).distinct()
        files to files.sumOf { session.index.resolve(it)?.size ?: 0L }
    }

    fun restoreAll() {
        scope.launch {
            val title = t(R.string.op_restore_all)
            runCatching {
                writing(title) { progress, close ->
                    val session = graph.games.session()
                    prepare(session, close)
                    val previous = recorded(ChangeCause(ChangeKind.RESTORE)) { selections.clear() }
                    val report = try {
                        graph.engine.restoreAll(session, progress)
                    } catch (e: Throwable) {
                        selections.revert(previous)
                        graph.book.settle(graph.library.mods.value)
                        throw e
                    }
                    selections.revert(previous.filterKeys { it in report.rejected })
                    if (report.rejected.isNotEmpty()) graph.book.settle(graph.library.mods.value)
                    report
                }
            }.onSuccess { emit(summary(title, it).copy(undo = graph.book.takeFresh())) }.onFailure { failure(title, it) }
        }
    }

    // ---- library ---------------------------------------------------------------------------

    fun refreshMod(id: String) {
        scope.launch {
            val title = t(R.string.mod_refresh)
            runCatching {
                exclusive(title) {
                    val session = runCatching { graph.games.session(askPermission = false) }.getOrNull()
                    graph.importer.refreshMod(id, session)
                }
            }.onSuccess { rendered ->
                graph.library.get(id)?.let { graph.log.info("$title · ${graph.library.describe(it.info)}", "MOD") }
                checkForUpdates()
                emit(OperationResult(title, t(if (rendered) R.string.mod_refreshed else R.string.mod_refreshed_no_image), true))
            }.onFailure { failure(title, it) }
        }
    }

    /**
     * Takes versions out of the game's files and then out of the library, in the one turn every
     * operation takes: nothing can lay them back in between, and a deletion that cannot reach the
     * game leaves them as they were rather than files changed by versions that no longer exist.
     */
    fun delete(ids: Collection<String>, part: PartRef? = null) {
        scope.launch {
            val title = t(R.string.op_delete)
            val gone = ids.toSet()
            // Also one no longer in use whose files have not been put back yet. With the game
            // gone from the device there are no files of its to keep right.
            fun laid(): Boolean {
                val server = graph.games.selectedServer()
                return GameInstalls.find(context, server) != null && (graph.library.mods.value.any { it.inUse && it.id in gone } ||
                    graph.engine.appliedState(server).bundles.values.any { record -> record.layers.any { it.substringBefore(':') in gone } })
            }
            runCatching {
                suspend fun remove(progress: Progress, close: Boolean) {
                    val mods = graph.library.mods.value.filter { it.id in gone }
                    // Recheck after taking the operation lock, before touching any game files.
                    if (part != null) check(gone.size == 1 && mods.singleOrNull()?.info?.slots?.singleOrNull() == part) {
                        t(R.string.part_delete_blocked)
                    }
                    val files = mods.mapNotNull { it.info.file.logical?.lowercase() }.toSet()
                    if (laid()) {
                        val session = graph.games.session()
                        prepare(session, close)
                        val staying = graph.library.chosen().filter { it.id !in gone }
                        graph.engine.sync(session, staying, progress = progress, targets = files.takeIf { it.isNotEmpty() })
                    }
                    graph.library.delete(ids, part)
                    // What the last check said about them went with them.
                    _update.value = _update.value?.let { it.copy(affectedMods = it.affectedMods - gone, absent = it.absent - gone) }
                }
                if (withContext(Dispatchers.IO) { laid() }) writing(title, block = ::remove) else exclusive(title) { remove(it, false) }
            }.onSuccess { emit(OperationResult(title, q(R.plurals.deleted_mods, ids.size), true)) }
                .onFailure { failure(title, it) }
        }
    }

    fun import(items: List<ImportItem>) = runImport(items, null, null)

    /**
     * Converts the library of an older version, once, as soon as the app is opened with it. What
     * it could not finish, because it was stopped or space ran out, is taken up the next time.
     */
    fun upgradeLibrary() {
        if (graph.library.loaded.value) return
        scope.launch {
            val title = t(R.string.op_upgrade)
            _stopped.value = null
            runCatching { alone(title, detailed = true) { progress -> graph.upgrade.run(progress) } }
                .onSuccess { count ->
                    emit(OperationResult(title, q(R.plurals.upgrade_done, count), true))
                }
                .onFailure { error ->
                    val reason = if (error is LibrarySpaceException) t(R.string.upgrade_space, formatBytes(error.needed), formatBytes(error.free))
                        else texts.reason(error)
                    graph.log.error(title, error, "Operation")
                    emit(OperationResult(title, reason, false))
                    _stopped.value = reason
                }
        }
    }

    /** Puts the library back as the older version kept it, and closes the app, which would convert it again. */
    fun restoreLibrary() {
        scope.launch {
            val title = t(R.string.op_restore_library)
            runCatching { exclusive(title, detailed = true) { progress -> graph.upgrade.restore(progress) } }
                .onSuccess { count ->
                    graph.log.info("$title · $count", "Result")
                    _closing.value = true
                }
                .onFailure {
                    if (!graph.library.loaded.value) _stopped.value = it.message ?: it.javaClass.simpleName
                    failure(title, it)
                }
        }
    }

    /** The versions the last import brought are used, or stay as they are; it is asked once. */
    fun answerUsable(use: Boolean) {
        val import = _usable.value ?: return
        _usable.value = null
        if (use) choose(import.ids)
    }

    /** Asks once whether to use these versions. */
    internal fun offer(ids: List<String>) = offer(ids, ids.size, 0)

    /** Shows how something that did not need a turn went. */
    internal fun report(result: OperationResult) = emit(result)

    /** Other work on the library, in the turn operations take; [block] returns null when its end shows by itself.
     * It can be stopped at any point, so it has to leave only whole things behind when it is cancelled. */
    internal fun run(title: String, block: suspend (Progress) -> OperationResult?) {
        scope.launch {
            val stopper = Stopper()
            runCatching {
                exclusive(title, detailed = true, stopper = stopper) { progress ->
                    var result: OperationResult? = null
                    if (stopper.run { result = block(progress) }) result else OperationResult(title, t(R.string.stopped), true)
                }
            }
                .onSuccess { if (it != null) emit(it) }
                .onFailure { if (it is CancellationException) throw it else failure(title, it) }
        }
    }

    private fun offer(ids: List<String>, imported: Int, absent: Int) {
        if (ids.isEmpty()) return
        val requested = ids.toHashSet()
        val available = graph.library.mods.value.asSequence().filter { it.canUse && !it.inUse && it.id in requested }.mapTo(hashSetOf()) { it.id }
        val idle = ids.filter(available::contains)
        if (idle.isNotEmpty()) _usable.value = UsableImport(idle, imported, absent)
    }

    fun answerPasswords(answers: Map<Int, String>) {
        val request = _password.value ?: return
        _password.value = null
        runImport(emptyList(), request.sessionId, answers)
    }

    /**
     * Refreshes generated thumbnails affected by renderer fixes once after an update,
     * with progress like any operation.
     */
    fun redrawPreviews() {
        scope.launch {
            // An older library is converted first; why it is not is reported there.
            runCatching { awaitLibrary() }.onFailure { if (it is CancellationException) throw it else return@launch }
            val mods = graph.importer.previewsToRedraw()
            if (mods.isEmpty()) return@launch
            val title = t(R.string.op_redraw_previews)
            runCatching { exclusive(title, detailed = true) { progress -> graph.importer.redrawPreviews(mods, progress) } }
                .onFailure { failure(title, it) }
        }
    }

    fun answerHeld(import: Boolean) {
        val offer = _held.value ?: return
        if (offer.comparisons.isEmpty()) offer.decision.complete(offer.files.associateWith {
            if (import) ImportDecision.BOTH else ImportDecision.EXISTING
        })
    }

    private suspend fun review(offer: HeldImport): Map<String, ImportDecision> {
        _held.value = offer
        return try {
            offer.decision.await()
        } finally {
            _held.value = null
        }
    }

    /** Versions of the running import that fit several places go to the ones [chosen]; none leaves them out. */
    fun answerTarget(chosen: Set<Int>) {
        _target.value?.answer?.complete(chosen)
    }

    private suspend fun place(question: TargetQuestion): Set<Int> {
        _target.value = question
        return try {
            question.answer.await()
        } finally {
            _target.value = null
        }
    }

    private fun runImport(items: List<ImportItem>, session: String?, answers: Map<Int, String>?) {
        scope.launch {
            val title = t(R.string.op_import)
            val stopper = Stopper()
            runCatching {
                exclusive(title, detailed = true, stopper = stopper) { progress ->
                    importing = true
                    val needsRemote = items.any { it.source is ImportSource.Remote }
                    val game = if (answers != null && answers.isEmpty()) null else runCatching { graph.games.session(askPermission = needsRemote) }.getOrNull()
                    val remote = game?.fs ?: if (needsRemote) graph.games.remote() else null
                    try {
                        graph.importer.import(items, remote, game, answers, session, progress, stopper, ::place, ::review)
                    } finally {
                        importing = false
                    }
                }
            }.onSuccess { outcome ->
                if (outcome.locked.isNotEmpty() && outcome.sessionId != null) {
                    _password.value = PasswordRequest(outcome.sessionId, outcome.locked, outcome.imported.size)
                    return@onSuccess
                }
                val message = buildList {
                    if (outcome.stopped) add(t(R.string.stopped))
                    if (outcome.imported.isNotEmpty()) add(q(R.plurals.import_imported, outcome.imported.size))
                    if (outcome.absent.isNotEmpty()) add(q(R.plurals.import_absent, outcome.absent.size))
                    if (outcome.identical.isNotEmpty()) add(q(R.plurals.import_identical, outcome.identical.size))
                    if (outcome.duplicates.isNotEmpty()) add(q(R.plurals.import_duplicates, outcome.duplicates.size))
                    if (outcome.skipped.isNotEmpty()) add(t(R.string.import_skipped_passwords, outcome.skipped.size))
                    if (outcome.failures.isNotEmpty()) add(q(R.plurals.import_failures, outcome.failures.size))
                }.joinToString(t(R.string.list_separator)).ifEmpty { t(R.string.import_nothing) }
                val fine = outcome.stopped || outcome.imported.isNotEmpty() || (outcome.failures.isEmpty() && (outcome.identical.isNotEmpty() || outcome.skipped.isNotEmpty() || outcome.duplicates.isNotEmpty()))
                emit(OperationResult(title, message, fine, outcome.failures + outcome.absent + outcome.duplicates + outcome.skipped))
                if (outcome.reapply.isNotEmpty()) applyQueue.request(outcome.reapply)
                offer(outcome.usable, outcome.imported.size, outcome.absent.size)
            }.onFailure { failure(title, it) }
        }
    }

    /** Lists archives and bundles in the configured download folders. */
    fun scanDownloads() {
        scope.launch {
            val title = t(R.string.op_scan)
            runCatching {
                exclusive(title) { progress ->
                    val fs = graph.games.remote()
                    val user = android.os.Process.myUid() / 100_000
                    val folders = graph.settings.current.scanFolders.toList()
                    val known = graph.library.mods.value.map { it.info.source }.toSet()
                    val suffixes = listOf(".zip", ".7z", ".rar", ".ab", ".001", ".tar", ".tgz", ".tar.gz", ".tar.xz", ".tar.zst")
                    val results = ArrayList<RemoteEntry>()
                    folders.forEachIndexed { i, folder ->
                        progress.update(folder, i, folders.size)
                        runCatching {
                            results += fs.find("/storage/emulated/$user/$folder", suffixes, maxDepth = 3, limit = 500)
                        }
                    }
                    results.distinctBy { it.path }.filter { !ArchiveVolumes.isLater(it.name) && it.name !in known && ArchiveVolumes.title(listOf(it.name)) !in known }.sortedByDescending { it.modified }
                }
            }.onSuccess { list ->
                _found.value = list
                if (list.isEmpty()) emit(OperationResult(title, t(R.string.scan_nothing), true))
            }.onFailure { failure(title, it) }
        }
    }

    fun clearFound() {
        _found.value = null
    }

    private suspend fun rotate(at: RotateAt, part: String? = null): Boolean {
        val (use, drop) = graph.rotations.draw(at, part) ?: return false
        choose(use, drop, ChangeCause(ChangeKind.ROTATION))
        return true
    }

    /** Moves the rotation of [part] on now. */
    fun rotateNow(part: String) {
        scope.launch {
            runCatching {
                awaitLibrary()
                if (!rotate(RotateAt.MANUAL, part)) emit(OperationResult(t(R.string.rotation_title), t(R.string.rotation_same), true))
            }.onFailure { failure(t(R.string.rotation_title), it) }
        }
    }

    /** Rotations by the hour, while the game is closed: when the app is opened and in the background check. */
    suspend fun rotateDue() {
        if (graph.games.sessions.value == null || !graph.library.loaded.value || busy || gate.state.value != GateState.OPEN || gameRunning(ask = false)) return
        if (rotate(RotateAt.HOURS)) applyQueue.flush()
    }

    fun launchGame() {
        scope.launch {
            val server = graph.games.selectedServer()
            val intent = GameInstalls.launchIntent(context, server)
            if (intent == null) {
                _results.tryEmit(OperationResult(t(R.string.op_launch), t(R.string.error_not_installed, t(server.label)), false))
                return@launch
            }
            if (!graph.library.loaded.value) {
                runCatching { awaitLibrary() }.onFailure { failure(t(R.string.op_launch), it); return@launch }
            }
            // A running game is only brought back: what waits for it to be closed stays waiting. One that was closed
            // a moment ago is not started before that is written.
            if (gameRunning(ask = false)) {
                context.startActivity(intent)
                return@launch
            }
            departure = System.nanoTime() + 20_000_000_000L
            rotate(RotateAt.LAUNCH)
            // A version may already be shown as selected while its game write is
            // still coalescing. Let that write finish before starting the game.
            applyQueue.flush()
            graph.hd.placeNow()
            // Make sure what is in use is in place first when access is available without prompting.
            val report = runCatching {
                val session = graph.games.session(askPermission = false)
                turn {
                    graph.engine.check(session, graph.library.chosen()).also { _update.value = it }
                }
            }.getOrNull()
            if (report != null) {
                if (report.needsRepair && graph.settings.current.autoRepair) {
                    val stopper = Stopper()
                    runCatching { exclusive(t(R.string.op_repair), stopper = stopper) { repairNow(it, stopper, close = false) } }
                } else if (report.crashing.isNotEmpty() && !report.versionChanged && !report.apkChanged) {
                    // Reapplying after a game update is the player's to decide. Files the game dies on are not.
                    val files = graph.library.chosen().filter { it.id in report.crashing }.mapNotNullTo(HashSet()) { it.info.file.logical?.lowercase() }
                    runCatching {
                        exclusive(t(R.string.op_repair)) { progress ->
                            val session = graph.games.session(askPermission = false)
                            graph.engine.sync(session, graph.library.chosen(), progress = progress, targets = files).also { graph.hd.enqueue(it.hdWaiting) }
                            _update.value = graph.engine.check(session, graph.library.chosen())
                        }
                    }.onFailure { graph.log.warn("Repair before launch · ${it.message}", "Check") }
                }
            }
            // What was written above took its time.
            departure = System.nanoTime() + 20_000_000_000L
            graph.hd.makeWay()
            context.startActivity(intent)
        }
    }
}

/** Tracks whether an activity is in front, so results go to a notification otherwise. */
object AppVisibility {
    private val foreground = MutableStateFlow(false)
    var visible: Boolean
        get() = foreground.value
        set(value) { foreground.value = value }

    suspend fun awaitForeground() { foreground.first { it } }
}
