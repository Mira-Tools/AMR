package org.qaqrevival.amr.hd

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.qaqrevival.amr.unity.hd.HdJob
import org.qaqrevival.amr.unity.hd.HdJobFile
import java.io.File
import java.io.IOException

/** The process that computes went away under a page. */
class HdProcessDied : IOException("HD process died")

/** The process cannot be reached at all; no page is to blame. */
class HdUnavailable(message: String) : IOException(message)

/** One page at a time in the other process. */
class HdClient(private val context: Context) : HdEngine {
    private class Page(val id: Long) { @Volatile var stopped = false }
    @Volatile private var page: Page? = null
    private val lock = Mutex()
    @Volatile private var worker: IHdWorker? = null
    private var connection: ServiceConnection? = null

    private suspend fun connect(): IHdWorker {
        worker?.takeIf { it.asBinder().isBinderAlive }?.let { return it }
        disconnect()
        val ready = CompletableDeferred<IHdWorker>()
        val bound = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                ready.complete(IHdWorker.Stub.asInterface(binder))
            }

            override fun onServiceDisconnected(name: ComponentName) {
                worker = null
            }

            override fun onNullBinding(name: ComponentName) {
                ready.completeExceptionally(HdUnavailable("No HD service"))
            }
        }
        if (!context.bindService(Intent(context, HdService::class.java), bound, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)) {
            context.unbindService(bound)
            throw HdUnavailable("Cannot start the HD service")
        }
        connection = bound
        return (withTimeoutOrNull(20_000) { ready.await() } ?: throw HdUnavailable("No answer from the HD service")).also { worker = it }
    }

    override suspend fun compute(job: HdJob, store: File, key: String, mode: HdMode, progress: (Float) -> Unit): Boolean = lock.withLock {
        // The number only ever grows, also over a restart of this process.
        val mine = Page(System.nanoTime())
        page = mine
        withContext(Dispatchers.IO) {
            // The call below blocks. Whoever gives up, a page that is closed or the system that ends the work,
            // has the other process stop between two pieces.
            var done = false
            val guard = launch { try { awaitCancellation() } finally { if (!done) stop(mine) } }
            val file = File(context.cacheDir, "hd-job.bin")
            try {
                HdJobFile.write(file, job)
                val service = connect()
                // From here on a stop reaches the other process, be it before the page does.
                !mine.stopped && service.compute(mine.id, file.path, store.path, key, mode.ordinal, object : IHdProgress.Stub() {
                    override fun progress(part: Float) = progress(part)
                })
            } catch (e: RemoteException) {
                disconnect()
                throw HdProcessDied().apply { initCause(e) }
            } catch (e: CancellationException) {
                // Also an IllegalStateException, but no page is to blame for it.
                throw e
            } catch (e: IllegalStateException) {
                throw IOException(e.message, e)
            } finally {
                done = true
                page = null
                guard.cancel()
                file.delete()
            }
        }
    }

    override fun device(): String = runCatching { worker?.device() }.getOrNull().orEmpty()
    override fun stop() { page?.let(::stop) }
    private fun stop(page: Page) {
        page.stopped = true
        runCatching { worker?.stop(page.id) }
    }
    override fun pause(paused: Boolean) { runCatching { worker?.pause(paused) } }

    /** Ends the process, which gives its memory back. */
    override suspend fun close() = lock.withLock { disconnect() }

    private fun disconnect() {
        worker = null
        connection?.let { runCatching { context.unbindService(it) } }
        connection = null
    }
}
