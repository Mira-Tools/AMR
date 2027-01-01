package org.qaqrevival.amr.hd

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import org.qaqrevival.amr.BuildConfig
import org.qaqrevival.amr.unity.hd.ArkUpscaler
import org.qaqrevival.amr.unity.hd.HdCompute
import org.qaqrevival.amr.unity.hd.HdControl
import org.qaqrevival.amr.unity.hd.HdJobFile
import org.qaqrevival.amr.unity.hd.HdStore
import java.io.File

/** The page being computed. Calls that end one come in on their own and can be early or late: they name their page. */
internal class HdTurn {
    private var page = 0L
    private var control: HdControl? = null
    private var unwanted = 0L
    private var paused = false

    /** False when the page was called off before it began. */
    @Synchronized fun begin(page: Long, control: HdControl): Boolean {
        if (page == unwanted) return false
        control.paused = paused
        this.page = page
        this.control = control
        return true
    }

    @Synchronized fun end() { control = null }

    @Synchronized fun stop(page: Long) {
        unwanted = page
        if (page == this.page) control?.stopped = true
    }

    @Synchronized fun stopAll() { control?.stopped = true }

    @Synchronized fun pause(paused: Boolean) {
        this.paused = paused
        control?.paused = paused
    }
}

/**
 * Computes pages in a process of its own. It only ever writes the page store, so when a graphics
 * driver brings it down the loss is one page, never the library or a file of the game.
 */
class HdService : Service() {
    private val lock = Any()
    private var upscaler: ArkUpscaler? = null
    private var mode = -1
    private val turn = HdTurn()

    private val worker = object : IHdWorker.Stub() {
        override fun compute(page: Long, job: String, store: String, key: String, mode: Int, progress: IHdProgress): Boolean = synchronized(lock) {
            try {
                val control = HdControl { runCatching { progress.progress(it) } }
                if (!turn.begin(page, control)) return false
                val made = HdCompute.page(HdJobFile.read(File(job)), open(mode), control) ?: return false
                HdStore(File(store), { emptyList() }, { Long.MAX_VALUE }).put(key, made)
                true
            } catch (e: Throwable) {
                // The only kind of failure a binder call carries over with its message.
                throw IllegalStateException(e.message ?: e.javaClass.simpleName)
            } finally {
                turn.end()
            }
        }

        override fun device(): String = synchronized(lock) { upscaler?.description.orEmpty() }

        override fun stop(page: Long) = turn.stop(page)
        override fun pause(paused: Boolean) = turn.pause(paused)
    }

    private fun open(wanted: Int): ArkUpscaler {
        upscaler?.takeIf { mode == wanted }?.let { return it }
        upscaler?.close()
        upscaler = null
        // Found in the APK by its name: it is stored uncompressed there and mapped from it.
        val opened = ArkUpscaler(LIBRARY, models(this).path, File(noBackupFilesDir, "hd-shaders.bin").path, wanted)
        upscaler = opened
        mode = wanted
        return opened
    }

    override fun onBind(intent: Intent?): IBinder = worker

    override fun onDestroy() {
        turn.stopAll()
        super.onDestroy()
        // Drivers keep memory for as long as the process lives. It starts again with the next page.
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    companion object {
        const val LIBRARY = "libArkUpscale.so"
        const val PROCESS = ":hd"
        private const val ASSETS = "hd"

        /** The engine reads its models from files. They are unpacked once for each set of them. */
        private fun models(context: Context): File {
            val folder = File(context.noBackupFilesDir, "hd-models/${BuildConfig.HD_MODELS}")
            if (folder.isDirectory) return folder
            val parent = checkNotNull(folder.parentFile)
            parent.deleteRecursively()
            val incoming = File(parent, "incoming").apply { mkdirs() }
            for (name in context.assets.list(ASSETS).orEmpty()) {
                context.assets.open("$ASSETS/$name").use { input -> File(incoming, name).outputStream().use { input.copyTo(it) } }
            }
            if (!incoming.renameTo(folder)) throw java.io.IOException("Cannot unpack the models")
            return folder
        }
    }
}
