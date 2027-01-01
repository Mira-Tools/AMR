package org.qaqrevival.amr

import android.app.ActivityManager
import android.app.Application
import androidx.work.Configuration
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.request.crossfade
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.qaqrevival.amr.core.AppGraph
import org.qaqrevival.amr.core.GraphController
import org.qaqrevival.amr.library.ArchiveExtractor
import org.qaqrevival.amr.work.Notifications
import org.qaqrevival.amr.work.UpdateCheckWorker

class AmrApplication : Application(), SingletonImageLoader.Factory, Configuration.Provider {
    override val workManagerConfiguration: Configuration get() = Configuration.Builder().build()

    override fun onCreate() {
        super.onCreate()
        // The process that computes pages needs none of this, and must not touch the library.
        if (getProcessName().endsWith(org.qaqrevival.amr.hd.HdService.PROCESS)) return
        graph = AppGraph(this)
        controller = GraphController(graph)
        // An archive can ask for a dictionary of more than a gigabyte, which would end the app or the ones behind it.
        ArchiveExtractor.nativeMemory = {
            val memory = ActivityManager.MemoryInfo().also { getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
            ((memory.availMem - memory.threshold) / 2).coerceIn(256L shl 20, 1536L shl 20)
        }
        graph.scope.launch(Dispatchers.IO) {
            Notifications.createChannels(this@AmrApplication)
            graph.settings.retentionDays.distinctUntilChanged().collect { graph.log.setRetention(it) }
        }
        graph.scope.launch(Dispatchers.IO) {
            // The catalogue and the library's records do not need each other to be read.
            graph.library.prepare(graph.scope)
            graph.catalog.load(publishFallback = false)
            graph.deviceCatalog.prepare()
            graph.library.load(ready = !graph.upgrade.needed)
            launch { graph.book.load(graph.library.mods.value) }
            launch { graph.deviceCatalog.observe() }
            graph.importer.cleanupStale()
            launch(Dispatchers.IO) { graph.upgrade.cleanUp() }
            graph.operations.upgradeLibrary()
            graph.operations.redrawPreviews()
            // After the first screens: it lists every folder of the library.
            kotlinx.coroutines.delay(8000)
            graph.library.verify().takeIf { it > 0 }?.let { graph.log.warn("Library folders changed: $it", "MOD") }
        }
        warned = graph.operations.warnCrashing()
        // Let the activity's first traversal finish before starting the scheduler.
        // An idle handler also runs when a worker starts the process without an activity.
        android.os.Looper.myQueue().addIdleHandler {
            graph.scope.launch(Dispatchers.IO) {
                graph.settings.updateSchedule
                    .distinctUntilChanged()
                    .collect { (enabled, hours) -> UpdateCheckWorker.schedule(this@AmrApplication, enabled, hours) }
            }
            false
        }
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader = ImageLoader.Builder(context)
        .memoryCache { MemoryCache.Builder().maxSizePercent(context, 0.2).build() }
        .diskCache { DiskCache.Builder().directory(cacheDir.resolve("images")).maxSizeBytes(128L * 1024 * 1024).build() }
        .crossfade(true)
        .build()

    companion object {
        lateinit var graph: AppGraph
            private set
        lateinit var controller: GraphController
            private set
        /** Ends once it is known, and told, whether the game can crash on what an older version wrote. */
        lateinit var warned: kotlinx.coroutines.Job
            private set
    }
}
