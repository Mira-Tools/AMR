package org.qaqrevival.amr

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.qaqrevival.amr.hd.HdEngine
import org.qaqrevival.amr.hd.HdHold
import org.qaqrevival.amr.hd.HdHost
import org.qaqrevival.amr.hd.HdMode
import org.qaqrevival.amr.hd.HdProcessDied
import org.qaqrevival.amr.hd.HdRunner
import org.qaqrevival.amr.hd.HdTurn
import org.qaqrevival.amr.hd.HdUnavailable
import org.qaqrevival.amr.unity.assets.PackedPage
import org.qaqrevival.amr.unity.assets.TextureData
import org.qaqrevival.amr.unity.hd.HdControl
import org.qaqrevival.amr.unity.hd.HdJob
import org.qaqrevival.amr.unity.hd.HdPages
import org.qaqrevival.amr.unity.hd.HdStore
import java.io.File
import java.util.Collections

/** The queue of enlarged pages beside everything that can come in between: stops, games, viewers, new files. */
class HdRunnerTest {
    @get:Rule val temp = TemporaryFolder()

    private fun <T> synced() = Collections.synchronizedList(ArrayList<T>())

    private inner class Phone : HdHost {
        override var mode = HdMode.FAST
        override var server = "game"
        @Volatile var plugged = false
        @Volatile var inGame = false
        @Volatile var on = true
        val files = HashMap<String, List<HdJob>>()
        val scheduled = synced<String>()
        val placed = synced<Set<String>>()
        /** Holds the writing of files until it is completed. */
        @Volatile var writing: CompletableDeferred<Unit>? = null
        @Volatile var atWriting = false

        override fun charging() = plugged
        override fun hot(resting: Boolean) = false
        override suspend fun playing() = inGame
        override suspend fun wanted() = on
        override fun schedule(charger: Boolean, anew: Boolean) { scheduled += if (charger) "charger" else "now" }
        override fun later() { scheduled += "later" }
        override fun cancel() { scheduled += "cancel" }
        override suspend fun reach() = server
        /** Files an older version left: those with a version over them, and the game's own. */
        val old = mapOf(true to ArrayList<String>(), false to ArrayList())
        override suspend fun outdated(used: Boolean) = old.getValue(used)
        override suspend fun jobs(key: String, ready: HdPages) = files[key]?.filter { ready.lookup(it) == null }
        override suspend fun gains(key: String, missing: Int) = missing < files.getValue(key).size
        override suspend fun place(keys: Set<String>): Boolean {
            if (inGame) return false
            atWriting = true
            writing?.await()
            placed += keys
            return true
        }
        override suspend fun size(keys: Collection<String>) = 0L
        override fun info(text: String) {}
        override fun error(title: String, error: Throwable) {}
    }

    /** Takes a page when it is let, and ends one early when told to, as the other process does. */
    private class Engine : HdEngine {
        @Volatile var free = true
        @Volatile var failure: (HdJob) -> Exception? = { null }
        @Volatile private var ended = false
        @Volatile var busy = false
        @Volatile var closedOver = false
        val made = Collections.synchronizedList(ArrayList<String>())

        override suspend fun compute(job: HdJob, store: File, key: String, mode: HdMode, progress: (Float) -> Unit): Boolean {
            check(!busy)
            ended = false
            busy = true
            try {
                made += job.color.name
                failure(job)?.let { throw it }
                while (true) {
                    // Read in this order, a stop that came before the page was let is never missed.
                    val let = free
                    if (ended) return false
                    if (let) break
                    delay(1)
                }
                HdStore(store, { emptyList() }, { Long.MAX_VALUE }).put(key, PackedPage(job.width, job.height, 48, ByteArray(16), 0, null))
                return true
            } finally {
                busy = false
            }
        }
        override fun stop() { ended = true }
        override fun pause(paused: Boolean) {}
        override suspend fun close() { while (busy) delay(1) }
        override fun device() = "test"
    }

    private fun job(name: String) = HdJob(TextureData(1, name, 4, 4, 48, name.padEnd(16).toByteArray()), null, false, false, 8, 8)

    private val phone = Phone()
    private val engine = Engine()
    private val state by lazy { File(temp.root, "queue.json") }
    private fun runner() = HdRunner(phone, engine, "models", state, { 1 }, pulse = 5) { temp.root }
    private fun game(vararg files: Pair<String, Int>) { for ((name, pages) in files) phone.files[name] = List(pages) { job("$name$it") } }
    private suspend fun until(what: () -> Boolean) = withTimeout(5000) { while (!what()) delay(1) }
    private suspend fun HdRunner.run(charger: Boolean = false) = withTimeout(10_000) { work(charger) {} }

    @Test fun aFileThatComesInAtTheEndIsDoneByTheSameWorkOrAsksForMore() = runBlocking {
        game("a.ab" to 2, "b.ab" to 1, "c.ab" to 1)
        val hd = runner()
        hd.enqueue(listOf("A.ab"))
        assertEquals(listOf("now"), phone.scheduled)
        // The queue is empty and its last pages are just being written.
        val writing = CompletableDeferred<Unit>().also { phone.writing = it }
        val work = async(Dispatchers.Default) { hd.run() }
        until { phone.atWriting }
        hd.enqueue(listOf("b.ab"))
        writing.complete(Unit)
        assertTrue(work.await())
        assertEquals(listOf("a.ab0", "a.ab1", "b.ab0"), engine.made)
        assertEquals(listOf(setOf("a.ab"), setOf("b.ab")), phone.placed)
        // Nobody had to be called for it. Afterwards somebody has.
        assertEquals(listOf("now"), phone.scheduled)
        hd.enqueue(listOf("c.ab"))
        assertEquals(listOf("now", "now"), phone.scheduled)
        // A page that is there already is not made again.
        game("d.ab" to 1)
        phone.files["d.ab"] = phone.files.getValue("a.ab")
        hd.enqueue(listOf("d.ab"))
        assertTrue(hd.run())
        assertEquals(4, engine.made.size)
        assertEquals(setOf("c.ab", "d.ab"), phone.placed.last())
    }

    @Test fun whoeverLooksAtAPageComesFirstAndTheQueueLosesNone() = runBlocking {
        game("a.ab" to 2)
        val hd = runner()
        engine.free = false
        hd.enqueue(listOf("a.ab"))
        val work = launch(Dispatchers.Default) { hd.run() }
        until { engine.busy }
        val seen = async(Dispatchers.Default) { hd.compute(job("seen")) {} }
        until { engine.made.lastOrNull() == "seen" }
        // The work is ended by the system meanwhile. It does not take the process away from the one who waits.
        work.cancel()
        delay(20)
        engine.free = true
        assertTrue(seen.await())
        work.join()
        assertEquals(1, hd.status.value.waiting)

        engine.free = false
        engine.made.clear()
        val again = async(Dispatchers.Default) { hd.run() }
        until { engine.busy }
        // Already there: the queue only notices that somebody came.
        assertTrue(hd.compute(job("seen")) {})
        val other = async(Dispatchers.Default) { hd.compute(job("other")) {} }
        until { engine.made.lastOrNull() == "other" }
        engine.free = true
        assertTrue(other.await() && again.await())
        assertEquals(listOf("a.ab0", "other", "a.ab0", "a.ab1"), engine.made)
        assertEquals(listOf(setOf("a.ab")), phone.placed)
    }

    @Test fun stoppingEndsThePageAndANewWishStartsAfresh() = runBlocking {
        game("a.ab" to 2, "b.ab" to 1)
        val hd = runner()
        engine.free = false
        hd.enqueue(listOf("a.ab", "b.ab"))
        val work = async(Dispatchers.Default) { hd.run() }
        until { engine.busy }
        hd.stop()
        // Wanted again before the work noticed: the page that was cut short is no failure and is made again.
        hd.enqueue(listOf("a.ab"))
        engine.free = true
        assertTrue(work.await())
        assertEquals(listOf("a.ab0", "a.ab0", "a.ab1"), engine.made)
        assertEquals(listOf(setOf("a.ab")), phone.placed)
        assertEquals(0, hd.status.value.waiting)
        hd.stop()
        hd.resume()
        assertEquals(listOf("now", "cancel", "cancel"), phone.scheduled)
    }

    @Test fun theGameHasThePhoneToItself() = runBlocking {
        game("a.ab" to 1, "b.ab" to 2)
        val hd = runner()
        hd.enqueue(listOf("a.ab", "b.ab"))
        val writing = CompletableDeferred<Unit>().also { phone.writing = it }
        engine.failure = { if (it.color.name == "b.ab0") { engine.free = false }; null }
        val work = async(Dispatchers.Default) { hd.run() }
        until { engine.made.lastOrNull() == "b.ab0" }
        phone.inGame = true
        assertTrue(work.await())
        assertEquals(HdHold.GAME, hd.status.value.hold)
        assertEquals("later", phone.scheduled.last())
        assertEquals(1, hd.status.value.ready)
        assertEquals(1, hd.status.value.waiting)
        assertTrue(hd.yields())
        hd.placeNow()
        assertTrue(phone.placed.isEmpty())

        // Closed. Two come to write what is ready; it is written once.
        phone.inGame = false
        val both = List(2) { async(Dispatchers.Default) { hd.placeNow() } }
        delay(20)
        writing.complete(Unit)
        both.forEach { it.await() }
        assertEquals(listOf(setOf("a.ab")), phone.placed)
        engine.failure = { null }
        engine.free = true
        assertTrue(hd.run())
        assertEquals(listOf(setOf("a.ab"), setOf("b.ab")), phone.placed)
        assertEquals(null, hd.status.value.hold)
    }

    @Test fun makingWayForTheGameEndsTheWorkBeforeItIsSeenAndKeepsTheQueue() = runBlocking {
        game("a.ab" to 2, "b.ab" to 1)
        val hd = runner()
        engine.free = false
        hd.enqueue(listOf("a.ab", "b.ab"))
        val work = async(Dispatchers.Default) { hd.run() }
        until { engine.busy }
        // The game is not running yet, and is only started once this is through.
        withTimeout(3000) { hd.makeWay() }
        assertFalse(engine.busy)
        assertTrue(work.await())
        assertEquals(HdHold.GAME, hd.status.value.hold)
        assertEquals(2, hd.status.value.waiting)
        assertEquals("later", phone.scheduled.last())
        // Nor does it begin again in the seconds the game takes to show up.
        engine.free = true
        assertTrue(hd.yields() && hd.run())
        assertEquals(listOf("a.ab0"), engine.made)
    }

    @Test fun switchingOffLeavesNothingToWriteButKeepsWhatWasComputed() = runBlocking {
        game("a.ab" to 1, "b.ab" to 2)
        val hd = runner()
        hd.enqueue(listOf("a.ab", "b.ab"))
        engine.failure = { if (it.color.name == "b.ab0") { engine.free = false }; null }
        val work = async(Dispatchers.Default) { hd.run() }
        until { engine.made.lastOrNull() == "b.ab0" }
        phone.inGame = true
        work.await()
        assertEquals(1 to 1, hd.status.value.ready to hd.status.value.waiting)

        phone.on = false
        hd.forget()
        assertEquals(0 to 0, hd.status.value.ready to hd.status.value.waiting)
        phone.inGame = false
        hd.resume()
        hd.placeNow()
        assertTrue(phone.placed.isEmpty())
        // On again: the page that was done is there, only the others are computed.
        phone.on = true
        hd.allow()
        engine.failure = { null }
        engine.free = true
        engine.made.clear()
        hd.enqueue(listOf("a.ab", "b.ab"))
        assertTrue(hd.run())
        assertEquals(listOf("b.ab0", "b.ab1"), engine.made)
        assertEquals(setOf("a.ab", "b.ab"), phone.placed.flatten().toSet())
    }

    @Test fun whatIsOnByItselfStaysInLineWhenTheRestIsSwitchedOff() = runBlocking {
        game("a.ab" to 1, "b.ab" to 1)
        val hd = runner()
        hd.enqueue(listOf("a.ab", "b.ab"))
        hd.prune { it == "b.ab" }
        assertEquals(1, hd.status.value.waiting)
        assertTrue(hd.run())
        assertEquals(listOf("b.ab0"), engine.made)
        assertEquals(listOf(setOf("b.ab")), phone.placed)
        hd.enqueue(listOf("a.ab"))
        hd.prune { false }
        assertEquals(0, hd.status.value.waiting)
        assertEquals("cancel", phone.scheduled.last())
    }

    @Test fun whatWasPlannedWhileItWasOnByDefaultIsDropped() = runBlocking {
        game("a.ab" to 1)
        runner().enqueue(listOf("a.ab"))
        phone.on = false
        // The system starts the work by itself after an update of the app.
        val hd = runner()
        assertEquals(1, hd.status.value.waiting)
        assertTrue(hd.run())
        assertTrue(engine.made.isEmpty())
        assertEquals(0, hd.status.value.waiting)
    }

    @Test fun aPageThatBringsTheProcessDownIsTriedTwiceAndNeverAgain() = runBlocking {
        game("a.ab" to 1, "b.ab" to 2)
        val hd = runner()
        engine.failure = { if (it.color.name == "a.ab0" || it.color.name == "b.ab0") HdProcessDied() else null }
        hd.enqueue(listOf("a.ab", "b.ab"))
        assertTrue(hd.run())
        assertEquals(listOf("a.ab0", "a.ab0", "b.ab0", "b.ab0", "b.ab1"), engine.made)
        // The file without a single new page is not written, the other one is.
        assertEquals(listOf(setOf("b.ab")), phone.placed)
        hd.enqueue(listOf("a.ab"))
        assertTrue(hd.run())
        assertEquals(5, engine.made.size)
    }

    @Test fun aGameThatTakesTheMemoryOrAProcessThatCannotStartIsNoFaultOfThePage() = runBlocking {
        game("a.ab" to 1)
        val hd = runner()
        // The first thing to be seen of a game that starts is that the other process is gone.
        engine.failure = { phone.inGame = true; HdProcessDied() }
        hd.enqueue(listOf("a.ab"))
        assertTrue(hd.run())
        assertEquals(HdHold.GAME, hd.status.value.hold)
        phone.inGame = false
        engine.failure = { HdUnavailable("no service") }
        assertTrue(hd.run())
        assertEquals(HdHold.ACCESS to 1, hd.status.value.hold to hd.status.value.waiting)
        engine.failure = { null }
        assertTrue(hd.run())
        assertEquals(listOf("a.ab0", "a.ab0", "a.ab0"), engine.made)
        assertEquals(listOf(setOf("a.ab")), phone.placed)
    }

    @Test fun whatAnOlderVersionLeftIsPickedUpOnceAndTheGamesOwnFilesWaitForTheCharger() = runBlocking {
        game("a.ab" to 1, "b.ab" to 1)
        phone.old.getValue(true) += "a.ab"
        phone.old.getValue(false) += "b.ab"
        engine.failure = { HdProcessDied() }
        val hd = runner()
        hd.resume()
        assertEquals(setOf("now", "charger"), phone.scheduled.toSet())
        assertFalse(hd.run())
        assertEquals(listOf("a.ab0", "a.ab0"), engine.made)
        // Its page cannot be made, so opening the app again is no reason to read the file once more.
        phone.scheduled.clear()
        hd.resume()
        assertEquals(listOf("charger"), phone.scheduled)
        assertEquals(1, hd.status.value.waiting)
        // Switched off and on again everything gets another chance.
        hd.stop()
        hd.allow()
        engine.failure = { null }
        hd.resume()
        assertFalse(hd.run())
        assertEquals(listOf(setOf("a.ab")), phone.placed)
    }

    @Test fun filesForTheChargerWaitAndSurviveARestart() = runBlocking {
        game("a.ab" to 1, "b.ab" to 1)
        runner().enqueue(listOf("a.ab", "b.ab"), charging = true)
        assertEquals(listOf("charger"), phone.scheduled)
        val hd = runner()
        assertEquals(2, hd.status.value.waiting)
        assertFalse(hd.run(charger = true))
        assertEquals(HdHold.CHARGING, hd.status.value.hold)
        // Asked for by name it waits no longer, and the other one still does.
        hd.enqueue(listOf("b.ab"))
        assertFalse(hd.run())
        assertEquals(listOf("b.ab0"), engine.made)
        phone.plugged = true
        assertTrue(hd.run(charger = true))
        assertEquals(listOf("b.ab0", "a.ab0"), engine.made)

        // Work with the charger ends with the charger; what came in for now meanwhile gets work of its own.
        game("c.ab" to 1, "d.ab" to 1)
        engine.free = false
        hd.enqueue(listOf("c.ab"), charging = true)
        val work = launch(Dispatchers.Default) { hd.run(charger = true) }
        until { engine.busy }
        phone.scheduled.clear()
        hd.enqueue(listOf("d.ab"))
        assertFalse("now" in phone.scheduled)
        work.cancelAndJoin()
        assertEquals("now", phone.scheduled.last())
    }

    @Test fun switchedOffOrForAnotherGameNothingIsWritten() = runBlocking {
        game("a.ab" to 1)
        val hd = runner()
        hd.enqueue(listOf("a.ab"))
        phone.inGame = false
        val writing = CompletableDeferred<Unit>().also { phone.writing = it }
        val work = launch(Dispatchers.Default) { hd.run() }
        until { hd.status.value.ready == 1 }
        work.cancelAndJoin()
        phone.on = false
        hd.placeNow()
        writing.complete(Unit)
        assertTrue(phone.placed.isEmpty())
        assertEquals(0, hd.status.value.ready)
    }

    @Test fun aStopReachesOnlyThePageItMeans() {
        val turn = HdTurn()
        val first = HdControl()
        assertTrue(turn.begin(1, first))
        turn.end()
        val second = HdControl()
        assertTrue(turn.begin(2, second))
        turn.stop(1)
        assertFalse(second.stopped)
        turn.stop(2)
        assertTrue(second.stopped)
        turn.end()
        // Called off before it arrived.
        turn.stop(3)
        turn.pause(true)
        assertFalse(turn.begin(3, HdControl()))
        assertTrue(HdControl().also { turn.begin(4, it) }.paused)
    }
}
