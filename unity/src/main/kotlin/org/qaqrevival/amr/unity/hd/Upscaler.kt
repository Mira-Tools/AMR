package org.qaqrevival.amr.unity.hd

import org.qaqrevival.amr.unity.NativeKernels
import org.qaqrevival.amr.unity.assets.PackedPage
import org.qaqrevival.amr.unity.assets.Raster
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/** A model that draws a picture at twice its size. Not safe for two pictures at once. */
interface Upscaler : AutoCloseable {
    /**
     * Fills [target] from [source], half its size.
     * @param premultiplied the colours are multiplied by alpha, and are to be in [target].
     * @param regions parts of an atlas, x, y, width and height each, that must not take in their neighbours.
     * @return false when it was stopped.
     */
    fun enlarge(source: Raster, target: Raster, premultiplied: Boolean, regions: IntArray, control: HdControl): Boolean

    override fun close() = Unit
}

/** Looks after one page while it is computed, from any thread. */
class HdControl(private val progress: (Float) -> Unit = {}) {
    @Volatile var stopped = false
    /** Pauses between two pieces, for a phone that got hot. */
    @Volatile var paused = false

    internal fun report(part: Float) = progress(part.coerceIn(0f, 1f))
}

/** The library ark_upscale of Arknights-Mod-Tools. Opening it takes a second or two. */
class ArkUpscaler(library: String, models: String, cache: String?, private val mode: Int, device: Int = AUTO, memoryMb: Int = 0) : Upscaler {
    private var handle = NativeKernels.upscalerOpen(library, models, cache, device, memoryMb)

    /** The device and how the work is cut, for the log. */
    val description: String get() = NativeKernels.upscalerInfo(handle)

    override fun enlarge(source: Raster, target: Raster, premultiplied: Boolean, regions: IntArray, control: HdControl): Boolean {
        // Counters both sides look at. The library reports from threads Java knows nothing about.
        val shared = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder())
        val watch = thread(isDaemon = true, name = "hd-progress") {
            try {
                while (true) {
                    shared.putInt(8, if (control.stopped) 1 else 0)
                    shared.putInt(12, if (control.paused) 1 else 0)
                    val total = shared.getInt(4)
                    if (total > 0) control.report(shared.getInt(0).toFloat() / total)
                    Thread.sleep(100)
                }
            } catch (_: InterruptedException) {
                // The page is done.
            }
        }
        try {
            return NativeKernels.upscalerRun(handle, source.live, target.live, mode, premultiplied, regions, shared)
        } finally {
            watch.interrupt()
            watch.join()
        }
    }

    override fun close() {
        val old = handle
        handle = 0
        if (old != 0L) NativeKernels.upscalerClose(old)
    }

    companion object {
        const val AUTO = -1
        const val CPU = -2
        const val QUALITY = 0
        const val FAST = 1
    }
}

/** The complete way of one page, from the bytes the game stores to the bytes it will get. */
object HdCompute {
    /** Part of every key: raise it when the steps around the model change what comes out. */
    const val VERSION = 1

    /** A page is made once and looked at often, so the encoder may take its time. */
    private const val EFFORT = 30f

    /** @return null when it was stopped. */
    fun page(job: HdJob, upscaler: Upscaler, control: HdControl = HdControl()): PackedPage? {
        val source = Raster.read(job.color, job.mask) ?: throw java.io.IOException("Unsupported texture ${job.color.format}")
        source.use {
            val premultiplied = job.premultiplied && source.looksPremultiplied()
            Raster.create(source.width * 2, source.height * 2).use { large ->
                if (!upscaler.enlarge(source, large, premultiplied, job.regions, control) || control.stopped) return null
                // Colours reach a little into transparent areas, so neither the resize nor the texture filter darkens an edge.
                large.prepare(premultiplied)
                fun finish(page: Raster): PackedPage {
                    page.restore(premultiplied)
                    return page.encode(job.split, EFFORT, job.levels)
                }
                val fits = job.width == large.width && job.height == large.height
                return if (fits) finish(large) else large.resize(job.width, job.height).use(::finish)
            }
        }
    }
}
