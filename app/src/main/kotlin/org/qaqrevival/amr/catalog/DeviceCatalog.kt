package org.qaqrevival.amr.catalog

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import org.qaqrevival.amr.core.AppJson
import org.qaqrevival.amr.core.OperationLog
import org.qaqrevival.amr.core.writeAtomically
import org.qaqrevival.amr.engine.GameSession
import org.qaqrevival.amr.game.AbInfo
import org.qaqrevival.amr.game.GameIndex
import org.qaqrevival.amr.game.GameRepository
import org.qaqrevival.amr.game.GameServer
import org.qaqrevival.amr.library.ModLibrary
import java.io.File

/** Serialize cache changes, never block startup on a device permission request or index rebuild. */
@OptIn(ExperimentalSerializationApi::class)
class DeviceCatalog(
    private val directory: File,
    private val games: GameRepository,
    private val catalog: CharacterCatalog,
    private val library: ModLibrary,
    private val log: OperationLog,
) {
    private val mutex = Mutex()
    private var server: GameServer? = null
    private var activeRevision: String? = null
    private var manifest: Pair<GameServer, CatalogPlan>? = null
    private var listing: GameIndex? = null

    private fun cache(server: GameServer) = File(directory, "${server.packageName}/index-v1.json")

    /** Load a small cache before the library's normal metadata read. No second mod pass. */
    suspend fun prepare() = withContext(Dispatchers.IO) {
        mutex.withLock { select(games.selectedServer()) }
    }

    private fun load(server: GameServer) = runCatching {
        cache(server).takeIf { it.isFile }?.inputStream()?.use { AppJson.decodeFromStream(DeviceIndex.serializer(), it) }
    }.onFailure { log.warn("Catalog cache: ${it.message}", "Catalog") }.getOrNull()

    private suspend fun select(next: GameServer) {
        if (next == server) return
        val cached = load(next)
        synchronized(this) {
            manifest = cached?.plan?.takeIf { it.parts != null }?.let { next to it }
        }
        if (cached != null) {
            catalog.useDevice(cached.materialize(catalog.bundledResources, catalog.fallbackOperators), cached.version)
        } else catalog.useFallback()
        library.configure(catalog.operators.value, catalog.resources, null)
        listing = null
        activeRevision = cached?.takeIf { it.plan.parts != null }?.revision
        server = next
    }

    private fun read(session: GameSession, info: AbInfo): ByteArray? {
        check(!info.pendingDownload && info.md5.equals(info.storedMd5, true)) { "Pending download: ${info.logical}" }
        return session.originals.read(info)?.also {
            check(info.size <= 0L || it.size.toLong() == info.size) { "Incomplete download: ${info.logical}" }
        }
    }

    // The roster can arrive before script indexing finishes. They share one
    // manifest read, without making the first card wait for all the game tables.
    @Synchronized
    private fun plan(session: GameSession, info: AbInfo): CatalogPlan {
        val stamp = info.catalogStamp()
        manifest?.takeIf { it.first == session.server && it.second.manifest == stamp }?.let { return it.second }
        return CatalogPlan.read(stamp, checkNotNull(read(session, info))).also { manifest = session.server to it }
    }

    internal suspend fun parts(session: GameSession): Map<String, List<String>>? = withContext(Dispatchers.IO) {
        if (session.index.manifestName == null) return@withContext null
        runCatching { plan(session, session.index.manifestInfo()).parts }.getOrNull()
    }

    /** Check on resume, permission grant, switches and background game-version checks.
     * If a download is incomplete, keep the last complete index and retry on the next session. */
    suspend fun observe() {
        combine(games.status.map { it.server }.distinctUntilChanged(), games.sessions) { selected, session ->
            selected to session
        }.collect { (selected, session) ->
            try {
                if (selected != null && session?.server == selected) sync(session)
                else if (selected != null) withContext(Dispatchers.IO) {
                    mutex.withLock { if (games.selectedServer() == selected) select(selected) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error("Catalog ${selected?.packageName}", e, "Catalog")
            }
        }
    }

    suspend fun sync(session: GameSession): Int = withContext(Dispatchers.IO) {
        library.loaded.first { it }
        mutex.withLock {
            if (session.server != games.selectedServer()) return@withLock 0
            select(session.server)
            if (listing === session.index) return@withLock catalog.operators.value.size
            // A valid game list is useful even while the story data is still downloading.
            val availability = library.configure(catalog.operators.value, catalog.resources, session.index)
            val changed = session.index.catalogRevision() != activeRevision
            val stats = IndexStats()
            if (changed) {
                // Script digests and source tables are only needed again when a pack changes.
                val next = DeviceIndexer.update(session.index, load(session.server), stats, { plan(session, it) }) {
                    read(session, it)
                }
                if (session.server != games.selectedServer()) return@withLock 0
                val data = next.materialize(catalog.bundledResources, catalog.fallbackOperators)
                cache(session.server).writeAtomically { AppJson.encodeToStream(DeviceIndex.serializer(), next, it) }
                catalog.useDevice(data, next.version)
                activeRevision = next.revision
            }
            val updated = availability + if (changed) library.configure(catalog.operators.value, catalog.resources, session.index) else 0
            listing = session.index
            if (changed || updated > 0) {
                log.info("Catalog ${session.server.packageName} ${session.index.versionId}: bundles=${stats.bundles}, scripts=${stats.parsed}, reused=${stats.reused}, removed=${stats.removed}, mods=${updated}", "Catalog")
            }
            catalog.operators.value.size
        }
    }
}
