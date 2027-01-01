package org.qaqrevival.amr.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.qaqrevival.amr.core.bundleWorkLock
import org.qaqrevival.amr.library.LibraryMod
import kotlin.coroutines.coroutineContext

/** Tries every version with the game as it is now. Nothing is written; what is built is let go of. */
class HealthCheck(private val engine: ApplyEngine, private val reason: (Throwable) -> String = { it.message ?: it.javaClass.simpleName }) {
    suspend fun run(session: GameSession, mods: List<LibraryMod>, progress: Progress, stopped: () -> Boolean): HealthReport = withContext(Dispatchers.IO) {
        val results = ArrayList<HealthResult>(mods.size)
        val applied = engine.appliedState(session.server).bundles
        // Versions of one file are tried against one reading of it.
        val files = mods.groupBy { it.info.file.logical?.lowercase().orEmpty() }.toSortedMap()
        var done = 0
        for ((logical, versions) in files) {
            coroutineContext.ensureActive()
            if (stopped()) break
            progress.update(logical, done, mods.size)
            done += versions.size
            val info = if (logical.isEmpty()) null else session.index.resolve(logical)
            if (info == null) {
                val health = if (logical.isEmpty()) Health.UNKNOWN else Health.GONE
                versions.mapTo(results) { HealthResult(it.id, health) }
                continue
            }
            val original = try {
                engine.pristineOriginal(session, info)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            // The lists name what this app wrote as well. A version in use that is a whole file would pass for the game's own.
            val written = applied[logical]?.outputMd5
            for (mod in versions) {
                coroutineContext.ensureActive()
                if (stopped()) break
                results += when {
                    // The game's own file, byte for byte, or known to change nothing in it.
                    !mod.info.cut && mod.info.file.md5.isNotEmpty() && info.lists(mod.info.file.md5) && !mod.info.file.md5.equals(written, true) || mod.info.changesNothing -> HealthResult(mod.id, Health.SAME)
                    mod.info.pending || original == null -> HealthResult(mod.id, Health.UNKNOWN)
                    else -> try {
                        val changes = bundleWorkLock.withLock { engine.tryBuild(session, original, mod) }
                        HealthResult(mod.id, if (changes) Health.FITS else Health.SAME)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: OutOfMemoryError) {
                        // Says something about the phone, not about the version.
                        HealthResult(mod.id, Health.UNKNOWN)
                    } catch (e: Exception) {
                        HealthResult(mod.id, Health.BROKEN, reason(e))
                    }
                }
            }
        }
        progress.update("", mods.size, mods.size)
        HealthReport(session.index.versionId, session.server.packageName, System.currentTimeMillis(), results, results.size == mods.size)
    }
}
