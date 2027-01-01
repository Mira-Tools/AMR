package org.qaqrevival.amr.core

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.qaqrevival.amr.BuildConfig
import org.qaqrevival.amr.R
import org.qaqrevival.amr.catalog.Operator
import org.qaqrevival.amr.catalog.ResourceCatalog
import org.qaqrevival.amr.catalog.Skin
import org.qaqrevival.amr.engine.AppliedState
import org.qaqrevival.amr.engine.UpdateReport
import org.qaqrevival.amr.game.GameIndex
import org.qaqrevival.amr.game.GameServer
import org.qaqrevival.amr.hd.HdEstimate
import org.qaqrevival.amr.hd.HdFigures
import org.qaqrevival.amr.hd.HdMode
import org.qaqrevival.amr.hd.HdScope
import org.qaqrevival.amr.game.GameStatus
import org.qaqrevival.amr.library.ImportItem
import org.qaqrevival.amr.library.ImportSource
import org.qaqrevival.amr.library.ModImporter
import org.qaqrevival.amr.library.LibraryMod
import org.qaqrevival.amr.engine.GameSession
import org.qaqrevival.amr.library.PartRef
import org.qaqrevival.amr.library.operatorInventory
import org.qaqrevival.amr.library.storyInventory
import org.qaqrevival.amr.privileged.AccessManager
import org.qaqrevival.amr.privileged.AccessMode
import org.qaqrevival.amr.privileged.AccessState
import org.qaqrevival.amr.privileged.PorterStatus
import org.qaqrevival.amr.privileged.RemoteEntry
import org.qaqrevival.amr.privileged.ShizukuStatus
import org.qaqrevival.amr.privileged.porterStatus
import org.qaqrevival.amr.ui.AmrController
import org.qaqrevival.amr.ui.AppInfo
import org.qaqrevival.amr.ui.LibraryTools
import org.qaqrevival.amr.work.AppVisibility
import org.qaqrevival.amr.work.HeldImport
import org.qaqrevival.amr.work.ImportRequest
import org.qaqrevival.amr.work.OperationProgress
import org.qaqrevival.amr.work.OperationResult
import org.qaqrevival.amr.work.PasswordRequest
import org.qaqrevival.amr.work.UsableImport
import org.qaqrevival.amr.library.ContentTypes
import org.qaqrevival.amr.library.FileKind
import org.qaqrevival.amr.viewer.PartStill
import org.qaqrevival.amr.viewer.ViewerFile
import org.qaqrevival.amr.viewer.EffectReader
import org.qaqrevival.amr.viewer.OperatorFiles
import org.qaqrevival.amr.unity.assets.BundleContents
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.viewer.ViewerMedia
import org.qaqrevival.amr.viewer.ViewerTarget
import java.io.File
import java.io.IOException

/** The screens' view of [AppGraph]. */
class GraphController(private val graph: AppGraph) : AmrController {
    /** What only an activity can do; set while one exists. */
    interface Host : GraphTools.Host {
        fun pickImport(folder: Boolean)
        fun pickViewerFiles()
        fun pickPreviewImages()
        fun pickLogDestination()
        fun requestNotifications()
    }

    @Volatile var host: Host? = null
        set(value) {
            field = value
            graph.tools.host = value
        }

    private val app get() = graph.app
    private val scope get() = graph.scope

    override val info = AppInfo(
        versionName = BuildConfig.VERSION_NAME,
        versionCode = BuildConfig.VERSION_CODE.toLong(),
        commit = BuildConfig.SOURCE_COMMIT,
        repository = BuildConfig.REPOSITORY,
        androidRelease = Build.VERSION.RELEASE.orEmpty(),
        sdk = Build.VERSION.SDK_INT,
    )

    override val settings: StateFlow<AppSettings> get() = graph.settings.settings
    override val game: StateFlow<GameStatus> get() = graph.games.status
    override val access: StateFlow<AccessState> get() = graph.access.state
    /** The library as it is, but at most twice a second while an import of hundreds of files keeps adding to it. */
    override val mods: StateFlow<List<LibraryMod>> = MutableStateFlow(graph.library.mods.value).also { shown ->
        scope.launch {
            graph.library.mods.collect {
                shown.value = it
                if (graph.operations.importing) kotlinx.coroutines.delay(500)
            }
        }
    }
    override val libraryLoaded: StateFlow<Boolean> get() = graph.library.loaded
    override val upgradeStopped: StateFlow<String?> get() = graph.operations.stopped
    override fun upgradeLibrary() = graph.operations.upgradeLibrary()
    /** The app is to end: the library is the older version's again. */
    val closing: StateFlow<Boolean> get() = graph.operations.closing
    override val operators: StateFlow<List<Operator>> get() = graph.catalog.operators
    override val resources get() = graph.catalog.resources
    override val catalogDate: StateFlow<String> get() = graph.catalog.generatedAt
    override val update: StateFlow<UpdateReport?> get() = graph.operations.update
    override val progress: StateFlow<OperationProgress?> get() = graph.operations.progress
    override val checking: StateFlow<OperationProgress?> get() = graph.operations.checking
    override val results: SharedFlow<OperationResult> get() = graph.operations.results
    override val password: StateFlow<PasswordRequest?> get() = graph.operations.password
    override val found: StateFlow<List<RemoteEntry>?> get() = graph.operations.found
    override val release: StateFlow<AppRelease?> get() = graph.appUpdates.latest
    override val logRevision: StateFlow<Long> get() = graph.log.changes
    override suspend fun logPage(filter: LogFilter, limit: Int) = withContext(Dispatchers.IO) {
        graph.log.read(filter, limit)
    }

    override val applied: StateFlow<AppliedState> = combine(
        graph.operations.progress.map { it == null }.distinctUntilChanged(),
        graph.games.status.map { it.server }.distinctUntilChanged(),
    ) { idle, _ -> idle }
        .filter { it }
        .map { withContext(Dispatchers.IO) { graph.engine.appliedState(graph.games.selectedServer()) } }
        .stateIn(scope, SharingStarted.Eagerly, AppliedState())

    override val held: StateFlow<HeldImport?> get() = graph.operations.held
    override val target get() = graph.operations.target
    override val usable: StateFlow<UsableImport?> get() = graph.operations.usable
    override val redundant: StateFlow<List<LibraryMod>> = graph.library.mods
        .map { mods -> mods.filter { it.inUse && !it.kept && it.info.changesNothing } }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())
    override val absent: StateFlow<List<LibraryMod>> = combine(graph.library.mods, graph.operations.update) { mods, report ->
        val gone = report?.absent.orEmpty().toSet()
        if (gone.isEmpty()) emptyList() else mods.filter { it.inUse && !it.kept && it.id in gone }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    override val visible: Boolean get() = AppVisibility.visible

    private var pendingImport: List<ImportSource> = emptyList()
    private val _importRequest = MutableStateFlow<ImportRequest?>(null)
    override val importRequest: StateFlow<ImportRequest?> = _importRequest.asStateFlow()

    private val _notificationsGranted = MutableStateFlow(notificationsAllowed())
    override val notificationsGranted: StateFlow<Boolean> = _notificationsGranted.asStateFlow()

    private val _language = MutableStateFlow(AppLanguages.current(app))
    override val language: StateFlow<AppLanguage> = _language.asStateFlow()
    override val languageSupported: Boolean get() = AppLanguages.supported
    override val rootLikely: Boolean by lazy { AccessManager.rootLikelyAvailable() }

    private fun notificationsAllowed(): Boolean = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** Called when the activity comes to the front. */
    fun onResume() {
        _notificationsGranted.value = notificationsAllowed()
        _language.value = AppLanguages.current(app)
        scope.launch {
            graph.games.refresh()
            graph.operations.checkForUpdates()
            graph.appUpdates.check()
        }
    }

    fun onNotificationPermissionResult() {
        _notificationsGranted.value = notificationsAllowed()
    }

    override fun operator(id: String): Operator? = graph.catalog.operator(id)
    override fun skin(id: String): Skin? = graph.catalog.skin(id)?.second
    override fun preview(modId: String, name: String): File = graph.library.previewOf(modId, name)
    override fun shizukuStatus(): ShizukuStatus = graph.access.shizukuStatus()
    override suspend fun porterStatus(): PorterStatus = porterStatus(app)

    override fun openAccessManager(mode: AccessMode) {
        val packageName = when (mode) {
            AccessMode.PORTER -> "eu.darken.porter"
            AccessMode.SHIZUKU -> AccessManager.SHIZUKU_PACKAGE
            AccessMode.ROOT -> return
        }
        val intent = app.packageManager.getLaunchIntentForPackage(packageName)
        if (intent == null || runCatching { app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isFailure) {
            openUrl(if (mode == AccessMode.PORTER) "https://porter.darken.eu/setup" else "https://github.com/thedjchi/Shizuku/wiki")
        }
    }

    // ---- viewer --------------------------------------------------------------------------------

    override val media: ViewerMedia get() = graph.media
    private val _picked = MutableStateFlow<List<ViewerFile>>(emptyList())
    override val picked: StateFlow<List<ViewerFile>> = _picked.asStateFlow()

    override fun pickViewerFiles() {
        host?.pickViewerFiles()
    }

    /** Files chosen in the picker; they are read from the provider when shown, never copied. */
    fun onViewerFilesPicked(uris: List<Uri>) {
        if (uris.isEmpty()) return
        _picked.value = uris.map { uri ->
            var name = uri.lastPathSegment?.substringAfterLast('/') ?: "bundle"
            var size = 0L
            runCatching {
                app.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        c.getString(0)?.let { name = it }
                        size = c.getLong(1)
                    }
                }
            }
            ViewerFile(uri.toString(), name, ContentTypes.OTHER, size) {
                withContext(Dispatchers.IO) {
                    app.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IOException(name)
                }
            }
        }
    }

    private fun effectReader(session: org.qaqrevival.amr.engine.GameSession, logical: String, original: Boolean): EffectReader? {
        if (!logical.startsWith("skinpack/token_")) return null
        val links = resources.effects
        return { targets ->
            var found: BundleContents? = null
            for (key in targets.mapNotNull(links::get).distinct()) {
                val info = session.index.resolve(key) ?: continue
                val bytes = withContext(Dispatchers.IO) { if (original) pristine(session, info) else session.originals.read(info) } ?: continue
                found = BundleContents.effectImages(BundleFile.read(bytes), targets)
                if (found != null) break
            }
            found
        }
    }

    override suspend fun viewerFiles(target: String): List<ViewerFile> = when {
        target.startsWith(ViewerTarget.MOD) -> {
            val info = graph.library.get(target.removePrefix(ViewerTarget.MOD))?.info
            listOfNotNull(info?.file?.takeIf { it.kind == FileKind.BUNDLE }?.let { file ->
                ViewerFile("${info.id}/${file.path}", file.logical ?: file.origin.ifEmpty { file.path }, ContentTypes.classify(file.logical),
                    file.size, file.delta.orEmpty().toSet(), textureOnly = file.textureOnly, local = { graph.library.viewerContents(info) },
                    revision = file.sha1,
                    still = info.previews.firstOrNull { it.startsWith("render") }?.let { graph.library.previewOf(info.id, it) },
                    original = file.logical?.let { logical -> suspend {
                        withContext(Dispatchers.IO) {
                            val session = graph.games.current()
                            session.index.resolve(logical)?.takeIf { it.size <= 48L * 1024 * 1024 }?.let { pristine(session, it) }
                        }
                    } }) {
                    withContext(Dispatchers.IO) { graph.library.fileOf(info).readBytes() }
                }
            })
        }
        target.startsWith(ViewerTarget.GAME) -> gameFiles(target.removePrefix(ViewerTarget.GAME))
        target.startsWith(ViewerTarget.BUNDLE) -> {
            val session = graph.games.current()
            val info = session.index.resolve(target.removePrefix(ViewerTarget.BUNDLE))
            withContext(Dispatchers.IO) {
                listOfNotNull(info?.takeIf { session.originals.has(it) }?.let { found ->
                    val logical = found.logical.lowercase()
                    ViewerFile("game/$logical", logical, ContentTypes.classify(logical), found.size, gameEdits(session, found),
                        effects = effectReader(session, logical, false), revision = found.md5) {
                        withContext(Dispatchers.IO) { session.originals.read(found) ?: throw IOException(logical) }
                    }
                })
            }
        }
        target.startsWith(ViewerTarget.BEFORE) -> {
            val session = graph.games.current()
            val logical = target.removePrefix(ViewerTarget.BEFORE)
            listOfNotNull(session.index.resolve(logical)?.let { info ->
                ViewerFile("before/$logical", logical, ContentTypes.classify(logical), info.size) {
                    withContext(Dispatchers.IO) { graph.engine.beforeEnhancement(session, info) ?: throw IOException(logical) }
                }
            })
        }
        target.startsWith(ViewerTarget.ORIGINAL) -> {
            val session = graph.games.current()
            val info = session.index.resolve(target.removePrefix(ViewerTarget.ORIGINAL))
            withContext(Dispatchers.IO) {
                listOfNotNull(info?.takeIf { session.originals.has(it) }?.let { found ->
                    val logical = found.logical.lowercase()
                    ViewerFile("original/$logical", logical, ContentTypes.classify(logical), found.size,
                        effects = effectReader(session, logical, true), revision = found.md5) {
                        withContext(Dispatchers.IO) { pristine(session, found) ?: throw IOException(logical) }
                    }
                })
            }
        }
        else -> _picked.value
    }

    /**
     * The game's own copy of [info]: the file in the game while no mod is laid over it, else the
     * copy saved before the first one was. Looked up when read, so a switch made meanwhile counts.
     */
    private fun pristine(session: org.qaqrevival.amr.engine.GameSession, info: org.qaqrevival.amr.game.AbInfo): ByteArray? {
        return graph.engine.pristineOriginal(session, info, preview = true)
    }

    override suspend fun partThumbnail(modId: String?, logical: String, key: String): File? {
        if (modId != null) {
            val mod = graph.library.get(modId) ?: return null
            val file = mod.info.file.takeIf { it.kind == FileKind.BUNDLE } ?: return null
            // Animated artwork and a story portrait are the whole bundle: the still drawn at import is this picture.
            if (key.startsWith("dynamic:") || key.startsWith("story:")) {
                mod.info.previews.firstOrNull { it.startsWith("render") }?.let { name -> graph.library.previewOf(modId, name).takeIf { it.isFile }?.let { return it } }
            }
            val source = graph.library.fileOf(mod.info)
            return graph.partThumbnails.get("mod|$modId|${file.sha1}|${source.length()}", key) { graph.library.openPreview(mod.info) }
        }
        // A thumbnail never asks for access; the rows keep their icons until the game can be read.
        val session = graph.games.sessions.value ?: runCatching { graph.games.session(askPermission = false) }.getOrNull() ?: return null
        if (key == PartStill.FILE) {
            val theme = PartStill.themeId(logical)
            if (theme != null) partThumbnail(null, PartStill.THEME_GALLERY, "theme:$theme")?.let { return it }
        }
        val info = session.index.resolve(logical) ?: return null
        val original = applied.value.bundles[logical.lowercase()]?.takeIf { info.lists(it.outputMd5) }?.originalMd5 ?: info.md5
        val effects = effectReader(session, logical, true)
        val stamp = "game|${session.server.packageName}|$original" + if (effects == null) "" else "|effects:${session.index.versionId}"
        return graph.partThumbnails.get(stamp, key, effects) { pristine(session, info)?.let { BundleFile.read(it) } }
    }

    private suspend fun gameEdits(session: org.qaqrevival.amr.engine.GameSession, info: org.qaqrevival.amr.game.AbInfo): Set<Long> {
        val record = applied.value.takeIf { it.server == session.server.packageName }?.bundles?.get(info.logical.lowercase())
            ?: return emptySet()
        if (record.layers.isEmpty()) return emptySet()
        return withContext(Dispatchers.IO) {
            try {
                graph.engine.visibleEdits(session, info, record)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                emptySet() // An unresolved mark must not hide the actual preview.
            }
        }
    }

    /** The game's bundles of one operator, in the order the viewer lists them. */
    private suspend fun gameFiles(operatorId: String): List<ViewerFile> {
        val session = graph.games.current()
        return gameInfos(session, operatorId).map { (logical, info) ->
            ViewerFile("game/$logical", logical, ContentTypes.classify(logical), info.size, gameEdits(session, info),
                revision = info.md5) {
                withContext(Dispatchers.IO) { session.originals.read(info) ?: throw IOException(logical) }
            }
        }
    }

    // Scope all derived lists to the actual resource listing. A download can
    // replace it without changing versionId, even while an older read is in flight.
    private class GameViews(val index: GameIndex) {
        val subjects by lazy { index.logicalPaths.groupBy(ContentTypes::classify) }
        val fallback = java.util.concurrent.ConcurrentHashMap<String, List<PartRef>>()
        val operatorFileLock = kotlinx.coroutines.sync.Mutex()
        var operatorFiles: OperatorFiles? = null
        val storyLock = kotlinx.coroutines.sync.Mutex()
        @Volatile var stories: Stories? = null
        val rosterLock = kotlinx.coroutines.sync.Mutex()
        @Volatile var roster: Roster? = null
    }

    @Volatile private var currentViews: GameViews? = null

    private fun views(session: GameSession): GameViews {
        currentViews?.takeIf { it.index === session.index }?.let { return it }
        return synchronized(this) {
            currentViews?.takeIf { it.index === session.index } ?: GameViews(session.index).also {
                if (graph.games.sessions.value?.index === session.index) currentViews = it
            }
        }
    }

    private suspend fun gameInfos(session: GameSession, operatorId: String): List<Pair<String, org.qaqrevival.amr.game.AbInfo>> {
        val ids = graph.catalog.operator(operatorId)?.resourceIds ?: setOf(operatorId)
        val portraits = graph.catalog.resources.portraitOwners
        return withContext(Dispatchers.IO) {
            val view = views(session)
            val files = view.operatorFileLock.withLock {
                view.operatorFiles?.takeIf { it.portraitOwners === portraits }
                    ?: OperatorFiles(session.index.logicalPaths, portraits).also { view.operatorFiles = it }
            }
            // Downloaded voice languages can change without a new game manifest.
            val infos = files.forOperator(operatorId, ids).mapNotNull(session.index::resolve)
            session.originals.available(infos).map { it.logical.lowercase() to it }
        }
    }

    override suspend fun gameSubjects(types: Set<String>): List<String> {
        if (types.isEmpty()) return emptyList()
        // Never asks for access: the list shows the files mods were made for until the game can be read.
        val session = graph.games.sessions.value ?: runCatching { graph.games.session(askPermission = false) }.getOrNull() ?: return emptyList()
        return withContext(Dispatchers.Default) {
            val subjects = views(session).subjects
            types.flatMap { subjects[it].orEmpty() }
        }
    }

    // A device catalogue can replace the bundled one without a game update.
    private class Stories(val catalog: ResourceCatalog, val parts: Map<String, List<PartRef>>)

    private suspend fun storyParts(session: GameSession, id: String): List<PartRef> = withContext(Dispatchers.Default) {
        val view = views(session)
        view.storyLock.withLock {
            view.stories?.takeIf { it.catalog === resources }?.let { return@withLock it.parts[id].orEmpty() }
            val keys = graph.deviceCatalog.parts(session) ?: return@withLock emptyList()
            val catalog = resources
            val parts = storyInventory(catalog, session.index.logicalPaths, keys)
            view.stories = Stories(catalog, parts)
            parts[id].orEmpty()
        }
    }

    private class Roster(
        val operators: List<Operator>, val portraits: Map<String, String>, val parts: Map<String, List<PartRef>>,
    )

    private fun GameViews.readyRoster(): Roster? = roster?.takeIf {
        it.operators === operators.value && it.portraits === resources.portraitOwners
    }

    private suspend fun inventory(session: GameSession): Roster? = withContext(Dispatchers.Default) {
        val view = views(session)
        view.rosterLock.withLock {
            view.readyRoster()?.let { return@withLock it }
            val list = operators.value
            if (list.isEmpty()) return@withLock null
            val keys = graph.deviceCatalog.parts(session) ?: return@withLock null
            val portraits = resources.portraitOwners
            val parts = operatorInventory(list, portraits, session.index.logicalPaths, keys)
            Roster(list, portraits, parts).also { view.roster = it }
        }
    }

    init {
        graph.tools.offer = ::offerImport
        graph.tools.offered = { importRequest.value != null }
        // Start as soon as the game and character list are available, before scrolling.
        scope.launch {
            combine(graph.games.sessions, operators) { session, _ -> session }.collect { session ->
                if (session != null) inventory(session)
            }
        }
    }

    override fun cachedGameParts(target: String): List<PartRef>? {
        val session = graph.games.sessions.value ?: return null
        val status = game.value
        if (status.server != session.server || status.versionId != session.index.versionId) return null
        val view = currentViews?.takeIf { it.index === session.index } ?: return null
        if (target.startsWith(ViewerTarget.STORY)) {
            return view.stories?.takeIf { it.catalog === resources }?.let { it.parts[target.removePrefix(ViewerTarget.STORY)].orEmpty() }
        }
        if (target.startsWith(ViewerTarget.GAME)) {
            view.readyRoster()?.parts?.get(target.removePrefix(ViewerTarget.GAME))?.let { return it }
        }
        return view.fallback[target]
    }

    // Rows can appear before the first session is ready. Refresh also when a download
    // replaces a packaged file without changing the game version.
    override fun apkOnly(logical: String) = graph.games.sessions.map { session ->
        val status = game.value
        if (session == null || session.server != status.server || session.index.versionId != status.versionId) return@map false
        val info = session.index.resolve(logical) ?: return@map false
        withContext(Dispatchers.IO) {
            try {
                session.originals.apkOnly(info)
            } catch (_: IOException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }
    }.distinctUntilChanged()

    override suspend fun gameParts(target: String): List<PartRef> {
        // Never ask for access when listing the operator cards.
        val status = game.value
        val session = graph.games.sessions.value?.takeIf { it.server == status.server && it.index.versionId == status.versionId }
            ?: runCatching { graph.games.session(askPermission = false) }.getOrNull() ?: return emptyList()
        if (target.startsWith(ViewerTarget.STORY)) {
            return runCatching { storyParts(session, target.removePrefix(ViewerTarget.STORY)) }.getOrNull().orEmpty()
        }
        if (!target.startsWith(ViewerTarget.GAME)) return emptyList()
        val operatorId = target.removePrefix(ViewerTarget.GAME)
        inventory(session)?.parts?.get(operatorId)?.let { return it }
        val view = views(session)
        view.fallback[target]?.let { return it }
        return runCatching {
            val splittable = setOf(ContentTypes.ORIGINAL, ContentTypes.SKIN, ContentTypes.DYNAMIC, ContentTypes.STORY)
            val applied = withContext(Dispatchers.IO) { graph.engine.appliedState(session.server) }
            var complete = true
            val parts = gameInfos(session, operatorId).filter { ContentTypes.classify(it.first) in splittable }.flatMap { (logical, info) ->
                val original = applied.bundles[logical]?.takeIf { info.lists(it.outputMd5) }?.originalMd5 ?: info.md5
                val keys = graph.parts.original("${session.server.packageName}|$original", logical) { pristine(session, info) }
                if (keys == null) complete = false
                keys.orEmpty().map { PartRef(logical, it) }
            }
            // A bundle that could not be read is asked for again next time.
            if (complete && parts.isNotEmpty()) view.fallback[target] = parts
            parts
        }.getOrDefault(emptyList())
    }

    override fun refresh() {
        graph.games.invalidate()
        scope.launch {
            graph.games.refresh()
            graph.operations.checkForUpdates()
        }
    }

    override fun launchGame() = graph.operations.launchGame()
    override fun repair() = graph.operations.repair()
    override fun restoreAll() = graph.operations.restoreAll()
    override fun setTextureQuality(scope: QualityScope, enabled: Boolean) = graph.operations.setTextureQuality(scope, enabled)
    override fun stop() = graph.operations.stop()

    override val hd get() = graph.hd.status
    override fun setHdMode(mode: HdMode) {
        scope.launch {
            graph.settings.setHdMode(mode)
            // Pages of the other model stay until the new ones are there.
            runCatching { graph.hd.resume() }
        }
    }
    override fun setHdCacheLimit(gigabytes: Int) {
        scope.launch {
            graph.settings.setHdCache(gigabytes)
            withContext(Dispatchers.IO) { graph.hd.store.trim() }
        }
    }
    override suspend fun hdCacheSize(): Long = withContext(Dispatchers.IO) { graph.hd.store.size() }
    override suspend fun clearHdCache() = withContext(Dispatchers.IO) {
        graph.hd.store.clear()
        graph.hd.dropReady()
    }
    override suspend fun hdEstimate(scope: HdScope): Result<HdEstimate> = runCatching {
        val (files, size) = graph.operations.hdFiles(scope)
        withContext(Dispatchers.IO) {
            HdFigures.estimate(files.size, size, graph.hd.speed(), java.io.File(org.qaqrevival.amr.game.GamePaths(graph.games.selectedServer()).storageRoot).usableSpace)
        }
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    override fun startHd(scope: HdScope, charging: Boolean) {
        this.scope.launch {
            runCatching { graph.operations.hdFiles(scope).first }
                .onSuccess { graph.hd.enqueue(it, charging) }
                .onFailure { graph.log.error("HD", it, "HD") }
        }
    }
    override fun stopHd() = graph.hd.stop()
    override suspend fun enlarge(job: org.qaqrevival.amr.unity.hd.HdJob, progress: (Float) -> Unit): Result<Unit> = try {
        if (graph.hd.compute(job, progress)) Result.success(Unit) else Result.failure(IOException("stopped"))
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        graph.log.error("HD · ${job.color.width}×${job.color.height}", e, "HD")
        Result.failure(e)
    }

    override fun pickImport(folder: Boolean) {
        host?.pickImport(folder)
    }

    override fun scanDownloads() = graph.operations.scanDownloads()

    override fun importFound(paths: List<String>) {
        graph.operations.clearFound()
        offerImport(paths.map { ImportSource.Remote(it) })
    }

    /** Asks what to call the mods of [sources]; the import starts once that is answered. */
    fun offerImport(sources: List<ImportSource>) {
        if (sources.isEmpty()) return
        scope.launch {
            // An archive AMR wrote brings its names along.
            val named = withContext(Dispatchers.IO) { graph.importer.joined(graph.tools.takePacks(sources).map(graph.importer::named)) }
            if (named.isEmpty()) return@launch
            pendingImport = named
            _importRequest.value = ImportRequest(named.map { it.name }, named.map(ModImporter::defaultTitle))
        }
    }

    override fun confirmImport(names: List<String>) {
        val sources = pendingImport
        cancelImport()
        if (sources.isNotEmpty()) graph.operations.import(sources.mapIndexed { i, source -> ImportItem(source, names.getOrNull(i).orEmpty()) })
    }

    override fun cancelImport() {
        pendingImport = emptyList()
        _importRequest.value = null
    }

    override fun answerHeld(import: Boolean) = graph.operations.answerHeld(import)

    override fun answerUsable(use: Boolean) = graph.operations.answerUsable(use)
    override fun answerTarget(chosen: Set<Int>) = graph.operations.answerTarget(chosen)

    override suspend fun replacedMods() = graph.library.replaced()
    override suspend fun restoreReplaced(key: String) {
        runCatching { graph.library.restoreReplaced(key) }.onFailure { graph.log.error(key, it, "MOD") }
    }
    override suspend fun deleteReplaced(keys: Collection<String>) = graph.library.deleteReplaced(keys)

    override fun keep(ids: Collection<String>) {
        if (ids.isNotEmpty()) scope.launch { graph.library.keep(ids) }
    }

    override fun dismissFound() = graph.operations.clearFound()
    override fun answerPasswords(answers: Map<Int, String>) = graph.operations.answerPasswords(answers)

    override fun choose(use: Collection<String>, drop: Collection<String>) = graph.operations.choose(use, drop)

    override val tools: LibraryTools get() = graph.tools

    private var imagePick: CompletableDeferred<List<String>>? = null

    override suspend fun pickPreviewImages(): List<String> {
        val activity = host ?: return emptyList()
        if (imagePick != null) return emptyList()
        val pending = CompletableDeferred<List<String>>()
        imagePick = pending
        return try {
            activity.pickPreviewImages()
            pending.await()
        } finally {
            imagePick = null
        }
    }

    fun onPreviewImages(uris: List<Uri>) {
        imagePick?.complete(uris.filter { it.scheme == "content" }.map { it.toString() })
    }

    override suspend fun edit(id: String, name: String, description: String, previews: List<String>) {
        try {
            graph.importer.edit(id, name, description, previews)
        } catch (e: Exception) {
            graph.log.error("$name\n${graph.library.dir(id)}", e, "MOD")
            throw e
        }
    }

    override fun refreshMod(id: String) = graph.operations.refreshMod(id)

    override fun delete(ids: Collection<String>, part: PartRef?) {
        if (ids.isNotEmpty()) graph.operations.delete(ids, part)
    }

    override val operatorClicks get() = graph.settings.operatorClicks
    override fun recordOperatorClick(id: String) {
        scope.launch { graph.settings.recordOperatorClick(id) }
    }

    override fun toggleFavorite(operatorId: String) {
        scope.launch { graph.settings.toggleFavorite(operatorId) }
    }

    override fun toggleHidden(operatorId: String) {
        scope.launch { graph.settings.toggleHidden(operatorId) }
    }

    override fun setAccessMode(mode: AccessMode?) {
        scope.launch {
            graph.settings.setAccessMode(mode)
            // Enabling auto keeps the service the user just verified.
            if (graph.access.current == null || (mode != null && (graph.access.state.value as? AccessState.Ready)?.mode != mode)) {
                graph.access.disconnect()
            }
            graph.games.refresh()
            graph.operations.checkForUpdates()
        }
    }

    override fun connect(mode: AccessMode) {
        scope.launch {
            graph.settings.setAccessMode(mode)
            runCatching { graph.access.connect(mode) }
            graph.settings.setOnboarded()
            graph.games.refresh()
            graph.operations.checkForUpdates()
        }
    }

    override fun setServer(server: GameServer) {
        scope.launch {
            graph.settings.setServer(server.packageName)
            graph.games.refresh()
            graph.operations.checkForUpdates()
        }
    }

    override fun setWhileRunning(value: WhileRunning) { scope.launch { graph.settings.setWhileRunning(value) } }
    override fun setBackgroundCheck(value: Boolean) { scope.launch { graph.settings.setBackgroundCheck(value) } }
    override fun setCheckInterval(hours: Int) { scope.launch { graph.settings.setCheckInterval(hours) } }
    override fun setAutoRepair(value: Boolean) { scope.launch { graph.settings.setAutoRepair(value) } }
    override fun setTheme(mode: ThemeMode) { scope.launch { graph.settings.setTheme(mode) } }
    override fun setGlass(value: Boolean) { scope.launch { graph.settings.setGlass(value) } }
    override fun setOnlineImages(value: Boolean) { scope.launch { graph.settings.setOnlineImages(value) } }
    override fun setRepeatAnimations(value: Boolean) { scope.launch { graph.settings.setRepeatAnimations(value) } }
    override fun setKeepBackups(count: Int) { scope.launch { graph.settings.setKeepBackups(count) } }
    override fun setScanFolders(folders: Set<String>) { scope.launch { graph.settings.setScanFolders(folders) } }

    override fun setLanguage(language: AppLanguage) {
        scope.launch { graph.log.info("language → $language", app.getString(R.string.logs_settings)) }
        AppLanguages.apply(app, language)
        _language.value = language
    }

    override suspend fun clearBackups(): Long = withContext(Dispatchers.IO) {
        val freed = graph.operations.clearBackups()
        graph.log.info(app.getString(R.string.log_backups_cleared, formatBytes(freed)))
        freed
    }

    override fun restoreLibrary() = graph.operations.restoreLibrary()

    override suspend fun deleteLibraryBackup() = withContext(Dispatchers.IO) {
        val size = graph.upgrade.size()
        graph.upgrade.delete()
        graph.log.info(app.getString(R.string.log_library_backup_deleted, formatBytes(size)))
    }

    override suspend fun refreshCatalog(): Result<Int> = runCatching {
        graph.deviceCatalog.sync(graph.games.session())
    }.onSuccess {
        graph.settings.setCatalogUpdated(System.currentTimeMillis())
        graph.log.info(app.getString(R.string.log_catalog_updated, it))
    }.onFailure { graph.log.error(app.getString(R.string.log_catalog_failed), it) }

    override suspend fun checkAppUpdate(): Result<AppRelease?> = graph.appUpdates.check(force = true)
        .onFailure { graph.log.warn(app.getString(R.string.log_app_update_failed, it.message.orEmpty())) }

    override fun installAppUpdate(release: AppRelease) {
        if (release != graph.appUpdates.latest.value || !graph.appUpdates.hasUpdate) return
        if (!release.canInstallOver(info.versionName)) openUrl(release.pageUrl)
        else graph.operations.installAppUpdate(release)
    }

    override suspend fun unseenUpdates(): List<VersionChanges> = withContext(Dispatchers.IO) {
        try {
            val version = info.versionName.substringBefore('-')
            val seen = graph.settings.updatesSeen()
            if (seen == version) return@withContext emptyList()
            @Suppress("DEPRECATION")
            val pkg = app.packageManager.getPackageInfo(app.packageName, 0)
            val upgraded = pkg.lastUpdateTime > pkg.firstInstallTime
            val previous = seen ?: if (upgraded) graph.log.lastBuildBefore(pkg.lastUpdateTime) else null
            val changes = UpdateHistory.since(previous, version, upgraded)
            if (changes.isEmpty()) graph.settings.markUpdatesSeen(version)
            changes
        } catch (e: IOException) {
            graph.log.warn("Cannot load recent updates: ${e.message}")
            emptyList()
        }
    }

    override fun dismissUpdates() {
        scope.launch(Dispatchers.IO) {
            try {
                graph.settings.markUpdatesSeen(info.versionName.substringBefore('-'))
            } catch (e: IOException) {
                graph.log.warn("Cannot save viewed version: ${e.message}")
            }
        }
    }

    override fun clearLogs() {
        scope.launch(Dispatchers.IO) {
            runCatching { graph.log.clear() }.onFailure { notifyLogError(it) }
        }
    }

    override fun setLogDays(days: Int) {
        scope.launch { runCatching { graph.settings.setLogDays(days) }.onFailure { notifyLogError(it) } }
    }

    override fun copyText(text: String) {
        val clip = android.content.ClipData.newPlainText("AMR", text)
        clip.description.extras = android.os.PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        app.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(clip)
        if (Build.VERSION.SDK_INT < 33) android.widget.Toast.makeText(app, R.string.logs_copied, android.widget.Toast.LENGTH_SHORT).show()
    }

    private var pendingExport: LogFilter? = null
    override fun exportLogs(filter: LogFilter) {
        val activity = host ?: return
        pendingExport = filter
        runCatching { activity.pickLogDestination() }.onFailure {
            pendingExport = null
            notifyLogError(it)
        }
    }

    fun onLogDestination(uri: Uri?) {
        val filter = pendingExport ?: return
        pendingExport = null
        if (uri == null) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                val stream = app.contentResolver.openOutputStream(uri, "wt") ?: throw java.io.IOException("No output stream")
                stream.bufferedWriter().use { graph.log.export(filter, it) }
            }.onSuccess {
                withContext(Dispatchers.Main) { android.widget.Toast.makeText(app, R.string.logs_saved, android.widget.Toast.LENGTH_SHORT).show() }
            }.onFailure { notifyLogError(it) }
        }
    }

    private fun notifyLogError(error: Throwable) {
        scope.launch(Dispatchers.Main) {
            android.widget.Toast.makeText(app, app.getString(R.string.logs_failed, error.message.orEmpty()), android.widget.Toast.LENGTH_LONG).show()
        }
    }

    override fun openUrl(url: String) {
        runCatching {
            app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { graph.log.warn(url) }
    }

    override fun openNotificationSettings() {
        runCatching {
            app.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    override fun requestNotifications() {
        host?.requestNotifications()
    }
}
