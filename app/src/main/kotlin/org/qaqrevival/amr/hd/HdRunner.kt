package org.qaqrevival.amr.hd

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.qaqrevival.amr.core.AppJson
import org.qaqrevival.amr.core.readDurably
import org.qaqrevival.amr.core.writeDurably
import org.qaqrevival.amr.unity.hd.HdJob
import org.qaqrevival.amr.unity.hd.HdStore
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Computes enlarged pages beside everything else. It takes neither the lock of an operation nor the one of a
 * bundle for that; only putting finished pages into the game is an operation like any other.
 *
 * @param models tells the models this build comes with apart from others; empty when it has none.
 */
class HdRunner(
    private val host: HdHost, private val engine: HdEngine, private val models: String, private val file: File,
    private val cacheGb: () -> Int, private val pulse: Long = 10_000, storage: () -> File,
) {
    private val root by lazy { File(storage(), "hd") }
    val available: Boolean = models.isNotEmpty()

    private fun id(mode: HdMode) = "${mode.name.lowercase()}-$models"

    /** Pages of the other model are shown until the wanted one has made its own. */
    val store by lazy {
        HdStore(root, { if (available) (listOf(host.mode) + (HdMode.entries - host.mode)).map(::id) else emptyList() }, { cacheGb().let { if (it <= 0) Long.MAX_VALUE else it.toLong() shl 30 } })
    }

    private val queue = MutableStateFlow(file.readDurably { AppJson.decodeFromString(HdQueueState.serializer(), it.readBytes().decodeToString()) } ?: HdQueueState())
    private val _status = MutableStateFlow(HdStatus(available = available))
    val status: StateFlow<HdStatus> = _status.asStateFlow()

    private val working = Mutex()
    private val placing = Mutex()
    private val pages = Mutex()

    /** Someone goes through the queue and will come to a file that is added. Changes together with the queue. */
    private var active = false
    @Volatile private var stopped = false
    /** Counts the stops, so that a page that ended by one is not taken for one that failed. */
    private val stops = AtomicInteger()
    /** People looking at a page who wait for it, and how often one of them came before the queue. */
    private val viewers = AtomicInteger()
    private val turns = AtomicInteger()
    @Volatile private var playing = false
    /** Until when the game counts as running though it cannot be seen yet. */
    @Volatile private var leaving = 0L
    /** The other process cannot be reached; what it was asked for waits. */
    @Volatile private var unreachable = false
    /** Files with pages that cannot be made, by model. Nobody looks at them again by itself while the app runs. */
    private val settled = ConcurrentHashMap.newKeySet<String>()
    private fun settledKey(key: String) = "${store.model()}|$key"
    /** Pages made since then are not in the game yet and must not make room for others. */
    @Volatile private var keepFrom = Long.MAX_VALUE

    init {
        if (queue.value.ready.isNotEmpty()) keepFrom = 0
        describe()
    }

    @Synchronized
    private fun change(block: (HdQueueState) -> HdQueueState) {
        val before = queue.value
        val next = block(before)
        if (next == before) return
        queue.value = next
        runCatching { file.writeDurably { it.write(AppJson.encodeToString(HdQueueState.serializer(), next).toByteArray()) } }
            .onFailure { host.error("HD queue", it) }
        describe()
    }

    private fun describe() {
        val state = queue.value
        _status.update { it.copy(done = state.done, total = state.done + state.files.size, ready = state.ready.size) }
    }

    // ---- what to do ------------------------------------------------------------------------

    /** Adds files to compute. [charging] ones wait until the phone is plugged in. */
    fun enqueue(keys: Collection<String>, charging: Boolean = false) {
        if (!available || keys.isEmpty()) return
        val server = host.server
        stopped = false
        change { old ->
            val state = if (old.server == server) old else HdQueueState(server, speed = old.speed, failed = old.failed)
            val wanted = keys.map { it.lowercase() }
            settled -= wanted.map(::settledKey).toSet()
            // What was asked for just now comes first, and no longer waits for a charger.
            val files = LinkedHashMap<String, Boolean>()
            if (!charging) wanted.forEach { files[it] = false }
            for ((key, wait) in state.files) files.putIfAbsent(key, wait)
            if (charging) wanted.forEach { files.putIfAbsent(it, true) }
            state.copy(files = files, ready = state.ready - files.keys, done = if (state.files.isEmpty()) 0 else state.done)
        }
        start()
    }

    /** Asks for work on what the queue holds, unless someone is at it. */
    @Synchronized
    private fun start() {
        val waits = queue.value.files.values
        if (!active && waits.any { !it }) host.schedule(charger = false, anew = true)
        if (waits.any { it }) host.schedule(charger = true, anew = !active)
    }

    /** Picks up what an earlier run left, what another model made, and pages that wait for the game to close. */
    suspend fun resume() {
        if (!available || stopped || unwanted()) return
        val server = host.reach()
        suspend fun fresh(used: Boolean) = host.outdated(used).filter { key ->
            settledKey(key) !in settled && queue.value.let { it.server != server || key !in it.files && key !in it.ready }
        }
        val used = fresh(used = true)
        // Of the game's own files there can be thousands.
        val own = fresh(used = false)
        enqueue(used)
        enqueue(own, charging = true)
        if (used.isEmpty() && own.isEmpty() && queue.value.server == server) start()
        place()
    }

    /** Stops computing and forgets what was waiting. Pages that are done stay. */
    fun stop() {
        stopped = true
        stops.incrementAndGet()
        change { it.copy(files = emptyMap(), done = 0) }
        if (viewers.get() == 0) engine.stop()
        host.cancel()
    }

    /** Enlarging is switched off, or its pages were deleted: there is nothing left to put into the game either. */
    fun forget() {
        stop()
        dropReady()
    }

    /** Something was switched off: only files that are still [wanted] stay in line, be it to compute or to write. */
    fun prune(wanted: (String) -> Boolean) {
        val state = queue.value
        if (state.files.keys.none(wanted) && state.ready.none(wanted)) return forget()
        stops.incrementAndGet()
        change { it.copy(files = it.files.filterKeys(wanted), ready = it.ready.filterTo(LinkedHashSet(), wanted)) }
        if (viewers.get() == 0) engine.stop()
    }

    /** The pages were deleted. Files that still want some are found again by [resume]. */
    fun dropReady() {
        keepFrom = Long.MAX_VALUE
        change { it.copy(ready = emptySet()) }
    }

    /** Lets the queue go on after [stop] or [forget], once enlarging is switched on again. Pages that failed get another chance. */
    fun allow() {
        stopped = false
        settled.clear()
        change { it.copy(failed = emptySet()) }
    }

    // ---- computing -------------------------------------------------------------------------

    private suspend fun gameOn() = leaving - System.nanoTime() > 0 || host.playing()

    /**
     * Ends the computing and gives its memory back before the game starts. Noticing a game that runs takes seconds,
     * and those are the ones in which it needs the graphics chip and the memory most. The queue stays for later.
     */
    suspend fun makeWay() {
        if (!available) return
        leaving = System.nanoTime() + LEAVING
        playing = true
        engine.stop()
        withTimeoutOrNull(LONGEST) { working.withLock { engine.close() } }
    }

    /** Ends what was planned while enlarging was switched on, or on by default. */
    private suspend fun unwanted(): Boolean {
        if (host.wanted()) return false
        if (queue.value.let { it.files.isNotEmpty() || it.ready.isNotEmpty() }) forget()
        return true
    }

    /** The game has the phone to itself. Tells the caller to come back later when there is something to do by then. */
    suspend fun yields(): Boolean {
        playing = gameOn()
        if (!playing) return false
        _status.update { it.copy(hold = HdHold.GAME) }
        val state = queue.value
        if (state.files.isNotEmpty() || state.ready.isNotEmpty()) host.later()
        return true
    }

    /** Works through the queue. Returns false when files are left that wait for the charger. */
    internal suspend fun work(charger: Boolean, show: suspend (HdStatus) -> Unit): Boolean = working.withLock {
        synchronized(this) { active = true }
        try {
            coroutineScope {
                val watch = launch { watch() }
                val shown = launch { status.collect { show(it); delay(500) } }
                try {
                    loop()
                } finally {
                    watch.cancel()
                    shown.cancel()
                }
            }
        } finally {
            _status.update { it.copy(running = false, logical = "", page = 0, pages = 0, part = 0f, secondsLeft = null, hold = it.hold.takeIf { hold -> hold != HdHold.COOLING }) }
            synchronized(this) {
                // The system starts work it ended again by itself. Files that came in for now while the work with
                // the charger was on have none of their own.
                val orphans = active && charger && queue.value.files.values.any { !it }
                active = false
                if (orphans) host.schedule(charger = false, anew = true)
            }
            withContext(NonCancellable) { engine.close() }
        }
    }

    private suspend fun loop(): Boolean {
        fun end(hold: HdHold?): Boolean {
            _status.update { it.copy(running = false, hold = hold) }
            synchronized(this) { active = false }
            return true
        }
        while (true) {
            currentCoroutineContext().ensureActive()
            if (unwanted()) return end(null)
            if (yields()) return end(HdHold.GAME)
            val plugged = host.charging()
            val key = next(plugged)
            if (key != null) {
                val hold = file(key)
                // The game is asked about again at the top.
                if (hold != null && hold != HdHold.GAME) return end(hold)
                if (hold == null && queue.value.ready.size >= BATCH) place()
                continue
            }
            _status.update { it.copy(running = false, hold = if (queue.value.files.isEmpty()) null else HdHold.CHARGING) }
            place()
            // Whatever came in meanwhile is done as well. Once there is nothing, a new file starts new work.
            val left = synchronized(this) {
                if (next(plugged) != null) null else { active = false; queue.value.files.isNotEmpty() }
            } ?: continue
            if (left) host.schedule(charger = true, anew = false)
            return !left
        }
    }

    private fun next(plugged: Boolean): String? = queue.value.files.entries.firstOrNull { !it.value || plugged }?.key

    /** Computes the missing pages of one file. A hold leaves it in the queue. */
    private suspend fun file(key: String): HdHold? {
        val begun = System.currentTimeMillis()
        if (root.apply { mkdirs() }.usableSpace in 1 until SPACE) return HdHold.SPACE
        val stop = stops.get()
        unreachable = false
        var unread = false
        val server = runCatching { host.reach() }.getOrElse {
            if (it is CancellationException) throw it
            return HdHold.ACCESS
        }
        if (server != queue.value.server) {
            change { it.copy(files = emptyMap(), ready = emptySet(), done = 0) }
            return null
        }
        _status.update { it.copy(running = true, hold = null, logical = key, page = 0, pages = 0, part = 0f) }
        val jobs = try {
            host.jobs(key, store.survey())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            host.error("HD · $key", e)
            unread = true
            null
        }
        if (jobs != null) {
            val left = jobs.filter { store.key(it) !in queue.value.failed }
            for ((i, job) in left.withIndex()) {
                currentCoroutineContext().ensureActive()
                _status.update { it.copy(page = i, pages = left.size, part = 0f, secondsLeft = remaining(left.drop(i))) }
                if (page(job) { part -> _status.update { it.copy(part = part) } }) continue
                if (stop != stops.get()) return null
                if (playing) return HdHold.GAME
                if (unreachable) return HdHold.ACCESS
            }
        }
        // A page that cannot be made must not have the same file written again and again.
        val gain = jobs != null && runCatching { host.gains(key, jobs.count { !store.has(it) }) }.getOrElse {
            if (it is CancellationException) throw it
            return HdHold.ACCESS
        }
        if (gain) keepFrom = minOf(keepFrom, begun) else if (!unread) settled += settledKey(key)
        change { state ->
            if (key !in state.files) state
            else state.copy(files = state.files - key, ready = if (gain) state.ready + key else state.ready, done = state.done + 1)
        }
        withContext(Dispatchers.IO) { store.trim(keepFrom) }
        return null
    }

    /** False when it was stopped or cannot be made. */
    private suspend fun page(job: HdJob, progress: (Float) -> Unit): Boolean {
        val mode = host.mode
        val key = store.key(job, id(mode))
        var died = false
        while (true) {
            // Whoever looks at a page goes first.
            while (viewers.get() > 0) delay(100)
            val turn = turns.get()
            val start = System.nanoTime()
            try {
                val made = pages.withLock { if (viewers.get() > 0) null else engine.compute(job, root, key, mode, progress) }
                if (made == true) {
                    learn(mode, job.sourcePixels, (System.nanoTime() - start) / 1e9)
                    return true
                }
                if (made != null && turn == turns.get()) return false
            } catch (e: HdUnavailable) {
                host.error("HD", e)
                unreachable = true
                return false
            } catch (e: java.io.IOException) {
                host.error("HD · ${job.color.width}×${job.color.height}", e)
                if (e is HdProcessDied) {
                    // A game that starts takes the memory, which is not the page's fault.
                    playing = gameOn()
                    if (playing) return false
                    // The system may have needed it otherwise. A driver that falls over one page falls over it again.
                    if (!died) { died = true; continue }
                }
                change { it.copy(failed = it.failed + key) }
                return false
            }
        }
    }

    /** Computes the page someone is looking at, ahead of everything else. */
    suspend fun compute(job: HdJob, progress: (Float) -> Unit): Boolean {
        if (!available) return false
        if (store.has(job)) return true
        val mode = host.mode
        if (viewers.incrementAndGet() == 1) {
            turns.incrementAndGet()
            engine.pause(false)
            engine.stop()
        }
        try {
            return pages.withLock {
                // It may be the very page the queue had just finished.
                store.has(job) || engine.compute(job, root, store.key(job, id(mode)), mode, progress)
            }
        } finally {
            if (viewers.decrementAndGet() == 0 && !working.isLocked) withContext(NonCancellable) { engine.close() }
        }
    }

    private fun learn(mode: HdMode, pixels: Int, seconds: Double) {
        val now = pixels / seconds.coerceAtLeast(0.01)
        val first = queue.value.speed.isEmpty()
        change { state ->
            val before = state.speed[mode.name]
            state.copy(speed = state.speed + (mode.name to if (before == null) now else before * 0.8 + now * 0.2))
        }
        if (first) host.info("${engine.device()}\n${(now / 1e6 * 100).toInt() / 100.0} Mpx/s")
    }

    private suspend fun remaining(jobs: List<HdJob>): Long? {
        val speed = queue.value.speed[host.mode.name]?.takeIf { it > 0 } ?: return null
        return ((jobs.sumOf { it.sourcePixels.toLong() } + host.size(queue.value.files.keys.drop(1)) * HdFigures.PIXELS_PER_BYTE) / speed).toLong()
    }

    fun speed(): Double? = queue.value.speed[host.mode.name]

    /** Writes finished pages into the game, unless it is running. */
    private suspend fun place() = placing.withLock {
        val keys = queue.value.ready
        if (keys.isEmpty()) return@withLock
        if (root.usableSpace in 1 until SPACE) {
            _status.update { it.copy(hold = HdHold.SPACE) }
            return@withLock
        }
        val placed = runCatching {
            // Switched off, or another game: nothing of this is wanted there.
            val moot = !host.wanted() || host.reach() != queue.value.server
            moot || host.place(keys)
        }.getOrElse {
            if (it is CancellationException) throw it
            host.error("HD", it)
            _status.update { s -> s.copy(hold = HdHold.ACCESS) }
            return@withLock
        }
        if (placed) {
            change { it.copy(ready = it.ready - keys) }
            if (queue.value.ready.isEmpty()) keepFrom = Long.MAX_VALUE
        } else host.later()
        _status.update { it.copy(hold = if (!placed) HdHold.GAME else it.hold.takeIf { hold -> hold == HdHold.CHARGING }) }
    }

    /** Before the game starts is the last moment to put pages in place. */
    suspend fun placeNow() = place()

    // ---- the phone -------------------------------------------------------------------------

    /** Rests between two pieces of a page while the phone is hot, and makes way for the game. */
    private suspend fun watch() {
        var resting = false
        while (true) {
            playing = gameOn()
            if (playing && viewers.get() == 0) engine.stop()
            val hot = host.hot(resting)
            if (hot != resting) {
                resting = hot
                _status.update { it.copy(hold = if (hot) HdHold.COOLING else it.hold.takeIf { hold -> hold != HdHold.COOLING }) }
            }
            engine.pause(resting && viewers.get() == 0)
            delay(pulse)
        }
    }

    private companion object {
        const val BATCH = 8
        const val SPACE = 1L shl 30
        const val LEAVING = 20_000_000_000L
        /** A piece of a page is not left half done; the game does not wait for more than that. */
        const val LONGEST = 4000L
    }
}
