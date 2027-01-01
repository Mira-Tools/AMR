package org.qaqrevival.amr.hd

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.flow.first
import org.qaqrevival.amr.AmrApplication
import org.qaqrevival.amr.R
import org.qaqrevival.amr.work.NotificationActionReceiver
import org.qaqrevival.amr.work.Notifications
import java.util.concurrent.TimeUnit

/**
 * Keeps the queue going with the screen off. WorkManager holds the wake lock, stops the work when the system's time
 * for it is over, and starts it again later; the queue is on disk and each page counts by itself.
 */
class HdWork(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val graph = AmrApplication.graph
        // The system can start the process for this alone. An older library is converted by the app first.
        graph.library.loaded.first { it }
        // Nothing shows while it waits for a game to be closed.
        if (graph.hd.yields()) return Result.success()
        // In front the work may run for hours. Started from the background it gets minutes at a time, which adds up too.
        runCatching { setForeground(getForegroundInfo()) }
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        val charger = inputData.getBoolean(CHARGING, false)
        val finished = try {
            graph.hd.work(charger) { status -> manager.notify(ID, notification(status)) }
        } finally {
            // WorkManager takes its own away. From the background there was none, and what was shown would stay.
            manager.cancel(ID)
        }
        // The work without a charger has nothing more to do then: the other one goes on when there is one.
        return if (finished || !charger) Result.success() else Result.retry()
    }

    override suspend fun getForegroundInfo() = ForegroundInfo(ID, notification(AmrApplication.graph.hd.status.value),
        if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    private fun notification(status: HdStatus): android.app.Notification {
        val context = applicationContext
        Notifications.createChannels(context)
        val name = status.logical.substringAfterLast('/').substringBeforeLast('.')
        val text = when {
            status.hold != null -> context.getString(status.hold.label)
            status.pages > 0 -> context.getString(R.string.hd_page_of, name, status.page + 1, status.pages)
            else -> name
        }
        val open = PendingIntent.getActivity(context, ID, context.packageManager.getLaunchIntentForPackage(context.packageName), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(context, Notifications.CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.hd_working))
            .setContentText(text)
            .setProgress(1000, (status.fraction * 1000).toInt(), status.total == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(open)
            .addAction(0, context.getString(R.string.action_stop), PendingIntent.getBroadcast(context, ID,
                Intent(context, NotificationActionReceiver::class.java).setAction(NotificationActionReceiver.ACTION_STOP_HD), PendingIntent.FLAG_IMMUTABLE))
            .build()
    }

    companion object {
        private const val NOW = "hd-now"
        private const val CHARGING = "hd-charging"
        private const val LATER = "hd-later"
        private const val ID = 4

        private fun enqueue(context: Context, name: String, policy: ExistingWorkPolicy, delay: Long = 0) =
            WorkManager.getInstance(context).enqueueUniqueWork(name, policy, OneTimeWorkRequestBuilder<HdWork>()
                .setConstraints(Constraints.Builder().setRequiresCharging(name == CHARGING).setRequiresBatteryNotLow(true).build())
                .setInitialDelay(delay, TimeUnit.MINUTES).setInputData(workDataOf(CHARGING to (name == CHARGING))).build())

        fun schedule(context: Context, charger: Boolean, anew: Boolean) {
            enqueue(context, if (charger) CHARGING else NOW, if (anew) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP)
        }

        fun later(context: Context) { enqueue(context, LATER, ExistingWorkPolicy.REPLACE, 15) }

        fun cancel(context: Context) {
            val manager = WorkManager.getInstance(context)
            for (name in listOf(NOW, CHARGING, LATER)) manager.cancelUniqueWork(name)
        }
    }
}
