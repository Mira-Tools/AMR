package org.qaqrevival.amr.hd

import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.qaqrevival.amr.core.AppGraph
import org.qaqrevival.amr.core.bundleWorkLock
import org.qaqrevival.amr.unity.hd.HdJob
import org.qaqrevival.amr.unity.hd.HdPages
import java.io.File

/** What the queue needs of the phone and of the rest of the app. */
interface HdHost {
    val mode: HdMode
    /** The game the user has chosen. */
    val server: String

    fun charging(): Boolean
    /** Whether the phone is too hot to go on. It takes more to end a rest than to begin one. */
    fun hot(resting: Boolean): Boolean
    /** The game runs and has the phone to itself. */
    suspend fun playing(): Boolean
    /** Enlarging is switched on. */
    suspend fun wanted(): Boolean

    /** Has [HdRunner.work] called, now or whenever the phone is charging. [anew] replaces work that is just ending. */
    fun schedule(charger: Boolean, anew: Boolean)
    /** Has it called again in a while. */
    fun later()
    fun cancel()

    /** The game whose files can be read; fails when there is none. */
    suspend fun reach(): String
    /** Files whose pages are to be made anew: with [used] those a version is laid over, else the game's own. */
    suspend fun outdated(used: Boolean): List<String>
    /** The pages of a file that are still missing; null when it is not one to enlarge. */
    suspend fun jobs(key: String, ready: HdPages): List<HdJob>?
    /** Whether building the file again brings pages it does not have; [missing] could not be made. */
    suspend fun gains(key: String, missing: Int): Boolean
    /** Writes the files with their new pages. False when the game runs. */
    suspend fun place(keys: Set<String>): Boolean
    /** Bytes of these files in the game. */
    suspend fun size(keys: Collection<String>): Long

    fun info(text: String)
    fun error(title: String, error: Throwable)
}

class AppHdHost(private val context: Context, private val graph: AppGraph) : HdHost {
    override val mode get() = graph.settings.current.hdMode
    override val server get() = graph.games.selectedServer().packageName

    override fun charging() = context.getSystemService(BatteryManager::class.java).isCharging
    override fun hot(resting: Boolean): Boolean {
        val power = context.getSystemService(PowerManager::class.java)
        // Not a number where the maker does not report it, and 1 where the phone starts to throttle.
        val heat = power.getThermalHeadroom(10)
        val level = power.currentThermalStatus
        return if (resting) heat > 0.85f || level >= PowerManager.THERMAL_STATUS_MODERATE
            else heat > 0.97f || level >= PowerManager.THERMAL_STATUS_SEVERE
    }
    override suspend fun playing(): Boolean = withContext(Dispatchers.IO) {
        runCatching { graph.games.remote(false).isRunning(server) }.getOrDefault(false)
    }
    override suspend fun wanted() = graph.settings.readQuality().enabled

    override fun schedule(charger: Boolean, anew: Boolean) = HdWork.schedule(context, charger, anew)
    override fun later() = HdWork.later(context)
    override fun cancel() = HdWork.cancel(context)

    private suspend fun session() = graph.games.current(askPermission = false)
    override suspend fun reach() = session().server.packageName
    override suspend fun outdated(used: Boolean) = session().let { withContext(Dispatchers.IO) { graph.engine.hdOutdated(it, used) } }
    override suspend fun jobs(key: String, ready: HdPages) = session().let { session ->
        bundleWorkLock.withLock { graph.engine.hdJobs(session, graph.library.chosen(), key, ready) }
    }
    override suspend fun gains(key: String, missing: Int) = session().let { withContext(Dispatchers.IO) { graph.engine.hdGain(it, key, missing) } }
    override suspend fun place(keys: Set<String>) = graph.operations.placeHd(keys)
    override suspend fun size(keys: Collection<String>) = runCatching { session().index.let { index -> keys.sumOf { index.resolve(it)?.size ?: 0L } } }.getOrDefault(0)

    override fun info(text: String) = graph.log.info(text, "HD")
    override fun error(title: String, error: Throwable) = graph.log.error(title, error, "HD")
}

/** Computes one page at a time. */
interface HdEngine {
    /** @return false when it was stopped. @throws HdProcessDied, HdUnavailable, or an IOException for a page that cannot be made. */
    suspend fun compute(job: HdJob, store: File, key: String, mode: HdMode, progress: (Float) -> Unit): Boolean
    /** Ends the page being computed, if there is one. */
    fun stop()
    fun pause(paused: Boolean)
    /** Gives the memory back, once the page being computed is done. */
    suspend fun close()
    fun device(): String
}
