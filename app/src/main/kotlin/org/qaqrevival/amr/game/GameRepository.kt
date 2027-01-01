package org.qaqrevival.amr.game

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.qaqrevival.amr.R
import org.qaqrevival.amr.core.SettingsRepository
import org.qaqrevival.amr.engine.GameSession
import org.qaqrevival.amr.privileged.AccessManager
import org.qaqrevival.amr.privileged.AccessState
import org.qaqrevival.amr.privileged.RemoteFs
import java.io.IOException

class GameRepository(
    private val context: Context,
    private val settings: SettingsRepository,
    private val access: AccessManager,
) {
    private val _status = MutableStateFlow(GameStatus())
    val status: StateFlow<GameStatus> = _status.asStateFlow()

    /** A fresh listing is also the trigger for read-only, asynchronous catalog maintenance. */
    private val _sessions = MutableStateFlow<GameSession?>(null)
    val sessions = _sessions.asStateFlow()

    /** The lists were read since anything here last touched the game. */
    @Volatile private var fresh = false

    /** After an operation, an error, or a return to the app the next reader looks at the game's lists again. */
    fun invalidate() {
        fresh = false
    }

    /** The open client for looking at things: previews and lists ask many times over and must not ask the system each time. */
    suspend fun current(askPermission: Boolean = true): GameSession =
        _sessions.value?.takeIf { fresh && it.server == selectedServer() } ?: session(askPermission)

    private val indexLock = Mutex()
    private var cachedIndex: Pair<Long, GameIndex>? = null

    fun selectedServer(): GameServer =
        settings.current.server?.let(GameServer::of)
            ?: _status.value.installed.ifEmpty { GameInstalls.find(context) }.firstOrNull()?.server
            ?: GameServer.OFFICIAL

    /** The same before the settings have been read. */
    suspend fun savedServer(): GameServer =
        settings.savedServer()?.let(GameServer::of) ?: GameInstalls.find(context).firstOrNull()?.server ?: GameServer.OFFICIAL

    private fun refreshInstalled(): GameStatus {
        val installed = GameInstalls.find(context)
        val server = settings.current.server?.let(GameServer::of) ?: installed.firstOrNull()?.server ?: GameServer.OFFICIAL
        return _status.updateAndGet { it.copy(installed = installed, server = server) }
    }

    suspend fun remote(askPermission: Boolean = true): RemoteFs = RemoteFs(access.connect(askPermission = askPermission))

    /** Opens the selected client; fails with a readable message. */
    suspend fun session(askPermission: Boolean = true): GameSession = withContext(Dispatchers.IO) {
        val clients = refreshInstalled()
        val server = checkNotNull(clients.server)
        val installed = clients.game
            ?: throw IOException(context.getString(R.string.error_not_installed, context.getString(server.label)))
        val fs = remote(askPermission)
        val paths = GamePaths(server)
        // Startup, the update worker and a first preview can request the same multi-MB lists at once.
        val index = indexLock.withLock {
            val (hot, stored) = fs.statMany(listOf(paths.hotUpdateList, paths.persistentResList))
            val files = ListFiles(hot ?: throw IOException(context.getString(R.string.error_no_resource_list)), stored)
            cachedIndex?.takeIf { it.first == installed.lastUpdated && it.second.files == files }?.second
                ?: GameIndex.load(fs, files).also { cachedIndex = installed.lastUpdated to it }
        }
        val running = runCatching { fs.isRunning(server.packageName) }.getOrDefault(false)
        _status.update { it.copy(server = server, versionId = index.versionId, bundleCount = index.size, running = running, error = null) }
        val originals = _sessions.value?.takeIf { it.installed == installed }?.originals?.reconnect(fs)
            ?: OriginalSource(fs, paths, installed.apkPath)
        GameSession(server, installed, fs, index, paths, originals).also {
            fresh = true
            _sessions.value = it
        }
    }

    /**
     * Re-reads the installed clients and, when access is already available (or has never been
     * tried), the resource version. The user retries refused requests from the access page.
     */
    suspend fun refresh() {
        val state = access.state.value
        val error = when (state) {
            is AccessState.Unavailable -> state.reason
            is AccessState.NeedsPermission -> context.getString(R.string.access_needs_permission, state.label)
            else -> null
        }
        if (error != null) {
            refreshInstalled()
            _status.update { it.copy(error = error) }
            return
        }
        runCatching { session(askPermission = false) }.onFailure { error ->
            _status.update { it.copy(error = error.message) }
        }
    }

    fun clearError() = _status.update { it.copy(error = null) }
}
