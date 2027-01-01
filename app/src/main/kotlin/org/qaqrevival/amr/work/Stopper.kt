package org.qaqrevival.amr.work

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Lets the user end an operation. Work that may be broken off anywhere goes into [run]; work that
 * has to finish the file it is at looks at [requested] in between.
 */
class Stopper {
    private var work: Job? = null
    @Volatile var requested = false
        private set

    @Synchronized fun stop() {
        requested = true
        work?.cancel(CancellationException("Stopped by the user"))
    }

    /** False when [block] did not get to its end because of [stop]. */
    suspend fun run(block: suspend () -> Unit): Boolean = coroutineScope {
        val task = async(start = CoroutineStart.LAZY) { block() }
        synchronized(this@Stopper) {
            work = task
            if (requested) task.cancel()
        }
        try {
            task.await()
            true
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (!requested) throw e
            false
        } finally {
            synchronized(this@Stopper) { work = null }
        }
    }
}
