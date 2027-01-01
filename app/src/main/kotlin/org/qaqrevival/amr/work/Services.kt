package org.qaqrevival.amr.work

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.app.ServiceCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.qaqrevival.amr.AmrApplication
import org.qaqrevival.amr.MainActivity
import org.qaqrevival.amr.core.reason
import java.util.concurrent.TimeUnit

/**
 * Keeps the process alive while files are being written and shows live progress.
 */
class OperationService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null
    private var lastStart = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        val runner = AmrApplication.graph.operations
        fun waiting() = OperationProgress(getString(org.qaqrevival.amr.R.string.running_waiting), getString(org.qaqrevival.amr.R.string.running_waiting_hint))
            .takeIf { runner.gate.state.value == GateState.WAITING }
        val first = runner.progress.value ?: waiting() ?: OperationProgress(getString(org.qaqrevival.amr.R.string.progress_preparing))
        try {
            ServiceCompat.startForeground(
                this, Notifications.ID_PROGRESS, Notifications.progress(this, first),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
            )
        } catch (e: IllegalStateException) {
            // Out of sight, or the day's time for it is used up. The work itself goes on without.
            AmrApplication.graph.log.warn("Foreground service · ${e.message}", "Operation")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (watcher == null) {
            watcher = scope.launch {
                @OptIn(kotlinx.coroutines.FlowPreview::class)
                combine(runner.progress, runner.gate.state) { progress, _ -> progress ?: waiting() }.sample(400).collectLatest { progress ->
                    if (progress == null) {
                        // A new operation may have started since the sample was taken.
                        if (runner.progress.value == null && waiting() == null && stopSelfResult(lastStart)) {
                            ServiceCompat.stopForeground(this@OperationService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        }
                    } else {
                        getSystemService(NotificationManager::class.java).notify(Notifications.ID_PROGRESS, Notifications.progress(this@OperationService, progress))
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    /** The system's daily time for this kind of service is over. Files are written in seconds, so what is under way
     * may finish in the background; long work is not done here. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AmrApplication.graph.operations.stop()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

/** The repair action on the update notification, and the stop action on the progress. */
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_REPAIR) {
            Notifications.cancel(context, Notifications.ID_UPDATE)
            UpdateCheckWorker.repairNow(context)
        } else if (intent.action == ACTION_STOP) AmrApplication.graph.operations.stop()
        else if (intent.action == ACTION_STOP_HD) AmrApplication.graph.hd.stop()
    }

    companion object {
        const val ACTION_STOP = "org.qaqrevival.amr.action.NOTIFICATION_STOP"
        const val ACTION_REPAIR = "org.qaqrevival.amr.action.NOTIFICATION_REPAIR"
        const val ACTION_STOP_HD = "org.qaqrevival.amr.action.NOTIFICATION_STOP_HD"
    }
}

/** After an update of the app, whoever goes straight to the game is warned of files it can crash on. */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        AmrApplication.graph.scope.launch {
            try {
                withTimeoutOrNull(9000) { AmrApplication.warned.join() }
            } finally {
                pending.finish()
            }
        }
    }
}

/**
 * Background check: notices a game update and, when allowed, lays what is in use over the new files.
 * Needs root or an authorized file service. Otherwise it quietly does nothing.
 */
class UpdateCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val graph = AmrApplication.graph
        // An older library is converted by the app when it is opened; the check waits for that.
        graph.library.loaded.first { it }
        val repairOnly = inputData.getBoolean(KEY_REPAIR, false)
        val session = runCatching { graph.games.session(askPermission = false) }.getOrNull() ?: return Result.success()
        runCatching { graph.deviceCatalog.sync(session) }.onFailure { graph.log.warn("Catalog: ${it.message}") }
        runCatching { graph.operations.rotateDue() }.onFailure { graph.log.warn("Rotation: ${it.message}") }
        val report = runCatching { graph.operations.checkWhenIdle(session) }.getOrNull() ?: return Result.success()
        if (!report.needsRepair && !repairOnly) return Result.success()
        fun remind() {
            if (report.crashing.isNotEmpty()) Notifications.crashing(applicationContext, report.crashingFiles)
            else Notifications.gameUpdated(applicationContext, report.newVersion, report.affectedMods.size)
        }
        if (!repairOnly && !graph.settings.current.autoRepair) {
            remind()
            return Result.success()
        }
        if (runCatching { session.fs.isRunning(session.server.packageName) }.getOrDefault(false) && !repairOnly) {
            // Do not pull files from under a running game; remind instead.
            remind()
            return Result.success()
        }
        // Not allowed from the background on most phones. A repair fits in the minutes work gets there.
        runCatching { setForeground(foreground(OperationProgress(applicationContext.getString(org.qaqrevival.amr.R.string.op_repair)))) }
        val result = runCatching {
            graph.operations.repairExclusive(asked = repairOnly) { progress -> setForegroundAsync(foreground(progress)) }
        }
        result.onSuccess {
            Notifications.result(applicationContext, applicationContext.getString(org.qaqrevival.amr.R.string.notify_repaired), applicationContext.resources.getQuantityString(org.qaqrevival.amr.R.plurals.notify_repaired_detail, it.written.size, report.newVersion, it.written.size))
        }.onFailure {
            // Its time was over. What is done is on record, and the next check goes on from there.
            if (it is kotlinx.coroutines.CancellationException) throw it
            Notifications.result(applicationContext, applicationContext.getString(org.qaqrevival.amr.R.string.notify_repair_failed), org.qaqrevival.amr.core.ContextTexts(applicationContext).reason(it))
        }
        return Result.success()
    }

    private fun foreground(progress: OperationProgress) = ForegroundInfo(
        Notifications.ID_PROGRESS,
        Notifications.progress(applicationContext, progress),
        if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
    )

    override suspend fun getForegroundInfo(): ForegroundInfo = foreground(OperationProgress(applicationContext.getString(org.qaqrevival.amr.R.string.op_repair)))

    companion object {
        private const val NAME = "update-check"
        private const val KEY_REPAIR = "repair"

        fun schedule(context: Context, enabled: Boolean, hours: Int) {
            val manager = WorkManager.getInstance(context)
            if (!enabled) {
                manager.cancelUniqueWork(NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(hours.coerceIn(1, 24).toLong(), TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).setRequiresStorageNotLow(true).build())
                .build()
            manager.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        fun repairNow(context: Context) {
            val request = androidx.work.OneTimeWorkRequestBuilder<UpdateCheckWorker>()
                .setInputData(androidx.work.workDataOf(KEY_REPAIR to true))
                .setExpedited(androidx.work.OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context).enqueue(request)
        }
    }
}

/** Quick Settings tile: check the mods, repair if needed, then start the game. */
class LaunchTileService : TileService() {
    override fun onStartListening() {
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            label = getString(org.qaqrevival.amr.R.string.tile_label)
            updateTile()
        }
    }

    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        val intent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_LAUNCH
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val pending = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(pending) else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
